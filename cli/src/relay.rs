//! 手机端中转站（`--serve` 下按 `[relay]` 启用，独立端口）。
//!
//! 把在线大模型 / ASR / TTS 与本机离线 llama-server 收拢到同一个局域网入口：
//! - 上游 API Key 只留在 CLI 本机配置或环境变量，手机端只持有中转站 Bearer token；
//! - 对话请求按 OpenAI 协议原样转发（透明代理），Android 继续自己组装 DSH 上下文、跑插件与记忆；
//! - ASR / TTS 按能力桥接面约定的 OpenAI 兼容接口暴露，按 `[relay.asr]` / `[relay.tts]` 映射到上游协议；
//! - 大模型 `mode = "local"` 时直接转发到 `[local]` 托管的 llama-server，完全离线可用。
//!
//! 安全边界：绑定地址与 Bearer token 复用管理 API 口径；只转发到 https 或本机回环上游，
//! 拒绝带凭证的地址与占位符，防止中转站被当成 SSRF 跳板；错误文本统一脱敏，不回显上游密钥。

use crate::api::{host_allowed, origin_allowed, origin_authority};
mod local_speech;
mod voices;
use crate::config::{Config, RelayConfig, RelayTtsConfig};
use anyhow::{anyhow, Result};
use axum::body::{Body, Bytes};
use axum::extract::{DefaultBodyLimit, Request, State};
use axum::http::{header, HeaderMap, HeaderValue, Method, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use base64::Engine;
use futures::StreamExt;
use serde_json::{json, Value};
use std::str::FromStr;
use std::time::Duration;

// ---- 上游解析 ----

/// 一个已解析的上游目标：完整 URL、鉴权方式、额外请求头与超时。
///
/// 为什么把鉴权头做成字段：ElevenLabs 用 xi-api-key，百炼同步接口要
/// X-DashScope-SSE: disable，其余厂商是 Bearer；统一抽象后路由层只负责协议转换。
#[derive(Debug, Clone)]
struct Upstream {
    url: String,
    api_key: String,
    timeout: Duration,
    protocol: String,
    auth_header: String,
    auth_prefix: String,
    extra_headers: Vec<(String, String)>,
}

impl Upstream {
    /// 构造标准的 Bearer 鉴权上游。
    fn bearer(url: String, api_key: String, timeout: Duration, protocol: String) -> Self {
        Self {
            url,
            api_key,
            timeout,
            protocol,
            auth_header: "Authorization".into(),
            auth_prefix: "Bearer ".to_string(),
            extra_headers: Vec::new(),
        }
    }
}

/// 中转站运行时状态（可 Clone，内部全是轻量配置与共享 HTTP 客户端）。
#[derive(Clone)]
pub struct RelayState {
    /// 手机端与管理 API 共用的 Bearer token。
    pub token: String,
    /// 中转站实际绑定地址，供 Host 校验使用。
    pub bind: String,
    /// 中转站配置。
    pub relay: RelayConfig,
    /// 主 API 配置，作为大模型上游的缺省来源。
    pub api: crate::config::ApiConfig,
    /// 本机模型配置，提供离线 llama-server 地址。
    pub local: crate::config::LocalConfig,
    /// 上游 HTTP 客户端（支持流式响应）。
    pub client: reqwest::Client,
    /// 本机离线语音常驻 worker（两侧离线语音都未开启时为 None）。
    pub local_speech: Option<std::sync::Arc<local_speech::LocalSpeech>>,
}

impl RelayState {
    /// 从完整配置与已解析的 token 构造状态。
    pub fn new(cfg: &Config, token: String) -> Self {
        Self {
            token,
            bind: cfg.relay.bind.clone(),
            relay: cfg.relay.clone(),
            api: cfg.api.clone(),
            local: cfg.local.clone(),
            client: reqwest::Client::new(),
            local_speech: local_speech::LocalSpeech::from_config(cfg),
        }
    }

    /// 全部配置过的上游密钥，供错误脱敏使用。
    fn secrets(&self) -> Vec<String> {
        [
            &self.relay.llm.api_key,
            &self.relay.asr.api_key,
            &self.relay.tts.api_key,
            &self.relay.balance.api_key,
            &self.api.api_key,
        ]
        .iter()
        .filter(|s| !s.trim().is_empty())
        .map(|s| s.to_string())
        .collect()
    }

    /// 解析大模型上游；`off` 返回 None。
    /// `local` 指向 `[local].port` 的本机 llama-server；`online` 优先用 `[relay.llm]` 覆盖，否则跟随 `[api]`。
    fn llm(&self) -> Option<Upstream> {
        let mode = self.relay.llm.mode.trim().to_lowercase();
        let base = if mode == "local" {
            format!("http://127.0.0.1:{}/v1", self.local.port)
        } else if mode == "online" {
            let chosen = if self.relay.llm.base_url.trim().is_empty() {
                self.api.base_url.as_str()
            } else {
                self.relay.llm.base_url.as_str()
            };
            if !Config::is_safe_upstream_url(chosen) {
                return None;
            }
            chosen.to_string()
        } else {
            return None;
        };
        if !Config::is_safe_upstream_url(&base) {
            return None;
        }
        let api_key = if self.relay.llm.api_key.trim().is_empty() {
            if mode == "local" {
                "local".into()
            } else {
                self.api.api_key.clone()
            }
        } else {
            self.relay.llm.api_key.clone()
        };
        Some(Upstream::bearer(
            join_url(&base, "/chat/completions"),
            api_key,
            Duration::from_secs(self.relay.llm.timeout_secs.max(1)),
            mode,
        ))
    }

    /// 对外声明的模型名：固定配置优先；在线透传模式显示 passthrough，避免误导为本机模型。
    fn llm_model(&self) -> String {
        if !self.relay.llm.model.trim().is_empty() {
            return self.relay.llm.model.trim().to_string();
        }
        if self.relay.llm.mode.trim().eq_ignore_ascii_case("online") {
            return "passthrough".into();
        }
        if !self.api.model.trim().is_empty() {
            return self.api.model.trim().to_string();
        }
        "local".into()
    }

    /// 解析 ASR 上游；未开启、缺地址或协议不认识时返回 None（fail-closed）。
    /// 协议族与 Android ProviderCatalog.kt 的 AsrProtocol 一一对应。
    fn asr(&self) -> Option<Upstream> {
        if !self.relay.asr.enabled || self.relay.asr.base_url.trim().is_empty() {
            return None;
        }
        let base = self.relay.asr.base_url.as_str();
        if !Config::is_safe_upstream_url(base) {
            return None;
        }
        let protocol = self.relay.asr.protocol.trim().to_lowercase();
        let path = match protocol.as_str() {
            "openai_transcriptions" => "/audio/transcriptions",
            "deepseek_tools" => "/tools/asr",
            "dashscope_audio" => "/api/v1/services/aigc/multimodal-generation/generation",
            _ => return None,
        };
        let root = if path == "/api/v1/services/aigc/multimodal-generation/generation" {
            base.trim_end_matches('/')
                .trim_end_matches("/compatible-mode/v1")
        } else {
            base.trim_end_matches('/')
        };
        let mut up = Upstream::bearer(
            join_url(root, path),
            self.relay.asr.api_key.clone(),
            Duration::from_secs(self.relay.asr.timeout_secs.max(1)),
            protocol,
        );
        if up.protocol == "dashscope_audio" {
            up.extra_headers
                .push(("X-DashScope-SSE".into(), "disable".into()));
        }
        Some(up)
    }

    /// 解析 TTS 上游；协议族与 Android ProviderCatalog.kt 的 TtsProtocol 一一对应。
    /// ElevenLabs 的音色在路径里且用 xi-api-key 鉴权，其余服务商音色在请求体中。
    fn tts(&self) -> Option<Upstream> {
        if !self.relay.tts.enabled || self.relay.tts.base_url.trim().is_empty() {
            return None;
        }
        let base = self.relay.tts.base_url.as_str();
        if !Config::is_safe_upstream_url(base) {
            return None;
        }
        let protocol = self.relay.tts.protocol.trim().to_lowercase();
        let voice = self.tts_voice();
        let root = base.trim_end_matches('/');
        let url = match protocol.as_str() {
            "openai_speech" => join_url(root, "/audio/speech"),
            "deepseek_tools" => join_url(root, "/tools/tts"),
            "dashscope_tts" => join_url(
                root.trim_end_matches("/compatible-mode/v1"),
                "/api/v1/services/audio/tts/SpeechSynthesizer",
            ),
            "minimax_t2a" => {
                // MiniMax Base URL 通常填到 /v1，也可能是根地址；避免拼出 /v1/v1/t2a_v2。
                let base = root.trim_end_matches("/v1");
                join_url(base, "/v1/t2a_v2")
            }
            "elevenlabs_tts" => elevenlabs_tts_url(root, voice)?,
            _ => return None,
        };
        let timeout = Duration::from_secs(self.relay.tts.timeout_secs.max(1));
        let mut up = if protocol == "elevenlabs_tts" {
            let mut u = Upstream::bearer(url, self.relay.tts.api_key.clone(), timeout, protocol);
            u.auth_header = "xi-api-key".into();
            u.auth_prefix.clear();
            u
        } else {
            Upstream::bearer(url, self.relay.tts.api_key.clone(), timeout, protocol)
        };
        if up.protocol == "elevenlabs_tts" {
            up.extra_headers
                .push(("Accept".into(), "audio/mpeg".into()));
        }
        Some(up)
    }

    /// 当前 TTS 上游使用的音色：配置默认优先，ElevenLabs 必须用配置音色构造路径。
    fn tts_voice(&self) -> &str {
        self.relay.tts.voice.trim()
    }

    /// 解析余额上游；本机模型模式返回 None，由余额接口直接返回本机模型标识。
    fn balance(&self) -> Option<Upstream> {
        if !self.relay.balance.enabled
            || self.relay.llm.mode.trim().eq_ignore_ascii_case("local")
        {
            return None;
        }
        let llm = self.llm()?;
        let base = if self.relay.balance.base_url.trim().is_empty() {
            llm.url.trim_end_matches("/chat/completions").to_string()
        } else {
            self.relay.balance.base_url.trim_end_matches('/').to_string()
        };
        if !Config::is_safe_upstream_url(&base) {
            return None;
        }
        let url = if self.relay.balance.path.trim().is_empty() {
            infer_balance_url(&base)
        } else {
            let p = self.relay.balance.path.trim();
            let p = if p.starts_with('/') {
                p.to_string()
            } else {
                format!("/{p}")
            };
            join_url(&base, &p)
        };
        let api_key = if self.relay.balance.api_key.trim().is_empty() {
            llm.api_key.clone()
        } else {
            self.relay.balance.api_key.clone()
        };
        Some(Upstream::bearer(
            url,
            api_key,
            Duration::from_secs(self.relay.balance.timeout_secs.max(1)),
            "balance".into(),
        ))
    }
}

/// 按上游域名推导余额地址；DeepSeek 的余额在根路径，Kimi 在 /v1/users/me/balance。
fn infer_balance_url(base: &str) -> String {
    let lower = base.to_ascii_lowercase();
    let host = lower
        .strip_prefix("https://")
        .or_else(|| lower.strip_prefix("http://"))
        .unwrap_or("")
        .split('/')
        .next()
        .unwrap_or("");
    if host.contains("moonshot.cn") {
        let root = base.trim_end_matches('/').trim_end_matches("/v1");
        return join_url(root, "/v1/users/me/balance");
    }
    if host.contains("deepseek") {
        let root = base.trim_end_matches('/').trim_end_matches("/v1");
        return join_url(root, "/user/balance");
    }
    join_url(base, "/user/balance")
}

/// 把 Base URL 与固定路径拼成完整上游地址；Base 已含该路径时不重复拼接。
fn join_url(base: &str, path: &str) -> String {
    let b = base.trim_end_matches('/');
    if b.ends_with(path) {
        b.to_string()
    } else {
        format!("{b}{path}")
    }
}

// ---- 鉴权与脱敏 ----

/// 中转站鉴权：Bearer token + Host/Origin 校验，口径与本地管理 API 一致。
async fn relay_guard(State(st): State<RelayState>, req: Request, next: Next) -> Response {
    let origin = req
        .headers()
        .get(header::ORIGIN)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    let host_header = req
        .headers()
        .get(header::HOST)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    if let Some(o) = &origin {
        let same_origin = origin_authority(o)
            .map(|a| {
                host_header
                    .as_deref()
                    .map(|h| a.eq_ignore_ascii_case(h))
                    .unwrap_or(false)
            })
            .unwrap_or(false);
        if !origin_allowed(o, &[]) && !same_origin {
            return relay_err(StatusCode::FORBIDDEN, "ORIGIN_FORBIDDEN", "origin not allowed");
        }
    }
    if req.method() == Method::OPTIONS {
        let mut resp = StatusCode::NO_CONTENT.into_response();
        if let Some(o) = &origin {
            let h = resp.headers_mut();
            if let Ok(v) = o.parse() {
                h.insert(header::ACCESS_CONTROL_ALLOW_ORIGIN, v);
            }
            h.insert(
                header::ACCESS_CONTROL_ALLOW_METHODS,
                HeaderValue::from_static("GET,POST,OPTIONS"),
            );
            h.insert(
                header::ACCESS_CONTROL_ALLOW_HEADERS,
                HeaderValue::from_static("authorization,content-type"),
            );
        }
        return resp;
    }
    if let Some(host) = &host_header {
        if !host_allowed(host, &st.bind) {
            return relay_err(StatusCode::FORBIDDEN, "HOST_FORBIDDEN", "host not allowed");
        }
    }
    let authorized = req
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        == Some(st.token.as_str());
    if !authorized {
        return relay_err(StatusCode::UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    next.run(req).await
}

/// 统一错误形状（与 OpenAI 兼容端点一致）。
fn relay_err(status: StatusCode, code: &str, message: impl Into<String>) -> Response {
    (
        status,
        Json(json!({
            "error": { "code": code, "message": message.into(), "type": "invalid_request_error" }
        })),
    )
        .into_response()
}

/// 清理上游错误文本，避免把任何中转站或上游密钥回显给手机端。
fn sanitize(raw: &str, secrets: &[String]) -> String {
    let mut text = raw.to_string();
    for s in secrets {
        if !s.trim().is_empty() {
            text = text.replace(s.trim(), "***");
        }
    }
    let bytes = text.as_bytes().to_vec();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i..].starts_with(b"sk-") {
            let start = i;
            i += 3;
            while i < bytes.len()
                && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'-' || bytes[i] == b'_')
            {
                i += 1;
            }
            if i > start + 3 {
                out.push_str("sk-***");
            } else {
                out.push_str(&text[start..i]);
            }
        } else if let Some(ch) = text[i..].chars().next() {
            out.push(ch);
            i += ch.len_utf8();
        } else {
            break;
        }
    }
    out
}

// ---- 请求转发 ----

/// 向上游发起请求；失败或上游非成功时返回已脱敏的网关错误，成功时交回响应供流式或后处理。
async fn send_upstream(
    st: &RelayState,
    upstream: &Upstream,
    method: Method,
    body: Vec<u8>,
    content_type: Option<&str>,
) -> std::result::Result<reqwest::Response, Response> {
    let secrets = st.secrets();
    let mut req = st
        .client
        .request(method, &upstream.url)
        .timeout(upstream.timeout);
    if !upstream.api_key.trim().is_empty() {
        if let Ok(name) = header::HeaderName::from_str(&upstream.auth_header) {
            req = req.header(
                name,
                format!("{}{}", upstream.auth_prefix, upstream.api_key),
            );
        }
    }
    for (k, v) in &upstream.extra_headers {
        if let (Ok(name), Ok(value)) = (
            header::HeaderName::from_str(k),
            HeaderValue::from_str(v),
        ) {
            req = req.header(name, value);
        }
    }
    if let Some(ct) = content_type {
        req = req.header(header::CONTENT_TYPE, ct);
    }
    let resp = match req.body(body).send().await {
        Ok(v) => v,
        Err(e) => {
            return Err(relay_err(
                StatusCode::BAD_GATEWAY,
                "UPSTREAM_UNAVAILABLE",
                sanitize(&format!("上游请求失败：{e:#}"), &secrets),
            ))
        }
    };
    let status = resp.status();
    if !status.is_success() {
        let raw = resp.text().await.unwrap_or_default();
        let msg = sanitize(&raw, &secrets);
        let msg = if msg.trim().is_empty() {
            format!("上游返回 {}", status.as_u16())
        } else {
            msg.chars().take(400).collect()
        };
        // 按上游真实状态码透传（错误体已脱敏），让手机端区分 401 密钥失效 / 402 余额不足 /
        // 429 限流与 5xx 服务异常；网络层失败仍由上面的 502 表达。
        let code = match status.as_u16() {
            401 => "UPSTREAM_UNAUTHORIZED",
            402 => "UPSTREAM_INSUFFICIENT_BALANCE",
            403 => "UPSTREAM_FORBIDDEN",
            429 => "UPSTREAM_RATE_LIMITED",
            _ => "UPSTREAM_ERROR",
        };
        return Err(relay_err(status, code, msg));
    }
    Ok(resp)
}

/// 将请求原样转发到上游，成功时透传流式响应体，失败时脱敏返回网关错误。
async fn forward(
    st: &RelayState,
    upstream: &Upstream,
    method: Method,
    body: Bytes,
    content_type: Option<&str>,
) -> Response {
    let resp = match send_upstream(st, upstream, method, body.to_vec(), content_type).await {
        Ok(v) => v,
        Err(e) => return e,
    };
    let ct = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    let stream = resp
        .bytes_stream()
        .map(|r| Ok::<Bytes, std::io::Error>(r.unwrap_or_default()));
    let mut out = Response::new(Body::from_stream(stream));
    if let Some(ct) = ct {
        if let Ok(v) = HeaderValue::from_str(&ct) {
            out.headers_mut().insert(header::CONTENT_TYPE, v);
        }
    }
    out
}

/// 构造音频响应：只透传 Content-Type，不回显上游响应头。
fn audio_response(content_type: &str, bytes: Vec<u8>) -> Response {
    let mut out = Response::new(Body::from(bytes));
    if let Ok(v) = HeaderValue::from_str(content_type) {
        out.headers_mut().insert(header::CONTENT_TYPE, v);
    }
    out
}

/// 大模型请求体：固定模型配置优先，其余字段原样转发。
fn prepare_llm_body(body: Bytes, forced_model: &str) -> Bytes {
    if forced_model.trim().is_empty() {
        return body;
    }
    match serde_json::from_slice::<Value>(&body) {
        Ok(mut v) => {
            if let Some(obj) = v.as_object_mut() {
                obj.insert("model".into(), json!(forced_model.trim()));
            }
            serde_json::to_vec(&v).map(Bytes::from).unwrap_or(body)
        }
        Err(_) => body,
    }
}

/// TTS 请求体：把手机端 OpenAI 兼容的 input / voice 转成各厂商公开字段，
/// 只发送该协议声明的字段，不把私有参数漏给别家（对齐 Android TtsProtocolCodec.kt）。
fn prepare_tts_body(body: Bytes, cfg: &RelayTtsConfig, protocol: &str) -> Bytes {
    let Ok(mut v) = serde_json::from_slice::<Value>(&body) else {
        return body;
    };
    let Some(obj) = v.as_object_mut() else {
        return body;
    };
    let model = cfg.model.trim();
    let voice = cfg.voice.trim();
    let input = obj
        .get("input")
        .and_then(|s| s.as_str())
        .or_else(|| obj.get("text").and_then(|s| s.as_str()))
        .unwrap_or("")
        .to_string();
    let caller_voice = obj
        .get("voice")
        .and_then(|s| s.as_str())
        .or_else(|| obj.get("voice_id").and_then(|s| s.as_str()))
        .unwrap_or("")
        .to_string();
    // 上游音色以中转站配置为准，手机端音色仅在配置留空时回落；
    // 这样避免手机端随意填写的字符串破坏上游音色 ID（DeepSeek 的 stella / tide 例外）。
    let chosen_voice = if voice.is_empty() {
        caller_voice.as_str()
    } else {
        voice
    };
    match protocol {
        "openai_speech" => {
            obj.insert("response_format".into(), json!("wav"));
            if !model.is_empty() {
                obj.insert("model".into(), json!(model));
            }
            if !chosen_voice.is_empty() {
                obj.insert("voice".into(), json!(chosen_voice));
            }
        }
        "deepseek_tools" => {
            obj.clear();
            obj.insert("text".into(), json!(input));
            obj.insert("format".into(), json!("wav"));
            obj.insert("filter_markdown".into(), json!(true));
            // DeepSeek 音色只接受 stella / tide；调用方显式传了合法音色时优先。
            let voice_id = if caller_voice == "stella" || caller_voice == "tide" {
                caller_voice.as_str()
            } else {
                voice
            };
            if !voice_id.is_empty() {
                obj.insert("voice_id".into(), json!(voice_id));
            }
        }
        "dashscope_tts" => {
            obj.clear();
            if !model.is_empty() {
                obj.insert("model".into(), json!(model));
            }
            obj.insert(
                "input".into(),
                json!({
                    "text": input,
                    "voice": chosen_voice,
                    "format": "wav",
                    "sample_rate": 24000,
                }),
            );
        }
        "minimax_t2a" => {
            obj.clear();
            if !model.is_empty() {
                obj.insert("model".into(), json!(model));
            }
            obj.insert("text".into(), json!(input));
            obj.insert("stream".into(), json!(false));
            obj.insert("output_format".into(), json!("hex"));
            obj.insert("voice_setting".into(), json!({ "voice_id": chosen_voice }));
            obj.insert(
                "audio_setting".into(),
                json!({
                    "format": "mp3",
                    "sample_rate": 32000,
                    "bitrate": 128000,
                    "channel": 1,
                }),
            );
        }
        "elevenlabs_tts" => {
            obj.clear();
            obj.insert("text".into(), json!(input));
            if !model.is_empty() {
                obj.insert("model_id".into(), json!(model));
            }
        }
        _ => {}
    }
    serde_json::to_vec(&v).map(Bytes::from).unwrap_or(body)
}

/// 按 boundary 把 multipart 拆成原始字节段，不经过 UTF-8 转换以免破坏二进制音频。
fn multipart_parts<'a>(body: &'a [u8], content_type: &str) -> Option<(Vec<u8>, Vec<&'a [u8]>)> {
    let boundary = content_type
        .split(';')
        .find_map(|p| p.trim().strip_prefix("boundary="))?
        .trim()
        .trim_matches('"');
    if boundary.is_empty() {
        return None;
    }
    let delim = format!("--{boundary}");
    let bytes = delim.as_bytes();
    let mut parts = Vec::new();
    let mut pos = 0;
    while let Some(idx) = find_subsequence(&body[pos..], bytes) {
        let after = pos + idx + bytes.len();
        if body[after..].starts_with(b"--") {
            break;
        }
        let content_start = if body[after..].starts_with(b"\r\n") {
            after + 2
        } else {
            after
        };
        let next = find_subsequence(&body[content_start..], bytes)?;
        let raw = &body[content_start..content_start + next];
        parts.push(raw.strip_suffix(b"\r\n").unwrap_or(raw));
        pos = content_start + next;
    }
    if parts.is_empty() {
        return None;
    }
    Some((bytes.to_vec(), parts))
}

/// 定位字节子序列；比字符串 split 更适合含任意二进制的 multipart。
fn find_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() {
        return Some(0);
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

/// 取 multipart 段的头部字节（不含正文）。
fn part_head(part: &[u8]) -> &[u8] {
    part.windows(4)
        .position(|w| w == b"\r\n\r\n")
        .map(|i| &part[..i])
        .unwrap_or(part)
}

/// 从 multipart 段头读取表单字段名（name 属性）。
fn part_field_name(part: &[u8]) -> Option<String> {
    let head = std::str::from_utf8(part_head(part)).ok()?;
    let disp = head
        .lines()
        .find(|l| l.to_ascii_lowercase().starts_with("content-disposition:"))?;
    disp.split(';')
        .find_map(|p| p.trim().strip_prefix("name="))
        .map(|v| v.trim().trim_matches('"').to_string())
}

/// 从 multipart 段中取出正文（跳过头部空行）。
fn part_value(part: &[u8]) -> Option<&[u8]> {
    let idx = part.windows(4).position(|w| w == b"\r\n\r\n")? + 4;
    Some(&part[idx..])
}

/// 按原始段重建 multipart 请求体。
fn rebuild_multipart(delim: &[u8], parts: &[&[u8]]) -> Bytes {
    let mut out = Vec::new();
    for part in parts {
        out.extend_from_slice(delim);
        out.extend_from_slice(b"\r\n");
        out.extend_from_slice(part);
        out.extend_from_slice(b"\r\n");
    }
    out.extend_from_slice(delim);
    out.extend_from_slice(b"--\r\n");
    Bytes::from(out)
}

/// 去掉 multipart 里名为 `model` 的表单字段，用于对接只接受 file 的 DeepSeek ASR。
fn strip_multipart_model(body: Bytes, content_type: &str) -> Bytes {
    let Some((delim, parts)) = multipart_parts(&body, content_type) else {
        return body;
    };
    let kept: Vec<&[u8]> = parts
        .iter()
        .copied()
        .filter(|p| part_field_name(p).as_deref() != Some("model"))
        .collect();
    if kept.len() == parts.len() {
        return body;
    }
    rebuild_multipart(&delim, &kept)
}

/// 用配置里的上游模型名覆盖 multipart 的 `model` 字段；调用方字段为空时补一个。
fn replace_multipart_model(body: Bytes, content_type: &str, model: &str) -> Bytes {
    if model.trim().is_empty() {
        return body;
    }
    let Some((delim, parts)) = multipart_parts(&body, content_type) else {
        return body;
    };
    let mut found = false;
    let rebuilt: Vec<Vec<u8>> = parts
        .iter()
        .map(|p| {
            if part_field_name(p).as_deref() == Some("model") {
                found = true;
                let head = part_head(p).to_vec();
                let mut out = head;
                out.extend_from_slice(b"\r\n\r\n");
                out.extend_from_slice(model.trim().as_bytes());
                out
            } else {
                p.to_vec()
            }
        })
        .collect();
    if !found {
        return body;
    }
    let refs: Vec<&[u8]> = rebuilt.iter().map(|v| v.as_slice()).collect();
    rebuild_multipart(&delim, &refs)
}

/// 从 multipart 读取调用方传入的 `model` 字段，供百炼 JSON 协议沿用。
fn multipart_model(body: &[u8], content_type: &str) -> String {
    let Some((_, parts)) = multipart_parts(body, content_type) else {
        return String::new();
    };
    for part in parts {
        if part_field_name(part).as_deref() == Some("model") {
            return String::from_utf8_lossy(part_value(part).unwrap_or(b""))
                .trim()
                .to_string();
        }
    }
    String::new()
}

/// 构造阿里百炼同步多模态 ASR 的 JSON 请求体（Base64 Data URI，对齐 DashScopeTranscriber.kt）。
fn dashscope_asr_body(wav: &[u8], model: &str) -> Bytes {
    let encoded = base64::engine::general_purpose::STANDARD.encode(wav);
    let data_uri = format!("data:audio/wav;base64,{encoded}");
    Bytes::from(
        json!({
            "model": model,
            "input": {
                "messages": [{
                    "role": "user",
                    "content": [{
                        "type": "input_audio",
                        "input_audio": { "data": data_uri }
                    }]
                }]
            },
            "parameters": { "format": "wav", "sample_rate": 16000 }
        })
        .to_string(),
    )
}

/// 十六进制解码，用于 MiniMax 非流式 t2a_v2 的 data.audio。
fn decode_hex(raw: &str) -> Option<Vec<u8>> {
    if raw.len() % 2 != 0 {
        return None;
    }
    let hex_val = |b: u8| match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    };
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for pair in bytes.chunks_exact(2) {
        out.push((hex_val(pair[0])? << 4) | hex_val(pair[1])?);
    }
    Some(out)
}

/// 常见 MP3 头检查（ID3 标签或 MPEG 帧同步），防止把错误页当音频返回。
fn is_mp3(bytes: &[u8]) -> bool {
    bytes.len() >= 4
        && ((bytes[0] == b'I' && bytes[1] == b'D' && bytes[2] == b'3')
            || (bytes[0] == 0xFF && (bytes[1] & 0xE0) == 0xE0))
}

// ---- 路由 ----

/// 构造中转站路由；只暴露 OpenAI 兼容的 chat / models / audio 两组路径与状态查询。
pub fn router(state: RelayState) -> Router {
    Router::new()
        .route("/relay/status", get(status))
        .route("/relay/audio/models", get(audio_models))
        .route(
            "/chat/completions",
            post(chat_completions).layer(DefaultBodyLimit::max(state.relay.max_body_bytes)),
        )
        .route(
            "/v1/chat/completions",
            post(chat_completions).layer(DefaultBodyLimit::max(state.relay.max_body_bytes)),
        )
        .route("/models", get(models))
        .route("/v1/models", get(models))
        .route("/user/balance", get(balance))
        .route("/v1/user/balance", get(balance))
        .route(
            "/v1/audio/transcriptions",
            post(asr).layer(DefaultBodyLimit::max(state.relay.max_body_bytes)),
        )
        .route(
            "/v1/tools/asr",
            post(asr).layer(DefaultBodyLimit::max(state.relay.max_body_bytes)),
        )
        .route(
            "/v1/audio/speech",
            post(tts).layer(DefaultBodyLimit::max(state.relay.max_body_bytes)),
        )
        .route(
            "/v1/tools/tts",
            post(tts).layer(DefaultBodyLimit::max(state.relay.max_body_bytes)),
        )
        .layer(middleware::from_fn_with_state(state.clone(), relay_guard))
        .with_state(state)
}

/// 状态查询：只返回能力与模型名，绝不回显上游地址与密钥。
async fn status(State(st): State<RelayState>) -> Response {
    let llm = st.llm();
    let asr = st.asr();
    let tts = st.tts();
    let asr_mode = if st.relay.local_asr.enabled && st.local_speech.is_some() {
        "local"
    } else if asr.is_some() {
        "upstream"
    } else {
        "off"
    };
    let tts_mode = if st.relay.local_tts.enabled && st.local_speech.is_some() {
        "local"
    } else if tts.is_some() {
        "upstream"
    } else {
        "off"
    };
    Json(json!({
        "data": {
            "ok": true,
            "llm": {
                "enabled": llm.is_some(),
                "mode": st.relay.llm.mode.to_lowercase(),
                "model": st.llm_model(),
            },
            "asr": {
                "enabled": asr_mode != "off",
                "mode": asr_mode,
                "protocol": st.relay.asr.protocol,
                "model": if asr_mode == "local" { "SenseVoice".into() } else { st.relay.asr.model.clone() },
            },
            "tts": {
                "enabled": tts_mode != "off",
                "mode": tts_mode,
                "protocol": st.relay.tts.protocol,
                "model": if tts_mode == "local" { local_tts_label(&st.relay.local_tts) } else { st.relay.tts.model.clone() },
                "voice": st.relay.tts.voice,
            },
            "balance": {
                "enabled": st.relay.balance.enabled,
                "mode": if st.relay.llm.mode.trim().eq_ignore_ascii_case("local") {
                    "local"
                } else {
                    "upstream"
                },
            }
        }
    }))
    .into_response()
}

/// 本机 TTS 的展示名，绝不回显磁盘路径。
fn local_tts_label(cfg: &crate::config::RelayLocalTtsConfig) -> String {
    match cfg.kind.trim().to_lowercase().as_str() {
        "kokoro" => "Kokoro".into(),
        "vits" => "VITS".into(),
        other => other.to_string(),
    }
}

/// 从手机端合成请求中读取音色；兼容 OpenAI 的 voice 与 DeepSeek 的 voice_id。
fn caller_voice_from_body(body: &Bytes) -> String {
    serde_json::from_slice::<Value>(body)
        .ok()
        .and_then(|v| {
            v.get("voice")
                .and_then(|s| s.as_str())
                .or_else(|| v.get("voice_id").and_then(|s| s.as_str()))
                .map(str::to_string)
        })
        .unwrap_or_default()
}

/// 把归一后的音色写回请求体，使请求体与 ElevenLabs 路径音色使用同一个值。
fn set_body_voice(body: Bytes, voice: &str) -> Bytes {
    let Ok(mut v) = serde_json::from_slice::<Value>(&body) else {
        return body;
    };
    let Some(obj) = v.as_object_mut() else {
        return body;
    };
    if voice.trim().is_empty() {
        obj.remove("voice");
        obj.remove("voice_id");
    } else {
        obj.insert("voice".into(), json!(voice.trim()));
    }
    serde_json::to_vec(&v).map(Bytes::from).unwrap_or(body)
}

/// 本机 TTS 音色归一：支持 Kokoro 音色 id 与数字 sid；任何非法值回退配置默认音色。
/// 配置默认音色本身越界时同样回退到 Kokoro 默认中文音色，避免原生层越界。
fn local_speaker(cfg: &crate::config::RelayLocalTtsConfig, requested: &str) -> i32 {
    let kokoro = cfg.kind.trim().eq_ignore_ascii_case("kokoro");
    let default_sid = voices::kokoro_sid(voices::KOKORO_DEFAULT_ID).unwrap_or(47);
    // Kokoro 的 0 号是英文音色，配置留 0 视为未指定，回退中文默认音色。
    let fallback = if kokoro {
        if (1..=voices::KOKORO_MAX_SID).contains(&cfg.speaker) {
            cfg.speaker
        } else {
            default_sid
        }
    } else {
        cfg.speaker.max(0)
    };
    let requested = requested.trim();
    if requested.is_empty() {
        return fallback;
    }
    if kokoro {
        if let Some(sid) = voices::kokoro_sid(requested) {
            return sid;
        }
    }
    if let Ok(sid) = requested.parse::<i32>() {
        if sid >= 0 && (!kokoro || sid <= voices::KOKORO_MAX_SID) {
            return sid;
        }
    }
    fallback
}

/// 在线 TTS 音色归一：只接受清单或白名单内的音色，其余一律回退配置默认音色。
/// 这里的回退发生在发请求之前；上游若仍报错，由 send_upstream 按原状态码透传手机。
fn resolve_upstream_voice(cfg: &crate::config::RelayTtsConfig, requested: &str) -> String {
    let default = cfg.voice.trim().to_string();
    let requested = requested.trim();
    if requested.is_empty() {
        return default;
    }
    let configured = voices::parse_configured_voices(&cfg.voices);
    if !configured.is_empty() {
        return if configured.iter().any(|v| v.id == requested) {
            requested.into()
        } else {
            default
        };
    }
    let published = voices::upstream_voices(&cfg.protocol);
    if !published.is_empty() {
        return if published.iter().any(|v| v.id == requested) {
            requested.into()
        } else {
            default
        };
    }
    // 没有公开音色表的厂商（如 ElevenLabs）：配置音色优先，
    // 配置为空时才接受字符安全的调用方音色，避免路径注入。
    if !default.is_empty() {
        return default;
    }
    if requested
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || "-_.".contains(c))
    {
        requested.into()
    } else {
        String::new()
    }
}

/// 语音模型与音色清单：给手机端角色音色选择铺芯片，只回模型名与公开音色。
///
/// 为什么单独提供而不是塞进 /relay/status：音色列表可能随配置变化，
/// 且状态接口面向运维，清单接口面向手机端 UI，两者职责与字段稳定度不同。
async fn audio_models(State(st): State<RelayState>) -> Response {
    let asr_local = st.relay.local_asr.enabled && st.local_speech.is_some();
    let tts_local = st.relay.local_tts.enabled && st.local_speech.is_some();
    let asr_up = st.asr();
    let tts_up = st.tts();

    let (asr_mode, asr_protocol, asr_model, asr_languages, asr_ready) = if asr_local {
        (
            "local",
            "openai_transcriptions".to_string(),
            "SenseVoice".into(),
            vec!["auto", "zh", "en", "ja", "ko", "yue"],
            !st.relay.local_asr.model.trim().is_empty()
                && !st.relay.local_asr.tokens.trim().is_empty(),
        )
    } else if asr_up.is_some() {
        (
            "upstream",
            st.relay.asr.protocol.clone(),
            if st.relay.asr.protocol.trim() == "deepseek_tools" {
                "DeepSeek ASR".into()
            } else {
                st.relay.asr.model.clone()
            },
            Vec::new(),
            true,
        )
    } else {
        ("off", String::new(), String::new(), Vec::new(), false)
    };

    let tts_voices: Vec<voices::VoiceOption> = if tts_local {
        if st.relay.local_tts.kind.trim().eq_ignore_ascii_case("kokoro") {
            voices::kokoro_voices()
        } else {
            vec![voices::VoiceOption {
                id: st.relay.local_tts.speaker.to_string(),
                label: "默认音色".into(),
                sid: None,
            }]
        }
    } else {
        let mut list = voices::upstream_voices(&st.relay.tts.protocol);
        for extra in voices::parse_configured_voices(&st.relay.tts.voices) {
            if let Some(item) = list.iter_mut().find(|v| v.id == extra.id) {
                item.label = extra.label;
            } else {
                list.push(extra);
            }
        }
        list
    };
    let tts_format = if tts_local {
        "wav"
    } else {
        match st.relay.tts.protocol.trim().to_lowercase().as_str() {
            "minimax_t2a" | "elevenlabs_tts" => "mp3",
            _ => "wav",
        }
    };
    let tts_ready = if tts_local {
        st.local_speech.is_some()
            && !st.relay.local_tts.model.trim().is_empty()
            && !st.relay.local_tts.tokens.trim().is_empty()
    } else {
        tts_up.is_some()
    };
    Json(json!({
        "data": {
            "ok": true,
            "asr": {
                "enabled": asr_mode != "off",
                "mode": asr_mode,
                "protocol": asr_protocol,
                "model": asr_model,
                "languages": asr_languages,
                "ready": asr_ready,
            },
            "tts": {
                "enabled": tts_ready,
                "mode": if tts_local { "local" } else if tts_up.is_some() { "upstream" } else { "off" },
                "protocol": st.relay.tts.protocol,
                "model": if tts_local { local_tts_label(&st.relay.local_tts) } else { st.relay.tts.model.clone() },
                "format": tts_format,
                "voices": tts_voices,
                "ready": tts_ready,
            }
        }
    }))
    .into_response()
}

/// 透明转发大模型对话请求（支持 SSE 流式）。
async fn chat_completions(
    State(st): State<RelayState>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let Some(upstream) = st.llm() else {
        return relay_err(StatusCode::SERVICE_UNAVAILABLE, "LLM_DISABLED", "中转站未开启大模型转发");
    };
    let forced = if st.relay.llm.mode.trim().eq_ignore_ascii_case("local") {
        String::new()
    } else {
        st.relay.llm.model.clone()
    };
    let body = prepare_llm_body(body, &forced);
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok());
    forward(&st, &upstream, Method::POST, body, ct).await
}

/// 模型目录：本机模式合成单条模型列表，在线模式转发上游 /models。
async fn models(State(st): State<RelayState>) -> Response {
    if st.relay.llm.mode.trim().eq_ignore_ascii_case("local") {
        let fallback_ctx = st.local.ctx_size as i64;
        let url = format!("http://127.0.0.1:{}/v1/models", st.local.port);
        // 本机 llama-server 的 /v1/models 带出 meta.n_ctx 与输入模态；
        // 手机端选模型后正是靠 context_window / max_output_tokens 自动填最大输出滑块。
        if let Ok(resp) = st
            .client
            .get(&url)
            .timeout(Duration::from_secs(5))
            .send()
            .await
        {
            if let Ok(v) = resp.json::<Value>().await {
                if let Some(items) = v.get("data").and_then(|d| d.as_array()) {
                    let data: Vec<Value> = items
                        .iter()
                        .filter_map(|m| {
                            let id = m.get("id")?.as_str()?.to_string();
                            let ctx = m
                                .get("meta")
                                .and_then(|x| x.get("n_ctx"))
                                .and_then(|x| x.as_i64())
                                .filter(|n| *n > 0)
                                .unwrap_or(fallback_ctx);
                            let modalities = m
                                .get("architecture")
                                .and_then(|x| x.get("input_modalities"))
                                .and_then(|x| x.as_array())
                                .cloned()
                                .unwrap_or_default();
                            Some(json!({
                                "id": id,
                                "object": "model",
                                "owned_by": "local",
                                "context_window": ctx,
                                "max_output_tokens": ctx,
                                "input_modalities": modalities,
                            }))
                        })
                        .collect();
                    if !data.is_empty() {
                        return Json(json!({ "object": "list", "data": data })).into_response();
                    }
                }
            }
        }
        let model = st.llm_model();
        return Json(json!({
            "object": "list",
            "data": [{
                "id": model,
                "object": "model",
                "owned_by": "local",
                "context_window": fallback_ctx,
                "max_output_tokens": fallback_ctx,
            }]
        }))
        .into_response();
    }
    let Some(upstream) = st.llm() else {
        return relay_err(StatusCode::SERVICE_UNAVAILABLE, "LLM_DISABLED", "中转站未开启大模型转发");
    };
    let models_upstream = Upstream {
        url: join_url(
            upstream.url.trim_end_matches("/chat/completions"),
            "/models",
        ),
        ..upstream
    };
    forward(&st, &models_upstream, Method::GET, Bytes::new(), None).await
}

/// 余额查询：本机模型模式返回本机模型标识，在线模式向上游余额接口转发。
/// 响应形状对齐手机端 ProviderApiClient 的 DeepSeek 风格解析，currency 留空让界面直接显示本机模型。
async fn balance(State(st): State<RelayState>) -> Response {
    if st.relay.llm.mode.trim().eq_ignore_ascii_case("local") {
        return Json(json!({
            "is_available": true,
            "balance_infos": [{
                "currency": "",
                "total_balance": "本机模型",
                "granted_balance": "",
                "topped_up_balance": ""
            }]
        }))
        .into_response();
    }
    let Some(upstream) = st.balance() else {
        return relay_err(
            StatusCode::SERVICE_UNAVAILABLE,
            "BALANCE_DISABLED",
            "中转站未开启余额查询",
        );
    };
    forward(&st, &upstream, Method::GET, Bytes::new(), None).await
}

/// 语音识别：本机 SenseVoice 优先，否则按上游协议转发 multipart / 百炼 JSON，
/// 统一向上返回 OpenAI 兼容的 `{"text": "..."}`。
async fn asr(State(st): State<RelayState>, headers: HeaderMap, body: Bytes) -> Response {
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if st.relay.local_asr.enabled {
        let Some(engine) = st.local_speech.as_ref() else {
            return relay_err(
                StatusCode::SERVICE_UNAVAILABLE,
                "LOCAL_ASR_UNAVAILABLE",
                "本机 sherpa-onnx 原生库不可用，请检查 [relay].sherpa_lib_dir",
            );
        };
        let Some(wav) = local_speech::extract_multipart_file(&body, ct) else {
            return relay_err(StatusCode::BAD_REQUEST, "INVALID", "缺少 multipart file 字段");
        };
        return match engine.transcribe(wav).await {
            Ok(text) => Json(json!({ "text": text })).into_response(),
            Err(e) => relay_err(StatusCode::BAD_GATEWAY, "LOCAL_ASR_FAILED", e.to_string()),
        };
    }
    let Some(upstream) = st.asr() else {
        return relay_err(StatusCode::SERVICE_UNAVAILABLE, "ASR_DISABLED", "中转站未开启语音识别转发");
    };
    // 百炼走 JSON + Base64 Data URI，响应在 output.text；其余厂商沿用 OpenAI multipart。
    if upstream.protocol == "dashscope_audio" {
        let Some(wav) = local_speech::extract_multipart_file(&body, ct) else {
            return relay_err(StatusCode::BAD_REQUEST, "INVALID", "缺少 multipart file 字段");
        };
        let model = if st.relay.asr.model.trim().is_empty() {
            multipart_model(&body, ct)
        } else {
            st.relay.asr.model.trim().to_string()
        };
        let payload = dashscope_asr_body(&wav, &model);
        let resp = match send_upstream(&st, &upstream, Method::POST, payload.to_vec(), Some("application/json")).await {
            Ok(v) => v,
            Err(e) => return e,
        };
        let Ok(v) = resp.json::<Value>().await else {
            return relay_err(StatusCode::BAD_GATEWAY, "ASR_PARSE_FAILED", "语音识别结果解析失败");
        };
        let text = v
            .get("output")
            .and_then(|o| o.get("text"))
            .and_then(|t| t.as_str())
            .unwrap_or("");
        return Json(json!({ "text": text })).into_response();
    }
    let (body, ct) = match upstream.protocol.as_str() {
        "deepseek_tools" => (strip_multipart_model(body, ct), ct),
        "openai_transcriptions" => (
            replace_multipart_model(body, ct, st.relay.asr.model.trim()),
            ct,
        ),
        _ => (body, ct),
    };
    let ct = if ct.is_empty() { None } else { Some(ct) };
    forward(&st, &upstream, Method::POST, body, ct).await
}

/// 语音合成：本机 Kokoro / VITS 优先，否则按上游协议转换请求并归一音频响应。
///
/// 输出格式由上游决定：DeepSeek / OpenAI / 智谱 / 硅基流动 / 百炼为 WAV，
/// MiniMax / ElevenLabs 为 MP3；手机端按响应 Content-Type 选择播放器与缓存后缀。
async fn tts(State(st): State<RelayState>, _headers: HeaderMap, body: Bytes) -> Response {
    if st.relay.local_tts.enabled {
        let Some(engine) = st.local_speech.as_ref() else {
            return relay_err(
                StatusCode::SERVICE_UNAVAILABLE,
                "LOCAL_TTS_UNAVAILABLE",
                "本机 sherpa-onnx 原生库不可用，请检查 [relay].sherpa_lib_dir",
            );
        };
        let Ok(v) = serde_json::from_slice::<Value>(&body) else {
            return relay_err(StatusCode::BAD_REQUEST, "INVALID", "合成请求必须是 JSON");
        };
        let text = v.get("input").and_then(|s| s.as_str()).unwrap_or("");
        if text.trim().is_empty() {
            return relay_err(StatusCode::BAD_REQUEST, "INVALID", "待合成文本为空");
        }
        // 手机端音色可以是 Kokoro 音色 id 或数字 sid；非法值回退配置默认音色。
        let requested = v.get("voice").and_then(|s| s.as_str()).unwrap_or("");
        let speaker = local_speaker(&st.relay.local_tts, requested);
        return match engine
            .synthesize(text, speaker, st.relay.local_tts.speed)
            .await
        {
            Ok(wav) => audio_response("audio/wav", wav),
            Err(e) => relay_err(StatusCode::BAD_GATEWAY, "LOCAL_TTS_FAILED", e.to_string()),
        };
    }
    let Some(mut upstream) = st.tts() else {
        return relay_err(StatusCode::SERVICE_UNAVAILABLE, "TTS_DISABLED", "中转站未开启语音合成转发");
    };
    // 请求发出前归一音色：清单外的音色直接回退配置默认；
    // 上游若仍返回错误，send_upstream 按原状态码与脱敏错误体转回手机，不做重试掩盖。
    let chosen_voice = resolve_upstream_voice(&st.relay.tts, &caller_voice_from_body(&body));
    let body = set_body_voice(body, &chosen_voice);
    // ElevenLabs 的音色写在 URL 路径里：仅当配置留空时允许用归一后的合法音色。
    if upstream.protocol == "elevenlabs_tts" && st.relay.tts.voice.trim().is_empty() {
        let base = st.relay.tts.base_url.trim().trim_end_matches('/');
        if let Some(url) = elevenlabs_tts_url(base, &chosen_voice) {
            upstream.url = url;
        }
    }
    let body = prepare_tts_body(body, &st.relay.tts, &upstream.protocol);
    let resp = match send_upstream(&st, &upstream, Method::POST, body.to_vec(), Some("application/json")).await {
        Ok(v) => v,
        Err(e) => return e,
    };
    let declared_type = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();
    let raw = match resp.bytes().await {
        Ok(b) => b.to_vec(),
        Err(e) => {
            return relay_err(
                StatusCode::BAD_GATEWAY,
                "UPSTREAM_UNAVAILABLE",
                sanitize(&format!("上游音频读取失败：{e:#}"), &st.secrets()),
            )
        }
    };
    if raw.len() > st.relay.max_body_bytes {
        return relay_err(StatusCode::BAD_GATEWAY, "AUDIO_TOO_LARGE", "上游音频超出大小限制");
    }
    match upstream.protocol.as_str() {
        "minimax_t2a" => {
            // MiniMax 非流式 t2a_v2 默认以 hex 字符串返回 MP3。
            let Ok(v) = serde_json::from_slice::<Value>(&raw) else {
                return relay_err(StatusCode::BAD_GATEWAY, "TTS_PARSE_FAILED", "语音合成结果解析失败");
            };
            if let Some(code) = v
                .get("base_resp")
                .and_then(|b| b.get("status_code"))
                .and_then(|c| c.as_i64())
                .filter(|c| *c != 0)
            {
                return relay_err(
                    StatusCode::BAD_GATEWAY,
                    "UPSTREAM_TTS_FAILED",
                    format!("上游语音合成返回错误码 {code}"),
                );
            }
            let Some(hex) = v
                .get("data")
                .and_then(|d| d.get("audio"))
                .and_then(|a| a.as_str())
            else {
                return relay_err(StatusCode::BAD_GATEWAY, "TTS_PARSE_FAILED", "语音合成结果缺少音频");
            };
            let Some(mp3) = decode_hex(hex).filter(|b| is_mp3(b)) else {
                return relay_err(StatusCode::BAD_GATEWAY, "TTS_PARSE_FAILED", "语音合成结果损坏");
            };
            audio_response("audio/mpeg", mp3)
        }
        "dashscope_tts" => {
            // 百炼返回临时音频地址，由中转站在 https 白名单内二次下载，手机端无需持有临时链接。
            let Ok(v) = serde_json::from_slice::<Value>(&raw) else {
                return relay_err(StatusCode::BAD_GATEWAY, "TTS_PARSE_FAILED", "语音合成结果解析失败");
            };
            let Some(url) = v
                .get("output")
                .and_then(|o| o.get("audio"))
                .and_then(|a| a.get("url"))
                .and_then(|u| u.as_str())
            else {
                return relay_err(StatusCode::BAD_GATEWAY, "TTS_PARSE_FAILED", "语音合成结果缺少音频地址");
            };
            match download_audio(&st, url).await {
                Ok(wav) => audio_response("audio/wav", wav),
                Err(e) => e,
            }
        }
        _ => {
            let ct = if declared_type.trim().is_empty() {
                "audio/wav"
            } else {
                declared_type.as_str()
            };
            audio_response(ct, raw)
        }
    }
}

/// 拼 ElevenLabs 音色路径；音色只接受安全字符，避免路径注入。
fn elevenlabs_tts_url(base: &str, voice: &str) -> Option<String> {
    if voice.is_empty()
        || !voice
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || "-_.".contains(c))
    {
        return None;
    }
    Some(format!(
        "{}/v1/text-to-speech/{voice}?output_format=mp3_44100_128",
        base.trim_end_matches('/')
    ))
}

/// 按安全边界下载百炼返回的临时音频地址，只接受无凭证 https。
async fn download_audio(st: &RelayState, url: &str) -> std::result::Result<Vec<u8>, Response> {
    if !Config::is_safe_upstream_url(url) || !url.starts_with("https://") {
        return Err(relay_err(
            StatusCode::BAD_GATEWAY,
            "INVALID_AUDIO_URL",
            "上游音频地址不安全",
        ));
    }
    let resp = match st
        .client
        .get(url)
        .timeout(Duration::from_secs(st.relay.tts.timeout_secs.max(1)))
        .send()
        .await
    {
        Ok(v) => v,
        Err(e) => {
            return Err(relay_err(
                StatusCode::BAD_GATEWAY,
                "UPSTREAM_UNAVAILABLE",
                sanitize(&format!("音频下载失败：{e:#}"), &st.secrets()),
            ))
        }
    };
    if !resp.status().is_success() {
        return Err(relay_err(
            StatusCode::BAD_GATEWAY,
            "AUDIO_DOWNLOAD_FAILED",
            format!("上游音频下载返回 {}", resp.status().as_u16()),
        ));
    }
    let bytes = resp.bytes().await.map(|b| b.to_vec()).unwrap_or_default();
    if bytes.is_empty() || bytes.len() > st.relay.max_body_bytes {
        return Err(relay_err(
            StatusCode::BAD_GATEWAY,
            "AUDIO_DOWNLOAD_FAILED",
            "上游音频为空或超过大小限制",
        ));
    }
    Ok(bytes)
}

// ---- 启动 ----

/// 在 `--serve` 下按 `[relay]` 启动独立中转端口；未启用时直接返回。
pub async fn spawn(cfg: &Config, token: String) -> Result<()> {
    if !cfg.relay.enabled {
        return Ok(());
    }
    cfg.validate_relay()?;
    let addr = format!("{}:{}", cfg.relay.bind, cfg.relay.port);
    let listener = tokio::net::TcpListener::bind(&addr)
        .await
        .map_err(|e| anyhow!("中转站绑定 {addr} 失败：{e}"))?;
    let local = listener.local_addr()?;
    let state = RelayState::new(cfg, token);
    let llm = if state.llm().is_some() { "on" } else { "off" };
    let asr = if state.relay.local_asr.enabled && state.local_speech.is_some() {
        "local"
    } else if state.asr().is_some() {
        "on"
    } else {
        "off"
    };
    let tts = if state.relay.local_tts.enabled && state.local_speech.is_some() {
        "local"
    } else if state.tts().is_some() {
        "on"
    } else {
        "off"
    };
    let balance = if state.relay.llm.mode.trim().eq_ignore_ascii_case("local") {
        "local"
    } else if state.balance().is_some() {
        "on"
    } else {
        "off"
    };
    eprintln!("[relay] listening on http://{local} (llm={llm}, asr={asr}, tts={tts}, balance={balance})");
    tokio::spawn(async move {
        if let Err(e) = axum::serve(listener, router(state)).await {
            eprintln!("[relay] 服务异常退出：{e}");
        }
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;

    fn state() -> RelayState {
        let mut cfg = Config::default();
        cfg.api.base_url = "https://api.example.com/v1".into();
        cfg.api.api_key = "sk-upstream-secret".into();
        cfg.api.model = "demo-chat".into();
        cfg.relay.enabled = true;
        cfg.relay.asr.enabled = true;
        cfg.relay.asr.base_url = "https://asr.example.com/v1".into();
        cfg.relay.asr.api_key = "sk-asr-secret".into();
        cfg.relay.tts.enabled = true;
        cfg.relay.tts.base_url = "https://tts.example.com/v1".into();
        cfg.relay.tts.api_key = "sk-tts-secret".into();
        cfg.relay.tts.voice = "alloy".into();
        RelayState::new(&cfg, "relay-token".into())
    }

    #[test]
    fn llm_online_follows_api_and_local_uses_loopback() {
        let st = state();
        let up = st.llm().unwrap();
        assert_eq!(up.url, "https://api.example.com/v1/chat/completions");
        assert_eq!(up.api_key, "sk-upstream-secret");
        assert_eq!(st.llm_model(), "passthrough");

        let mut local = state();
        local.relay.llm.mode = "local".into();
        let up = local.llm().unwrap();
        assert_eq!(up.url, "http://127.0.0.1:8080/v1/chat/completions");
        assert_eq!(up.api_key, "local");

        let mut off = state();
        off.relay.llm.mode = "off".into();
        assert!(off.llm().is_none());
    }

    #[test]
    fn upstream_url_rejects_credentials_and_non_loopback_http() {
        assert!(Config::is_safe_upstream_url("https://api.example.com/v1"));
        assert!(Config::is_safe_upstream_url("http://127.0.0.1:8080/v1"));
        assert!(!Config::is_safe_upstream_url("https://user:pass@api.example.com"));
        assert!(!Config::is_safe_upstream_url("http://192.168.1.9:8080/v1"));
        assert!(!Config::is_safe_upstream_url("https://{host}/v1"));
    }

    #[test]
    fn asr_and_tts_map_protocol_paths() {
        let st = state();
        assert_eq!(st.asr().unwrap().url, "https://asr.example.com/v1/audio/transcriptions");
        assert_eq!(st.tts().unwrap().url, "https://tts.example.com/v1/audio/speech");

        let mut ds = state();
        ds.relay.asr.protocol = "deepseek_tools".into();
        ds.relay.tts.protocol = "deepseek_tools".into();
        assert_eq!(ds.asr().unwrap().url, "https://asr.example.com/v1/tools/asr");
        assert_eq!(ds.tts().unwrap().url, "https://tts.example.com/v1/tools/tts");
        let body = prepare_tts_body(
            Bytes::from(json!({"text": "你好", "format": "mp3"}).to_string()),
            &ds.relay.tts,
            "deepseek_tools",
        );
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["format"], "wav");
        assert_eq!(v["voice_id"], "alloy");
        assert_eq!(v["text"], "你好");
        let body = prepare_tts_body(
            Bytes::from(json!({"input": "你好", "response_format": "mp3", "voice": "stella"}).to_string()),
            &ds.relay.tts,
            "deepseek_tools",
        );
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["text"], "你好");
        assert_eq!(v["voice_id"], "stella");
        assert_eq!(v["format"], "wav");
        assert!(v.get("input").is_none());
    }

    #[test]
    fn llm_and_tts_body_prepare_and_multipart_strip() {
        let body = prepare_llm_body(
            Bytes::from(json!({"model": "caller", "messages": []}).to_string()),
            "fixed-model",
        );
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["model"], "fixed-model");

        let st = state();
        let body = prepare_tts_body(
            Bytes::from(json!({"input": "你好", "response_format": "mp3"}).to_string()),
            &st.relay.tts,
            "openai_speech",
        );
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["response_format"], "wav");
        assert_eq!(v["voice"], "alloy");

        let ct = "multipart/form-data; boundary=XYZ";
        let raw = "--XYZ\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\ngpt\r\n--XYZ\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n\r\nRIFF\r\n--XYZ--\r\n";
        let stripped = strip_multipart_model(Bytes::from_static(raw.as_bytes()), ct);
        let text = String::from_utf8(stripped.to_vec()).unwrap();
        assert!(!text.contains("name=\"model\""));
        assert!(text.contains("RIFF"));
    }

    #[test]
    fn sanitize_hides_all_upstream_secrets() {
        let st = state();
        let out = sanitize(
            "invalid key sk-asr-secret / sk-upstream-secret / sk-abcdef123456",
            &st.secrets(),
        );
        assert!(!out.contains("sk-asr-secret"));
        assert!(!out.contains("sk-upstream-secret"));
        assert!(out.contains("sk-***"));
    }

    #[test]
    fn balance_upstream_infers_deepseek_and_moonshot_paths() {
        let mut st = state();
        st.api.base_url = "https://api.deepseek.com/v1".into();
        assert_eq!(
            st.balance().unwrap().url,
            "https://api.deepseek.com/user/balance"
        );
        st.api.base_url = "https://api.moonshot.cn/v1".into();
        assert_eq!(
            st.balance().unwrap().url,
            "https://api.moonshot.cn/v1/users/me/balance"
        );
        // 本机模型模式不查上游余额
        st.relay.llm.mode = "local".into();
        assert!(st.balance().is_none());
    }

    #[tokio::test]
    async fn local_model_balance_displays_local_label() {
        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.llm.mode = "local".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        assert!(st.balance().is_none());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let client = reqwest::Client::new();
        let resp = client
            .get(format!("http://{addr}/user/balance"))
            .header("Authorization", "Bearer relay-token")
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["is_available"], true);
        assert_eq!(v["balance_infos"][0]["currency"], "");
        assert_eq!(v["balance_infos"][0]["total_balance"], "本机模型");
        // 无 token 仍拒绝
        let resp = client
            .get(format!("http://{addr}/v1/user/balance"))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
    }

    /// 本机模型列表带出 context_window / max_output_tokens，供手机端选模型后自动填最大输出。
    #[tokio::test]
    async fn local_models_expose_context_window_and_max_output_tokens() {
        let llama = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let llama_port = llama.local_addr().unwrap().port();
        let mock = axum::Router::new().route(
            "/v1/models",
            axum::routing::get(|| async {
                axum::Json(json!({
                    "object": "list",
                    "data": [{
                        "id": "qwen3-4b-q4_k_m",
                        "object": "model",
                        "architecture": {"input_modalities": ["text"]},
                        "meta": {"n_ctx": 8192}
                    }]
                }))
            }),
        );
        tokio::spawn(async move {
            let _ = axum::serve(llama, mock).await;
        });

        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.llm.mode = "local".into();
        cfg.local.port = llama_port;
        cfg.local.ctx_size = 4096;
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let v: Value = reqwest::Client::new()
            .get(format!("http://{addr}/models"))
            .header("Authorization", "Bearer relay-token")
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(v["data"][0]["id"], "qwen3-4b-q4_k_m");
        assert_eq!(v["data"][0]["context_window"], 8192);
        assert_eq!(v["data"][0]["max_output_tokens"], 8192);
        assert_eq!(v["data"][0]["input_modalities"][0], "text");
    }

    /// 本机有 sherpa-onnx 权重时跑一次真实 TTS → ASR 往返；其它机器自动跳过。
    #[tokio::test]
    async fn local_speech_roundtrip_when_models_present() {
        let asr_dir = std::path::Path::new("D:/Desktop/Workspace/asr/model/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17");
        let tts_dir = std::path::Path::new("D:/Desktop/Workspace/asr/tts-test/kokoro");
        if !asr_dir.join("model.int8.onnx").is_file() || !tts_dir.join("model.int8.onnx").is_file() {
            return;
        }
        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.local_asr.enabled = true;
        cfg.relay.local_asr.model = asr_dir.join("model.int8.onnx").to_string_lossy().into();
        cfg.relay.local_asr.tokens = asr_dir.join("tokens.txt").to_string_lossy().into();
        cfg.relay.local_tts.enabled = true;
        cfg.relay.local_tts.model = tts_dir.join("model.int8.onnx").to_string_lossy().into();
        cfg.relay.local_tts.tokens = tts_dir.join("tokens.txt").to_string_lossy().into();
        cfg.relay.local_tts.voices = tts_dir.join("voices.bin").to_string_lossy().into();
        cfg.relay.local_tts.lexicon = tts_dir.join("lexicon-zh.txt").to_string_lossy().into();
        cfg.relay.local_tts.rule_fsts = ["phone-zh.fst", "number-zh.fst", "date-zh.fst"]
            .iter()
            .map(|f| tts_dir.join(f).to_string_lossy().into())
            .collect();
        cfg.validate_relay().unwrap();
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let client = reqwest::Client::new();
        let phrase = "你好呀，今天过得怎么样？";
        let tts_resp = client
            .post(format!("http://{addr}/v1/audio/speech"))
            .header("Authorization", "Bearer relay-token")
            .json(&json!({"input": phrase, "response_format": "wav"}))
            .send()
            .await
            .unwrap();
        let tts_status = tts_resp.status();
        let wav = tts_resp.bytes().await.unwrap();
        assert_eq!(tts_status, StatusCode::OK, "TTS 失败：{}", String::from_utf8_lossy(&wav));
        assert!(wav.starts_with(b"RIFF"), "应返回 WAV 音频");
        let boundary = "----RelayTestBoundary";
        let mut multipart = Vec::new();
        multipart.extend_from_slice(
            format!("--{boundary}\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n\r\n").as_bytes(),
        );
        multipart.extend_from_slice(
            format!("--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").as_bytes(),
        );
        multipart.extend_from_slice(&wav);
        multipart.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
        let asr_resp = client
            .post(format!("http://{addr}/v1/audio/transcriptions"))
            .header("Authorization", "Bearer relay-token")
            .header("Content-Type", format!("multipart/form-data; boundary={boundary}"))
            .body(multipart)
            .send()
            .await
            .unwrap();
        assert_eq!(asr_resp.status(), StatusCode::OK);
        let v: Value = asr_resp.json().await.unwrap();
        assert_eq!(v["text"], phrase);
    }

    #[test]
    fn relay_port_conflicts_are_rejected() {
        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.server.port = cfg.relay.port;
        assert!(cfg.validate_relay().is_err());
        cfg.server.port = 8787;
        cfg.openai.enabled = true;
        cfg.openai.port = cfg.relay.port;
        assert!(cfg.validate_relay().is_err());
        cfg.openai.enabled = false;
        assert!(cfg.validate_relay().is_ok());
    }

    #[tokio::test]
    async fn relay_requires_token_and_forwards_transparent_chat() {
        // 模拟上游 OpenAI 兼容服务，记录收到的请求体。
        let seen = std::sync::Arc::new(std::sync::Mutex::new(Vec::<Value>::new()));
        let seen2 = seen.clone();
        let app = axum::Router::new().route(
            "/v1/chat/completions",
            axum::routing::post(move |axum::Json(body): axum::Json<Value>| {
                let seen = seen2.clone();
                async move {
                    seen.lock().unwrap().push(body);
                    axum::Json(json!({
                        "id": "cmpl-1", "object": "chat.completion",
                        "choices": [{"index":0,"message":{"role":"assistant","content":"收到"},"finish_reason":"stop"}]
                    }))
                }
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.api.base_url = format!("http://{addr}/v1");
        cfg.api.api_key = "sk-local-upstream".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let relay_addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let client = reqwest::Client::new();
        let body = json!({
            "model": "caller-model",
            "messages": [
                {"role": "system", "content": "本地人格"},
                {"role": "user", "content": "你好"}
            ]
        });

        // 无 token → 401
        let resp = client
            .post(format!("http://{relay_addr}/v1/chat/completions"))
            .json(&body)
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // 带 token 且 system + messages 原样透传（透明代理口径）
        let resp = client
            .post(format!("http://{relay_addr}/v1/chat/completions"))
            .header("Authorization", "Bearer relay-token")
            .json(&body)
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["choices"][0]["message"]["content"], "收到");
        let seen = seen.lock().unwrap();
        assert_eq!(seen.len(), 1);
        assert_eq!(seen[0]["model"], "caller-model");
        assert_eq!(seen[0]["messages"][0]["content"], "本地人格");
    }

    /// 上游 401/429 等确定性错误按原状态码透传，并脱敏错误体，供手机端分类处理。
    #[tokio::test]
    async fn upstream_error_status_is_propagated_and_sanitized() {
        let app = axum::Router::new().route(
            "/v1/chat/completions",
            axum::routing::post(|| async {
                (
                    StatusCode::UNAUTHORIZED,
                    axum::Json(json!({"error": "invalid sk-upstream-secret"})),
                )
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.api.base_url = format!("http://{addr}/v1");
        cfg.api.api_key = "sk-upstream-secret".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let relay_addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let resp = reqwest::Client::new()
            .post(format!("http://{relay_addr}/v1/chat/completions"))
            .header("Authorization", "Bearer relay-token")
            .json(&json!({"model": "m", "messages": []}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["error"]["code"], "UPSTREAM_UNAUTHORIZED");
        assert!(!v["error"]["message"].as_str().unwrap().contains("sk-upstream-secret"));
    }

    /// 构造含非 UTF-8 二进制音频的 multipart，验证字节级处理不破坏音频。
    fn binary_multipart() -> (String, Bytes) {
        let ct = "multipart/form-data; boundary=RelayBin".to_string();
        let mut raw = Vec::new();
        raw.extend_from_slice(
            b"--RelayBin\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\ncaller-model\r\n",
        );
        raw.extend_from_slice(
            b"--RelayBin\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n",
        );
        raw.extend_from_slice(b"RIFF\x00\xff\xfe\x80WAVE");
        raw.extend_from_slice(b"\r\n--RelayBin--\r\n");
        (ct, Bytes::from(raw))
    }

    /// 对齐 Android ProviderCatalog.kt 的三种 ASR 协议：路径、鉴权头与 multipart 处理。
    #[test]
    fn asr_maps_all_vendor_protocols() {
        let mut st = state();
        let (ct, raw) = binary_multipart();

        st.relay.asr.protocol = "deepseek_tools".into();
        st.relay.asr.base_url = "https://api.deepseek.com/v1".into();
        let up = st.asr().unwrap();
        assert_eq!(up.url, "https://api.deepseek.com/v1/tools/asr");
        let stripped = strip_multipart_model(raw.clone(), &ct);
        assert!(!String::from_utf8_lossy(&stripped).contains("name=\"model\""));
        assert!(stripped.windows(5).any(|w| w == b"RIFF\x00"));

        st.relay.asr.protocol = "openai_transcriptions".into();
        st.relay.asr.base_url = "https://open.bigmodel.cn/api/paas/v4".into();
        st.relay.asr.model = "glm-asr-2512".into();
        let up = st.asr().unwrap();
        assert_eq!(up.url, "https://open.bigmodel.cn/api/paas/v4/audio/transcriptions");
        let replaced = replace_multipart_model(raw.clone(), &ct, &st.relay.asr.model);
        assert!(String::from_utf8_lossy(&replaced).contains("glm-asr-2512"));
        assert!(replaced.windows(5).any(|w| w == b"RIFF\x00"));
        assert_eq!(multipart_model(&raw, &ct), "caller-model");

        st.relay.asr.protocol = "dashscope_audio".into();
        st.relay.asr.base_url =
            "https://demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1".into();
        st.relay.asr.model = "qwen-audio-3.1-asr-flash".into();
        let up = st.asr().unwrap();
        assert_eq!(
            up.url,
            "https://demo.cn-beijing.maas.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"
        );
        assert_eq!(up.extra_headers[0], ("X-DashScope-SSE".into(), "disable".into()));
        let body = dashscope_asr_body(b"RIFFWAVE", &st.relay.asr.model);
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["model"], "qwen-audio-3.1-asr-flash");
        assert_eq!(v["parameters"]["sample_rate"], 16000);
        let uri = v["input"]["messages"][0]["content"][0]["input_audio"]["data"]
            .as_str()
            .unwrap();
        assert!(uri.starts_with("data:audio/wav;base64,"));
        assert_eq!(decode_hex("49443303").unwrap(), b"ID3\x03");
    }

    /// 对齐 Android TtsProtocolCodec.kt 的五种 TTS 协议请求体与鉴权方式。
    #[test]
    fn tts_maps_all_vendor_protocols() {
        let mut st = state();
        st.relay.tts.model = "vendor-model".into();
        let caller = Bytes::from(
            json!({"input": "你好", "voice": "caller-voice", "response_format": "mp3"}).to_string(),
        );

        let v: Value = serde_json::from_slice(&prepare_tts_body(
            caller.clone(),
            &st.relay.tts,
            "openai_speech",
        ))
        .unwrap();
        assert_eq!(v["input"], "你好");
        assert_eq!(v["response_format"], "wav");
        assert_eq!(v["model"], "vendor-model");
        assert_eq!(v["voice"], "alloy");

        st.relay.tts.protocol = "deepseek_tools".into();
        st.relay.tts.base_url = "https://api.deepseek.com/v1".into();
        st.relay.tts.voice = "stella".into();
        let up = st.tts().unwrap();
        assert_eq!(up.url, "https://api.deepseek.com/v1/tools/tts");
        assert_eq!(up.auth_header, "Authorization");
        let v: Value = serde_json::from_slice(&prepare_tts_body(
            caller.clone(),
            &st.relay.tts,
            &up.protocol,
        ))
        .unwrap();
        assert_eq!(v["text"], "你好");
        assert_eq!(v["voice_id"], "stella");
        assert_eq!(v["format"], "wav");
        assert_eq!(v["filter_markdown"], true);
        assert!(v.get("input").is_none());

        st.relay.tts.protocol = "dashscope_tts".into();
        st.relay.tts.base_url =
            "https://demo.cn-beijing.maas.aliyuncs.com/compatible-mode/v1".into();
        st.relay.tts.voice = "longanhuan_v3.1".into();
        let up = st.tts().unwrap();
        assert_eq!(
            up.url,
            "https://demo.cn-beijing.maas.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer"
        );
        let v: Value = serde_json::from_slice(&prepare_tts_body(
            caller.clone(),
            &st.relay.tts,
            &up.protocol,
        ))
        .unwrap();
        assert_eq!(v["input"]["text"], "你好");
        assert_eq!(v["input"]["voice"], "longanhuan_v3.1");
        assert_eq!(v["input"]["format"], "wav");
        assert_eq!(v["input"]["sample_rate"], 24000);

        st.relay.tts.protocol = "minimax_t2a".into();
        st.relay.tts.base_url = "https://api.minimax.cn/v1".into();
        st.relay.tts.voice = "female-shaonv".into();
        let up = st.tts().unwrap();
        assert_eq!(up.url, "https://api.minimax.cn/v1/t2a_v2");
        let v: Value = serde_json::from_slice(&prepare_tts_body(
            caller.clone(),
            &st.relay.tts,
            &up.protocol,
        ))
        .unwrap();
        assert_eq!(v["text"], "你好");
        assert_eq!(v["stream"], false);
        assert_eq!(v["output_format"], "hex");
        assert_eq!(v["voice_setting"]["voice_id"], "female-shaonv");
        assert_eq!(v["audio_setting"]["format"], "mp3");
        assert_eq!(v["audio_setting"]["sample_rate"], 32000);

        st.relay.tts.protocol = "elevenlabs_tts".into();
        st.relay.tts.base_url = "https://api.elevenlabs.io".into();
        st.relay.tts.voice = "voice123".into();
        let up = st.tts().unwrap();
        assert_eq!(
            up.url,
            "https://api.elevenlabs.io/v1/text-to-speech/voice123?output_format=mp3_44100_128"
        );
        assert_eq!(up.auth_header, "xi-api-key");
        assert!(up.auth_prefix.is_empty());
        let v: Value = serde_json::from_slice(&prepare_tts_body(
            caller,
            &st.relay.tts,
            &up.protocol,
        ))
        .unwrap();
        assert_eq!(v["text"], "你好");
        assert_eq!(v["model_id"], "vendor-model");
        assert!(v.get("voice").is_none());

        st.relay.tts.voice = "../evil".into();
        assert!(st.tts().is_none(), "音色里的路径穿越字符必须拒绝");
    }

    /// 端到端验证百炼 ASR 的 JSON 响应归一与 MiniMax hex MP3 解码。
    #[tokio::test]
    async fn vendor_asr_and_tts_responses_are_normalized() {
        let asr_mock = axum::Router::new().route(
            "/api/v1/services/aigc/multimodal-generation/generation",
            axum::routing::post(|| async { axum::Json(json!({"output": {"text": "你好世界"}})) }),
        );
        let asr_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let asr_addr = asr_listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(asr_listener, asr_mock).await;
        });

        let mp3 = b"ID3\x03\x00\x00\x00\x00\x00\x00";
        let mp3_hex = mp3.iter().map(|b| format!("{b:02x}")).collect::<String>();
        let minimax_mock = axum::Router::new().route(
            "/v1/t2a_v2",
            axum::routing::post(move || {
                let hex = mp3_hex.clone();
                async move {
                    axum::Json(json!({
                        "base_resp": {"status_code": 0},
                        "data": {"audio": hex}
                    }))
                }
            }),
        );
        let minimax_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let minimax_addr = minimax_listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(minimax_listener, minimax_mock).await;
        });

        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.asr.enabled = true;
        cfg.relay.asr.protocol = "dashscope_audio".into();
        cfg.relay.asr.base_url = format!("http://{asr_addr}");
        cfg.relay.asr.api_key = "sk-asr-secret".into();
        cfg.relay.asr.model = "qwen-audio-3.1-asr-flash".into();
        cfg.relay.tts.enabled = true;
        cfg.relay.tts.protocol = "minimax_t2a".into();
        cfg.relay.tts.base_url = format!("http://{minimax_addr}/v1");
        cfg.relay.tts.api_key = "sk-minimax-secret".into();
        cfg.relay.tts.voice = "female-shaonv".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });

        let client = reqwest::Client::new();
        let (ct, raw) = binary_multipart();
        let resp = client
            .post(format!("http://{addr}/v1/audio/transcriptions"))
            .header("Authorization", "Bearer relay-token")
            .header("Content-Type", &ct)
            .body(raw.to_vec())
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["text"], "你好世界");

        let resp = client
            .post(format!("http://{addr}/v1/audio/speech"))
            .header("Authorization", "Bearer relay-token")
            .json(&json!({"input": "你好", "response_format": "wav"}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(
            resp.headers()
                .get(header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok()),
            Some("audio/mpeg")
        );
        assert_eq!(resp.bytes().await.unwrap().as_ref(), mp3);
    }

    /// 端到端验证百炼临时音频地址的安全边界与 ElevenLabs xi-api-key 鉴权。
    #[tokio::test]
    async fn dashscope_audio_url_and_elevenlabs_auth_are_handled() {
        let dash_mock = axum::Router::new()
            .route(
                "/api/v1/services/audio/tts/SpeechSynthesizer",
                axum::routing::post(|axum::Json(body): axum::Json<Value>| async move {
                    assert_eq!(body["input"]["format"], "wav");
                    axum::Json(json!({
                        "output": {"audio": {"url": "https://user:pass@audio.example.com/tmp.wav"}}
                    }))
                }),
            );
        let dash_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dash_addr = dash_listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(dash_listener, dash_mock).await;
        });

        let eleven_mock = axum::Router::new().route(
            "/v1/text-to-speech/:voice",
            axum::routing::post(
                |axum::extract::Path(voice): axum::extract::Path<String>,
                 headers: HeaderMap,
                 axum::Json(_body): axum::Json<Value>| async move {
                    assert_eq!(voice, "voice123");
                    assert_eq!(
                        headers.get("xi-api-key").and_then(|v| v.to_str().ok()),
                        Some("sk-eleven-secret")
                    );
                    ([(header::CONTENT_TYPE, "audio/mpeg")], b"ID3\x03")
                },
            ),
        );
        let eleven_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let eleven_addr = eleven_listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(eleven_listener, eleven_mock).await;
        });

        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.tts.enabled = true;
        cfg.relay.tts.protocol = "dashscope_tts".into();
        cfg.relay.tts.base_url = format!("http://{dash_addr}");
        cfg.relay.tts.api_key = "sk-dash-secret".into();
        cfg.relay.tts.voice = "longanhuan_v3.1".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let resp = reqwest::Client::new()
            .post(format!("http://{addr}/v1/audio/speech"))
            .header("Authorization", "Bearer relay-token")
            .json(&json!({"input": "你好"}))
            .send()
            .await
            .unwrap();
        // 带凭证的临时地址必须 fail-closed，绝不把中转站变成任意 URL 下载器。
        assert_eq!(resp.status(), StatusCode::BAD_GATEWAY);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["error"]["code"], "INVALID_AUDIO_URL");

        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.tts.enabled = true;
        cfg.relay.tts.protocol = "elevenlabs_tts".into();
        cfg.relay.tts.base_url = format!("http://{eleven_addr}");
        cfg.relay.tts.api_key = "sk-eleven-secret".into();
        cfg.relay.tts.voice = "voice123".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        assert_eq!(
            st.tts().unwrap().url,
            format!("http://{eleven_addr}/v1/text-to-speech/voice123?output_format=mp3_44100_128")
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });
        let resp = reqwest::Client::new()
            .post(format!("http://{addr}/v1/audio/speech"))
            .header("Authorization", "Bearer relay-token")
            .json(&json!({"input": "你好"}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(resp.bytes().await.unwrap().as_ref(), b"ID3\x03");
    }

    /// 音色归一：清单外的音色回退默认，避免把错误音色发到上游或原生层。
    #[test]
    fn voice_selection_falls_back_to_default_when_invalid() {
        let mut local = crate::config::RelayLocalTtsConfig::default();
        local.kind = "kokoro".into();
        local.speaker = 0;
        assert_eq!(local_speaker(&local, "zf_xiaoxiao"), 47);
        assert_eq!(local_speaker(&local, "45"), 45);
        assert_eq!(local_speaker(&local, "stella"), 47);
        assert_eq!(local_speaker(&local, "999"), 47);
        assert_eq!(local_speaker(&local, "../evil"), 47);
        local.speaker = 46;
        assert_eq!(local_speaker(&local, "unknown"), 46);

        let mut tts = crate::config::RelayTtsConfig::default();
        tts.protocol = "deepseek_tools".into();
        tts.voice = "stella".into();
        assert_eq!(resolve_upstream_voice(&tts, "tide"), "tide");
        assert_eq!(resolve_upstream_voice(&tts, "alloy"), "stella");
        assert_eq!(resolve_upstream_voice(&tts, "../evil"), "stella");
        tts.protocol = "elevenlabs_tts".into();
        tts.voice = "voice123".into();
        tts.voices = "voice123|海星,voice456|暗潮".into();
        assert_eq!(resolve_upstream_voice(&tts, "voice456"), "voice456");
        assert_eq!(resolve_upstream_voice(&tts, "unknown"), "voice123");
    }

    /// 音色清单只回脱敏信息；非法音色先回退默认，上游错误按原状态码脱敏转回手机。
    #[tokio::test]
    async fn audio_models_and_upstream_error_are_exposed() {
        let bad_mock = axum::Router::new().route(
            "/tools/tts",
            axum::routing::post(|axum::Json(body): axum::Json<Value>| async move {
                if body["voice_id"] != "stella" {
                    return (StatusCode::BAD_REQUEST, "invalid voice_id: sk-mock-secret".to_string());
                }
                (StatusCode::BAD_REQUEST, "upstream error: sk-mock-secret".to_string())
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, bad_mock).await;
        });

        let mut cfg = Config::default();
        cfg.relay.enabled = true;
        cfg.relay.bind = "127.0.0.1".into();
        cfg.relay.tts.enabled = true;
        cfg.relay.tts.protocol = "deepseek_tools".into();
        cfg.relay.tts.base_url = format!("http://{addr}");
        cfg.relay.tts.api_key = "sk-tts-secret".into();
        cfg.relay.tts.voice = "stella".into();
        let st = RelayState::new(&cfg, "relay-token".into());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let relay_addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router(st)).await;
        });

        let client = reqwest::Client::new();
        let resp = client
            .get(format!("http://{relay_addr}/relay/audio/models"))
            .header("Authorization", "Bearer relay-token")
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["data"]["tts"]["voices"].as_array().unwrap().len(), 2);
        assert_eq!(v["data"]["tts"]["voices"][0]["id"], "stella");
        assert_eq!(v["data"]["tts"]["format"], "wav");
        assert_eq!(v["data"]["tts"]["ready"], true);

        let resp = client
            .post(format!("http://{relay_addr}/v1/audio/speech"))
            .header("Authorization", "Bearer relay-token")
            .json(&json!({"input": "你好", "voice": "unknown-voice"}))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
        let v: Value = resp.json().await.unwrap();
        assert_eq!(v["error"]["code"], "UPSTREAM_ERROR");
        let msg = v["error"]["message"].as_str().unwrap();
        assert!(!msg.contains("sk-mock-secret"));
        assert!(!msg.contains("sk-tts-secret"));
    }
}
