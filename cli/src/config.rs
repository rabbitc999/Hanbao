//! 配置加载：TOML 文件为基底，环境变量覆盖敏感/常用项。
//!
//! 之所以支持环境变量覆盖，是因为 API Key 不该写进会被 git 跟踪的文件；
//! CI / 临时换模型时也只改环境变量，不动配置文件。

use anyhow::{Context, Result};
use serde::Deserialize;
use std::collections::HashMap;
use std::path::{Path, PathBuf};

// ---- 配置结构 ----

/// 根配置：聚合 API、应用、宿主桥、同步与插件设置。
#[derive(Debug, Clone, Deserialize)]
pub struct Config {
    #[serde(default)]
    pub api: ApiConfig,
    #[serde(default)]
    pub app: AppConfig,
    /// 宿主环境：手机端 bridge 能力的 PC 降级（坐标 / 天气 / 密钥 / 搜索）。
    #[serde(default)]
    pub host: HostConfig,
    /// 手机备份同步服务（--sync 模式），与手机备份到电脑 / 从电脑加载对接。
    #[serde(default)]
    pub sync: SyncConfig,
    /// QQ 机器人配置：凭证、白名单、模板角色、出站显示策略等（--serve 全量服务自动启动）。
    #[serde(default)]
    pub qq: QqConfig,
    /// 本地 HTTP/WS API（--serve 模式，给本地 GUI 对接）。
    #[serde(default)]
    pub server: ServerConfig,
    /// 微信 ClawBot（iLink）通道：扫码登录凭据在 data_dir/weixin/credentials.json（--serve 全量服务自动启动）。
    #[serde(default)]
    pub weixin: WeixinConfig,
    /// 限流 / 风控时的持久化待发队列（QQ 与微信共用）。
    #[serde(default)]
    pub outbox: crate::outbox::OutboxConfig,
    /// 手机 OpenAI 兼容端点（独立端口，与管理 API 互斥）。
    #[serde(default)]
    pub openai: OpenAiServerConfig,
    /// 本机模型部署（llama.cpp / llama-server）：运行时探测、权重路径与进程托管。
    #[serde(default)]
    pub local: LocalConfig,
    /// 手机端中转站（--serve 下按需启用，独立端口转发大模型 / ASR / TTS）。
    #[serde(default)]
    pub relay: RelayConfig,
    /// plugin id → 插件配置（enabled + 自定义 settings）。
    #[serde(default)]
    pub plugins: HashMap<String, PluginConfig>,
}

/// PC 没有 GPS / Keystore / 系统搜索桥，统一用配置替代。
#[derive(Debug, Clone, Deserialize, Default)]
pub struct HostConfig {
    /// 纬度，0 表示未配置。
    #[serde(default)]
    pub latitude: f64,
    /// 经度，0 表示未配置。
    #[serde(default)]
    pub longitude: f64,
    /// 位置描述，如北京市海淀区，注入提示词用。
    #[serde(default)]
    pub location_description: String,
    /// 密钥名 → 环境变量名；插件 host_secret_get 按密钥名查这里的环境变量。
    #[serde(default)]
    pub secrets: HashMap<String, String>,
}

/// QQ 机器人配置。凭证允许环境变量覆盖（`QQBOT_APP_ID` / `QQBOT_APP_SECRET`），
/// 不进日志、不进 API 响应。
///
/// 兼容保留 `enabled`：旧配置里 `[qq].enabled` 已不再控制通道启停——
/// `--serve` 全量服务下只要凭证齐全就启动 QQ 通道，启动失败只告警，不影响本地 API；
/// 关闭通道应清空凭证或不再配置 `[qq]`。
#[derive(Debug, Clone, Deserialize)]
pub struct QqConfig {
    /// 开关位，`--serve` 下不生效。
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub app_id: String,
    #[serde(default)]
    pub app_secret: String,
    /// 开放平台 API 基址（默认 api.sgroup.qq.com）。
    #[serde(default = "default_qq_api_base")]
    pub api_base: String,
    /// token 端点基址（默认 bots.qq.com）。
    #[serde(default = "default_qq_token_base")]
    pub token_base_url: String,
    /// 私聊会话克隆自哪个模板角色。
    #[serde(default = "default_qq_bot_template")]
    pub bot_template: String,
    /// 群聊会话克隆自哪个模板角色。
    #[serde(default = "default_qq_group_template")]
    pub group_template: String,
    /// 私聊访问模式：open / allowlist / disabled（默认 allowlist，空名单拒绝所有人）。
    #[serde(default = "default_c2c_mode")]
    pub c2c_mode: String,
    #[serde(default)]
    pub c2c_allow: Vec<String>,
    /// 群聊访问模式：open / allowlist / disabled（默认 open，群自带进群门槛 + @bot）。
    #[serde(default = "default_group_mode")]
    pub group_mode: String,
    #[serde(default)]
    pub group_allow: Vec<String>,
    /// 群里是否必须 @bot 才触发（默认 true）。
    #[serde(default = "default_true")]
    pub require_mention: bool,
    /// 群聊关系是否随聊天演化（默认 false：群只当公共聊天）。
    #[serde(default)]
    pub group_relation_evolve: bool,
    /// 每个群的管理员成员 openid 列表：group_openid → [member_openid]。
    #[serde(default)]
    pub group_admins: HashMap<String, Vec<String>>,
    /// 图片出站分辨率：720p / 1080p / 2K / 4K。
    #[serde(default = "default_qq_image_resolution")]
    pub image_resolution: String,
    /// 可选 CJK 字体文件路径（SVG 文字渲染用）。
    #[serde(default)]
    pub font_path: String,
    /// 发送前是否去掉每条气泡末尾标点（对齐手机端 ChatDisplayPolicy）。
    #[serde(default = "default_true")]
    pub strip_trailing_punctuation: bool,
    /// 正文里的空行（双换行）是否拆成多条气泡（对齐手机端 BubbleSplitter）。
    #[serde(default = "default_true")]
    pub split_double_newline: bool,
    /// 一次回复最多几条气泡；QQ 被动回复一个 msgId 最多 4 次，默认 4。
    #[serde(default = "default_qq_max_bubbles")]
    pub max_bubbles: usize,
    /// 允许以文件发送的扩展名白名单；空表示用内置默认集。
    #[serde(default)]
    pub file_ext_whitelist: Vec<String>,
    /// C2C 流式（仅保留配置位，M5 再做）。
    #[serde(default)]
    pub streaming: bool,
    /// 单条文本最大字符数（超出分片）。
    #[serde(default = "default_qq_chunk_limit")]
    pub text_chunk_limit: usize,
    /// 同 peer 合并队列最大缓冲条数；超过时丢弃新消息，防止单个 peer 无限堆积。
    #[serde(default = "default_qq_max_queue")]
    pub max_queue: usize,
    /// 实例闲置回收时间（秒，默认 30 分钟）。
    #[serde(default = "default_session_idle")]
    pub session_idle_timeout: u64,
    /// 是否拥有 markdown 权限（未过审机器人保持 false）。
    #[serde(default)]
    pub markdown_support: bool,
    /// 单轮最多发送文件数。
    #[serde(default = "default_qq_max_files")]
    pub file_max_per_turn: usize,
    /// 限流：每位发送者每分钟最多消息数；超限按批排队等额度而不是静默丢弃。
    #[serde(default = "default_qq_rate_sender")]
    pub rate_per_sender: usize,
    /// 限流：每个群（私聊按对端）每分钟最多消息数。
    #[serde(default = "default_qq_rate_group")]
    pub rate_per_group: usize,
    /// 限流：全机器人每分钟最多消息数。
    #[serde(default = "default_qq_rate_global")]
    pub rate_global: usize,
    #[serde(default)]
    pub debug: bool,
}

impl Default for QqConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            app_id: String::new(),
            app_secret: String::new(),
            api_base: default_qq_api_base(),
            token_base_url: default_qq_token_base(),
            bot_template: default_qq_bot_template(),
            group_template: default_qq_group_template(),
            c2c_mode: default_c2c_mode(),
            c2c_allow: Vec::new(),
            group_mode: default_group_mode(),
            group_allow: Vec::new(),
            require_mention: true,
            group_relation_evolve: false,
            group_admins: HashMap::new(),
            image_resolution: default_qq_image_resolution(),
            font_path: String::new(),
            strip_trailing_punctuation: true,
            split_double_newline: true,
            max_bubbles: default_qq_max_bubbles(),
            file_ext_whitelist: Vec::new(),
            streaming: false,
            text_chunk_limit: default_qq_chunk_limit(),
            max_queue: default_qq_max_queue(),
            session_idle_timeout: default_session_idle(),
            markdown_support: false,
            file_max_per_turn: default_qq_max_files(),
            rate_per_sender: default_qq_rate_sender(),
            rate_per_group: default_qq_rate_group(),
            rate_global: default_qq_rate_global(),
            debug: false,
        }
    }
}

/// 本地 HTTP/WS API 配置（给 GUI）。默认只绑 127.0.0.1。
#[derive(Debug, Clone, Deserialize)]
pub struct ServerConfig {
    /// 是否以全量服务形态启动，与 `--serve` 等价；旧配置中用于单独控制 API 的开关。
    #[serde(default)]
    pub enabled: bool,
    #[serde(default = "default_server_bind")]
    pub bind: String,
    #[serde(default = "default_server_port")]
    pub port: u16,
    /// Bearer token；留空则首次启动随机生成并写入 data_dir/server_token。
    #[serde(default)]
    pub token: String,
    /// 允许的跨源列表；默认仅本机 localhost / 127.0.0.1。
    #[serde(default)]
    pub cors_origins: Vec<String>,
    /// 可选：托管 GUI 静态产物的目录。
    #[serde(default)]
    pub serve_gui: String,
    /// 开机（登录）自启动：为 true 时每次以服务形态启动都会登记自启动项（Windows Run / Linux autostart / macOS LaunchAgent）。
    #[serde(default)]
    pub autostart: bool,
    /// Windows 下隐藏控制台窗口：为 true 且进程独占控制台时自动隐藏（从已有终端启动时不会藏掉用户的终端）。
    #[serde(default)]
    pub hide_console: bool,
}

impl Default for ServerConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            bind: default_server_bind(),
            port: default_server_port(),
            token: String::new(),
            cors_origins: Vec::new(),
            serve_gui: String::new(),
            autostart: false,
            hide_console: false,
        }
    }
}

// ---- 手机 OpenAI 兼容端点与本机模型配置 ----

/// 手机 OpenAI 兼容端点：物理隔离出独立端口，只暴露 `POST /chat/completions`，
/// 手机端 Base URL 直接填 `http://<host>:<port>`（客户端自动补 `/chat/completions`）。
#[derive(Debug, Clone, Deserialize)]
pub struct OpenAiServerConfig {
    /// 是否启用独立 OpenAI 端点。
    #[serde(default)]
    pub enabled: bool,
    /// 监听地址；默认 0.0.0.0 供手机局域网访问（仍受 Bearer token 保护）。
    #[serde(default = "default_openai_bind")]
    pub bind: String,
    /// 端口；必须与管理 API 端口不同，否则启动报错。
    #[serde(default = "default_openai_port")]
    pub port: u16,
}

/// 独立 OpenAI 端点的默认配置：关闭、监听所有网卡、端口 8894。
impl Default for OpenAiServerConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            bind: default_openai_bind(),
            port: default_openai_port(),
        }
    }
}

/// 独立 OpenAI 端点默认监听地址（0.0.0.0，供手机局域网访问）。
fn default_openai_bind() -> String {
    "0.0.0.0".into()
}
/// 独立 OpenAI 端点默认端口（与管理 API 8893 互斥）。
fn default_openai_port() -> u16 {
    8894
}

/// 微信 ClawBot（iLink）通道配置。
/// 登录后拿到的是个人 ClawBot 的 `bot_token`，不是 AppID/Secret；凭据只存在 `data_dir/weixin/credentials.json`。
///
/// 与 [`QqConfig`] 一样，`enabled` 已不再控制 `--serve` 下的通道启停：
/// 存在登录凭据即尝试启动，扫码换绑可走管理台，未登录也不阻塞其它服务。
#[derive(Debug, Clone, Deserialize)]
pub struct WeixinConfig {
    /// 开关位，`--serve` 下不生效。
    #[serde(default)]
    pub enabled: bool,
    /// iLink 服务端，默认 `https://ilinkai.weixin.qq.com`（登录返回 redirect_host 时由运行时切换）。
    #[serde(default = "default_weixin_base_url")]
    pub base_url: String,
    /// 模板角色：每个微信用户首次发消息时克隆一份（`wxBot@<hash8>`），会话 / 记忆 / 关系互相隔离。
    #[serde(default = "default_weixin_template")]
    pub bot_template: String,
    /// 可选：用哪个已有角色作为克隆源（填空则用 `wxBot` 模板本身）。
    /// 例：`default_character = "小雪"` → 微信用户拿到的是小雪的副本人设（目录仍是 `wxBot@hash`）。
    #[serde(default)]
    pub default_character: String,
    /// 允许的微信用户 id 白名单；空 = 不限制（只靠 ClawBot 自身的绑定关系）。
    #[serde(default)]
    pub allow_users: Vec<String>,
    /// 单条回复最大字符数（超出按行切分）。
    #[serde(default = "default_weixin_chunk")]
    pub max_chunk: usize,
    /// 两次发送的最小间隔（毫秒，规避 iLink 限流）。
    #[serde(default = "default_weixin_interval")]
    pub send_interval_ms: u64,
    /// 长轮询超时（毫秒，默认 35s）。
    #[serde(default = "default_weixin_poll_timeout")]
    pub poll_timeout_ms: u64,
    #[serde(default)]
    pub debug: bool,
}

impl Default for WeixinConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            base_url: default_weixin_base_url(),
            bot_template: default_weixin_template(),
            default_character: String::new(),
            allow_users: Vec::new(),
            max_chunk: default_weixin_chunk(),
            send_interval_ms: default_weixin_interval(),
            poll_timeout_ms: default_weixin_poll_timeout(),
            debug: false,
        }
    }
}

/// 出站显示与图片配置的可热更新部分：GUI 通过 `/qq/config` 修改后落到 `data_dir/qq_config.json`，
/// 下一个 turn 生效。与 [`QqConfig`] 拆开是为了避免把凭证一起序列化出去。
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(default)]
pub struct QqDisplayConfig {
    pub strip_trailing_punctuation: bool,
    pub split_double_newline: bool,
    pub max_bubbles: usize,
    pub image_resolution: String,
    pub file_ext_whitelist: Vec<String>,
}

impl Default for QqDisplayConfig {
    fn default() -> Self {
        Self {
            strip_trailing_punctuation: true,
            split_double_newline: true,
            max_bubbles: 4,
            image_resolution: "1080p".into(),
            file_ext_whitelist: Vec::new(),
        }
    }
}

impl QqDisplayConfig {
    /// 从配置段建立初始值。
    pub fn from_qq(q: &QqConfig) -> Self {
        Self {
            strip_trailing_punctuation: q.strip_trailing_punctuation,
            split_double_newline: q.split_double_newline,
            max_bubbles: q.max_bubbles.max(1),
            image_resolution: q.image_resolution.clone(),
            file_ext_whitelist: q.file_ext_whitelist.clone(),
        }
    }
}

/// 手机备份同步服务的可选配置。`--sync` 模式下生效；命令行参数优先于这里。
#[derive(Debug, Clone, Deserialize)]
pub struct SyncConfig {
    #[serde(default = "default_sync_bind")]
    pub bind: String,
    #[serde(default = "default_sync_port")]
    pub port: u16,
    #[serde(default = "default_sync_dir")]
    pub dir: String,
}

/// 同步配置的默认值实现。
impl Default for SyncConfig {
    /// 用各字段的默认函数填充同步配置。
    fn default() -> Self {
        Self {
            bind: default_sync_bind(),
            port: default_sync_port(),
            dir: default_sync_dir(),
        }
    }
}

impl HostConfig {
    /// 转成插件宿主环境；密钥只从环境变量读，不进配置文件。
    /// `provider_capabilities` 由调用方从 `[api.capabilities]` 传入脱敏快照。
    pub fn to_env(&self, provider_capabilities: serde_json::Value) -> crate::plugin::host::HostEnv {
        let mut secrets = HashMap::new();
        for (name, var) in &self.secrets {
            if let Ok(v) = std::env::var(var) {
                if !v.trim().is_empty() {
                    secrets.insert(name.clone(), v);
                }
            }
        }
        crate::plugin::host::HostEnv {
            latitude: self.latitude,
            longitude: self.longitude,
            location_description: self.location_description.clone(),
            secrets,
            provider_capabilities,
        }
    }
}

/// 服务商能力声明（与手机端 `ai_providers` 的能力开关对齐）。
///
/// 只声明端点能做什么，绝不填 API Key；文件解析必须同时给 https `files_api` 才生效，
/// 否则按未开启处理（fail-closed，CLI 内部不做本地文字抽取）。
#[derive(Debug, Clone, Default, Deserialize)]
pub struct ProviderCapabilitiesConfig {
    #[serde(default)]
    pub supports_vision: bool,
    #[serde(default)]
    pub supports_web_search: bool,
    #[serde(default)]
    pub supports_file_parsing: bool,
    #[serde(default)]
    pub files_api: String,
    #[serde(default)]
    pub web_search_api: String,
}

impl ProviderCapabilitiesConfig {
    /// 生成插件 / 本地 API 可见的脱敏能力快照。
    pub fn snapshot(&self) -> serde_json::Value {
        crate::provider_capabilities::snapshot(
            self.supports_vision,
            self.supports_web_search,
            self.supports_file_parsing,
            &self.files_api,
            &self.web_search_api,
        )
    }
}

/// AI 接口配置：端点、密钥、模型、采样参数、超时与服务商能力声明。
#[derive(Debug, Clone, Deserialize)]
pub struct ApiConfig {
    #[serde(default = "default_base_url")]
    pub base_url: String,
    #[serde(default)]
    pub api_key: String,
    #[serde(default = "default_model")]
    pub model: String,
    #[serde(default = "default_temperature")]
    pub temperature: f32,
    #[serde(default)]
    pub max_tokens: u32,
    #[serde(default = "default_stream")]
    pub stream: bool,
    #[serde(default = "default_timeout")]
    pub timeout_secs: u64,
    #[serde(default)]
    pub capabilities: ProviderCapabilitiesConfig,
}

/// 本机模型部署配置：将外部 llama-server 托管为本机 OpenAI 兼容端点。
///
/// 只保存参数与路径，不打包推理引擎与模型权重；`[api]` 由 `--local-setup` 或
/// `/local use` 改写为 `127.0.0.1:<port>/v1`，从而复用现有 AiClient 全链路。
#[derive(Debug, Clone, Deserialize)]
pub struct LocalConfig {
    /// 是否启用本机模型部署（为 true 时允许本地回环端点省略 api_key）。
    #[serde(default)]
    pub enabled: bool,
    /// llama-server 路径；"auto" 表示按环境变量与 PATH 查找。
    #[serde(default = "default_local_runtime")]
    pub runtime: String,
    /// 当前 GGUF 权重路径（相对路径解析到当前工作目录）。
    #[serde(default)]
    pub model_path: String,
    /// 指定后端设备名（来自 --list-devices）；空表示自动选择。
    #[serde(default)]
    pub devices: Vec<String>,
    /// 卸载到 GPU 的层数：-1=all，0=纯 CPU，N=指定层数。
    #[serde(default = "default_local_n_gpu_layers")]
    pub n_gpu_layers: i32,
    /// 上下文长度（KV cache 大小，直接决定显存占用）。
    #[serde(default = "default_local_ctx_size")]
    pub ctx_size: u32,
    /// 是否启用 Flash Attention（省显存，张量并行 / 量化 KV 需要）。
    #[serde(default = "default_true")]
    pub flash_attn: bool,
    /// 是否默认开启模型思考（Qwen3 / DeepSeek-R1-Distill）。
    #[serde(default = "default_true")]
    pub thinking: bool,
    /// 推理 token 预算；0=关闭思考，-1=不限。
    #[serde(default = "default_local_reasoning_budget")]
    pub reasoning_budget: i64,
    /// llama-server 监听端口（固定只绑 127.0.0.1，被占用时自动顺延）。
    #[serde(default = "default_local_port")]
    pub port: u16,
    /// CLI 启动时自动拉起 llama-server（若 /health 已有服务则直接接管）。
    #[serde(default = "default_true")]
    pub auto_start: bool,
    /// 模型加载等待上限（秒）：大模型从磁盘 mmap 到显存可能需要几分钟。
    #[serde(default = "default_local_startup_timeout")]
    pub startup_timeout_secs: u64,
}

impl Default for LocalConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            runtime: default_local_runtime(),
            model_path: String::new(),
            devices: Vec::new(),
            n_gpu_layers: default_local_n_gpu_layers(),
            ctx_size: default_local_ctx_size(),
            flash_attn: true,
            thinking: true,
            reasoning_budget: default_local_reasoning_budget(),
            port: default_local_port(),
            auto_start: true,
            startup_timeout_secs: default_local_startup_timeout(),
        }
    }
}

// ---- 手机端中转站 ----

/// 手机端中转站配置：把在线大模型 / ASR / TTS 与本机离线模型收拢到同一个局域网入口。
///
/// 密钥只放本机 config.toml（不进仓库）或环境变量；手机端只需持有中转站的 Bearer token，
/// 不直接接触上游服务商 Key。每个能力可独立开关，未声明的能力返回 503，不猜测上游路径。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayConfig {
    /// 是否启用中转站（--serve 下生效）。
    #[serde(default)]
    pub enabled: bool,
    /// 监听地址；默认 0.0.0.0 供手机局域网访问（仍受 Bearer token 保护）。
    #[serde(default = "default_relay_bind")]
    pub bind: String,
    /// 独立端口；必须与管理 API / OpenAI 端点互斥。
    #[serde(default = "default_relay_port")]
    pub port: u16,
    /// 单次请求体上限（字节），默认 32 MiB，主要约束 ASR 音频上传。
    #[serde(default = "default_relay_max_body")]
    pub max_body_bytes: usize,
    /// 大模型转发配置（在线服务或本机 llama-server）。
    #[serde(default)]
    pub llm: RelayLlmConfig,
    /// 语音识别转发配置。
    #[serde(default)]
    pub asr: RelayAsrConfig,
    /// 语音合成转发配置。
    #[serde(default)]
    pub tts: RelayTtsConfig,
    /// 余额查询转发配置；本机模型模式下固定返回本机模型标识。
    #[serde(default)]
    pub balance: RelayBalanceConfig,
    /// sherpa-onnx 原生动态库目录；留空时自动探测本机 Python 包中的 lib 目录。
    #[serde(default)]
    pub sherpa_lib_dir: String,
    /// 本机离线语音推理超时（秒），首次加载模型可能较慢。
    #[serde(default = "default_relay_local_speech_timeout")]
    pub local_speech_timeout_secs: u64,
    /// 本机离线 ASR（SenseVoice / sherpa-onnx）。
    #[serde(default)]
    pub local_asr: RelayLocalAsrConfig,
    /// 本机离线 TTS（Kokoro / VITS / sherpa-onnx）。
    #[serde(default)]
    pub local_tts: RelayLocalTtsConfig,
}

impl Default for RelayConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            bind: default_relay_bind(),
            port: default_relay_port(),
            max_body_bytes: default_relay_max_body(),
            llm: RelayLlmConfig::default(),
            asr: RelayAsrConfig::default(),
            tts: RelayTtsConfig::default(),
            balance: RelayBalanceConfig::default(),
            sherpa_lib_dir: String::new(),
            local_speech_timeout_secs: default_relay_local_speech_timeout(),
            local_asr: RelayLocalAsrConfig::default(),
            local_tts: RelayLocalTtsConfig::default(),
        }
    }
}

/// 中转站大模型上游：`online` 走在线 OpenAI 兼容服务，`local` 走本机 llama-server，`off` 关闭。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayLlmConfig {
    /// 运行模式：online / local / off。
    #[serde(default = "default_relay_llm_mode")]
    pub mode: String,
    /// 可选：覆盖 [api].base_url；留空跟随 [api]。
    #[serde(default)]
    pub base_url: String,
    /// 可选：上游 API Key；留空跟随 [api].api_key。
    #[serde(default)]
    pub api_key: String,
    /// 可选：固定对外 / 向上游使用的模型名；留空透传调用方 model 或跟随 [api].model。
    #[serde(default)]
    pub model: String,
    /// 单次请求超时（秒）。
    #[serde(default = "default_relay_timeout")]
    pub timeout_secs: u64,
}

impl Default for RelayLlmConfig {
    fn default() -> Self {
        Self {
            mode: default_relay_llm_mode(),
            base_url: String::new(),
            api_key: String::new(),
            model: String::new(),
            timeout_secs: default_relay_timeout(),
        }
    }
}

/// 中转站 ASR 上游：按 Android 已有协议族转发，路径由 [relay.asr].protocol 决定。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayAsrConfig {
    #[serde(default)]
    pub enabled: bool,
    /// 上游协议：openai_transcriptions / deepseek_tools / dashscope_audio。
    #[serde(default = "default_relay_asr_protocol")]
    pub protocol: String,
    /// 上游 Base URL（填到 /v1 为止，或百炼的兼容根地址）。
    #[serde(default)]
    pub base_url: String,
    #[serde(default)]
    pub api_key: String,
    /// 可选：上游识别模型名；留空透传调用方字段。
    #[serde(default)]
    pub model: String,
    #[serde(default = "default_relay_timeout")]
    pub timeout_secs: u64,
}

impl Default for RelayAsrConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            protocol: default_relay_asr_protocol(),
            base_url: String::new(),
            api_key: String::new(),
            model: String::new(),
            timeout_secs: default_relay_timeout(),
        }
    }
}

/// 中转站 TTS 上游：按 Android 已有协议族转发，按上游实际格式返回 WAV 或 MP3。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayTtsConfig {
    #[serde(default)]
    pub enabled: bool,
    /// 上游协议：openai_speech / deepseek_tools / dashscope_tts / minimax_t2a / elevenlabs_tts。
    #[serde(default = "default_relay_tts_protocol")]
    pub protocol: String,
    #[serde(default)]
    pub base_url: String,
    #[serde(default)]
    pub api_key: String,
    /// 可选：上游合成模型名；留空透传调用方字段。
    #[serde(default)]
    pub model: String,
    /// 可选：默认音色；调用方未带 voice / voice_id 时补上。
    #[serde(default)]
    pub voice: String,
    /// 可选音色白名单与显示名，格式 id|显示名,id2|显示名2；用于私有音色或覆盖公开列表。
    #[serde(default)]
    pub voices: String,
    #[serde(default = "default_relay_timeout")]
    pub timeout_secs: u64,
}

impl Default for RelayTtsConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            protocol: default_relay_tts_protocol(),
            base_url: String::new(),
            api_key: String::new(),
            model: String::new(),
            voice: String::new(),
            voices: String::new(),
            timeout_secs: default_relay_timeout(),
        }
    }
}

/// 中转站余额查询配置：在线模式向上游查询余额，本机模型模式返回本机模型标识。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayBalanceConfig {
    /// 是否允许在线模式转发余额查询。
    #[serde(default = "default_true")]
    pub enabled: bool,
    /// 可选：余额上游 Base URL；留空跟随大模型上游。
    #[serde(default)]
    pub base_url: String,
    /// 可选：余额上游 API Key；留空跟随大模型上游。
    #[serde(default)]
    pub api_key: String,
    /// 可选：上游余额路径；留空按域名推导（DeepSeek /user/balance、Kimi /v1/users/me/balance）。
    #[serde(default)]
    pub path: String,
    #[serde(default = "default_relay_timeout")]
    pub timeout_secs: u64,
}

impl Default for RelayBalanceConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            base_url: String::new(),
            api_key: String::new(),
            path: String::new(),
            timeout_secs: default_relay_timeout(),
        }
    }
}

/// 本机离线 ASR 配置：SenseVoice int8 模型由 sherpa-onnx 推理，不联网、不计费。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayLocalAsrConfig {
    #[serde(default)]
    pub enabled: bool,
    /// model.int8.onnx 绝对路径。
    #[serde(default)]
    pub model: String,
    /// tokens.txt 绝对路径。
    #[serde(default)]
    pub tokens: String,
    /// 识别语言；auto 自动检测，也可写 zh / en / ja / ko / yue。
    #[serde(default = "default_relay_asr_language")]
    pub language: String,
    #[serde(default = "default_relay_num_threads")]
    pub num_threads: usize,
}

impl Default for RelayLocalAsrConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            model: String::new(),
            tokens: String::new(),
            language: default_relay_asr_language(),
            num_threads: default_relay_num_threads(),
        }
    }
}

/// 本机离线 TTS 配置：Kokoro 或 VITS 模型由 sherpa-onnx 推理，统一返回 WAV。
#[derive(Debug, Clone, Deserialize)]
pub struct RelayLocalTtsConfig {
    #[serde(default)]
    pub enabled: bool,
    /// 模型类型：kokoro / vits。
    #[serde(default = "default_relay_tts_kind")]
    pub kind: String,
    /// model.int8.onnx 绝对路径。
    #[serde(default)]
    pub model: String,
    /// tokens.txt 绝对路径。
    #[serde(default)]
    pub tokens: String,
    /// Kokoro 的 voices.bin 绝对路径；vits 不需要。
    #[serde(default)]
    pub voices: String,
    /// 拼音 / 注音词典路径（Kokoro 用 lexicon-zh.txt，VITS 用 lexicon.txt）。
    #[serde(default)]
    pub lexicon: String,
    /// 文本正则化 FST 文件列表（phone / number / date 等）。
    #[serde(default)]
    pub rule_fsts: Vec<String>,
    /// 默认说话人编号；手机端传数字音色时覆盖。
    #[serde(default)]
    pub speaker: i32,
    /// 默认语速，1.0 为原速。
    #[serde(default = "default_relay_tts_speed")]
    pub speed: f32,
    #[serde(default = "default_relay_num_threads")]
    pub num_threads: usize,
}

impl Default for RelayLocalTtsConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            kind: default_relay_tts_kind(),
            model: String::new(),
            tokens: String::new(),
            voices: String::new(),
            lexicon: String::new(),
            rule_fsts: Vec::new(),
            speaker: 0,
            speed: default_relay_tts_speed(),
            num_threads: default_relay_num_threads(),
        }
    }
}

/// 应用行为配置：系统提示词、历史上限、会话与插件目录。
#[derive(Debug, Clone, Deserialize)]
pub struct AppConfig {
    #[serde(default = "default_system_prompt")]
    pub system_prompt: String,
    #[serde(default = "default_history_limit")]
    pub history_limit: usize,
    #[serde(default = "default_sessions_dir")]
    pub sessions_dir: String,
    #[serde(default = "default_plugins_dir")]
    pub plugins_dir: String,
    /// 额外的插件根目录，按数组顺序扫描；为空时退回 plugins_dir。
    ///
    /// 为什么要支持多个：插件源码真相源是项目根 `plugins/`（[`plugins_dir`] 默认值即为它）。
    /// `app/src/main/assets/plugins/` 是构建脚本产物，虽然现在与 CLI 同为 Lua 5.4 字节码，
    /// 但 CLI 仍一律读源码真相源 `plugins/`，避免依赖构建产物是否生成。
    /// 额外的 plugin_paths 只用于挂载本地自定义插件目录。
    /// 同名插件以先出现的路径为准，避免两份实现互相覆盖。
    #[serde(default)]
    pub plugin_paths: Vec<String>,
    /// 是否连同 manifest 标记 `optional` 的可选插件一起加载。
    /// 默认 false 只加载核心插件（与默认 APK 口径一致），`--all-plugin` 或本项为 true 才加载全部。
    #[serde(default)]
    pub all_plugins: bool,
    /// 单聊伴侣数据目录（角色档案 / 会话 / 情绪 / 图片）。默认 .data。
    #[serde(default = "default_data_dir")]
    pub data_dir: String,
}

/// 默认启用的插件白名单：联网搜索与出行服务。
/// 其余插件（含 calculator 理科人设与工具箱）默认关闭，需要时在 `[plugins.<id>]` 写 `enabled = true` 或走本地 API 打开。
/// 与 Android 侧 PluginManager.DEFAULT_ENABLED_PLUGINS 保持一致。
pub const DEFAULT_ENABLED_PLUGINS: &[&str] = &["web-search", "travel-buddy"];

/// 单个插件的启用开关与键值设置；Lua 侧通过 host_setting 读取。
/// `enabled` 用 Option 区分没写开关与显式关闭：只写了 `[plugins.<id>.settings]`
/// 时不会误把默认白名单里的插件关掉。
#[derive(Debug, Clone, Deserialize, Default)]
pub struct PluginConfig {
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub settings: HashMap<String, String>,
}

impl PluginConfig {
    /// 该插件是否启用：显式开关优先，否则查默认白名单。
    pub fn is_enabled(&self, id: &str) -> bool {
        self.enabled
            .unwrap_or_else(|| DEFAULT_ENABLED_PLUGINS.contains(&id))
    }
}

// ---- 字段默认值函数（serde default） ----

/// 默认 API 端点。
fn default_base_url() -> String {
    "https://api.openai.com/v1".into()
}
/// 默认模型名。
fn default_model() -> String {
    "gpt-4o-mini".into()
}
/// 默认采样温度。
fn default_temperature() -> f32 {
    0.7
}
/// 默认开启流式输出。
fn default_stream() -> bool {
    true
}
/// 默认请求超时（秒）。
fn default_timeout() -> u64 {
    120
}
/// 默认系统提示词。
fn default_system_prompt() -> String {
    "你是一个简洁、友善的助手。".into()
}
/// 默认历史上限条数。
fn default_history_limit() -> usize {
    40
}
/// 默认会话目录。
fn default_sessions_dir() -> String {
    ".sessions".into()
}
/// 默认插件目录（项目根 plugins/）。
fn default_plugins_dir() -> String {
    "plugins".into()
}
/// 默认伴侣数据目录。
fn default_data_dir() -> String {
    ".data".into()
}
/// 同步服务默认监听地址。
fn default_sync_bind() -> String {
    "0.0.0.0".into()
}
/// 同步服务默认端口。
fn default_sync_port() -> u16 {
    28302
}
/// 同步默认备份目录。
fn default_sync_dir() -> String {
    "backups".into()
}
/// QQ API 默认基址。
fn default_qq_api_base() -> String {
    "https://api.sgroup.qq.com".into()
}
/// QQ token 端点默认基址。
fn default_qq_token_base() -> String {
    "https://bots.qq.com".into()
}
/// 私聊模板角色默认 id。
fn default_qq_bot_template() -> String {
    "qqBot".into()
}
/// 群聊模板角色默认 id。
fn default_qq_group_template() -> String {
    "qqGroup".into()
}
/// 私聊默认白名单且空名单拒绝所有（fail-closed）。
fn default_c2c_mode() -> String {
    "allowlist".into()
}
/// 群聊默认开放（靠 @bot 门控与进群门槛）。
fn default_group_mode() -> String {
    "open".into()
}
/// 通用布尔默认 true。
fn default_true() -> bool {
    true
}
/// 图片出站默认 1080p。
fn default_qq_image_resolution() -> String {
    "1080p".into()
}
/// 默认最多 4 条气泡（不超过同 msgId 被动回复 4 次上限）。
fn default_qq_max_bubbles() -> usize {
    4
}
/// 单条消息默认 4500 字。
fn default_qq_chunk_limit() -> usize {
    4500
}
/// 同 peer 合并队列最大长度。
fn default_qq_max_queue() -> usize {
    20
}
/// 实例闲置回收默认 30 分钟。
fn default_session_idle() -> u64 {
    1800
}
/// 单轮最多文件数。
fn default_qq_max_files() -> usize {
    5
}
/// 每位发送者每分钟消息上限。
fn default_qq_rate_sender() -> usize {
    30
}
/// 每个群 / 对端每分钟消息上限。
fn default_qq_rate_group() -> usize {
    60
}
/// 全机器人每分钟消息上限。
fn default_qq_rate_global() -> usize {
    200
}
/// 本地 API 默认绑定地址（仅本机）。
fn default_server_bind() -> String {
    "127.0.0.1".into()
}
/// 本地 API 默认端口。
fn default_server_port() -> u16 {
    8787
}
/// 微信 iLink 默认基址。
fn default_weixin_base_url() -> String {
    "https://ilinkai.weixin.qq.com".into()
}
/// 微信默认模板角色 id。
fn default_weixin_template() -> String {
    "wxBot".into()
}
/// 微信单条消息默认上限。
fn default_weixin_chunk() -> usize {
    1500
}
/// 微信两次发送最小间隔（毫秒）。
fn default_weixin_interval() -> u64 {
    2000
}
/// 微信长轮询超时（毫秒）。
fn default_weixin_poll_timeout() -> u64 {
    35_000
}
/// 本机推理运行时默认自动查找。
fn default_local_runtime() -> String {
    "auto".into()
}
/// 默认把全部层卸载到 GPU。
fn default_local_n_gpu_layers() -> i32 {
    -1
}
/// 本机默认上下文长度。
fn default_local_ctx_size() -> u32 {
    8192
}
/// 本机默认推理预算（防止小模型把 max_tokens 烧光在思考里）。
fn default_local_reasoning_budget() -> i64 {
    4096
}
/// llama-server 默认端口（显式传给 --port，不依赖二进制版本默认值）。
fn default_local_port() -> u16 {
    8080
}
/// 模型加载等待上限（秒）。
fn default_local_startup_timeout() -> u64 {
    180
}
/// 中转站默认监听地址（0.0.0.0，供手机局域网访问，受 Bearer token 保护）。
fn default_relay_bind() -> String {
    "0.0.0.0".into()
}
/// 中转站默认端口（与管理 API 8787、手机 OpenAI 8894、本机 llama-server 8080 互斥）。
fn default_relay_port() -> u16 {
    8895
}
/// 中转站默认请求体上限（32 MiB，主要给 ASR 音频上传留余量）。
fn default_relay_max_body() -> usize {
    32 * 1024 * 1024
}
/// 中转站大模型默认模式：跟随 [api]，它可能是在线服务，也可能是本机 llama-server。
fn default_relay_llm_mode() -> String {
    "online".into()
}
/// 中转站 ASR 默认协议：OpenAI 兼容 multipart 转写。
fn default_relay_asr_protocol() -> String {
    "openai_transcriptions".into()
}
/// 中转站 TTS 默认协议：OpenAI 兼容 audio/speech。
fn default_relay_tts_protocol() -> String {
    "openai_speech".into()
}
/// 中转站上游请求默认超时（秒）。
fn default_relay_timeout() -> u64 {
    120
}
/// 本机离线语音首次加载权重 + 推理的默认超时（秒）。
fn default_relay_local_speech_timeout() -> u64 {
    180
}
/// SenseVoice 默认语言：自动检测。
fn default_relay_asr_language() -> String {
    "auto".into()
}
/// 离线语音默认推理线程数。
fn default_relay_num_threads() -> usize {
    2
}
/// 本机 TTS 默认模型类型。
fn default_relay_tts_kind() -> String {
    "kokoro".into()
}
/// 本机 TTS 默认语速。
fn default_relay_tts_speed() -> f32 {
    1.0
}

// ---- Default 实现 ----

/// 根配置的默认值实现。
impl Default for Config {
    /// 用各子配置的默认值构造完整配置。
    fn default() -> Self {
        Self {
            api: ApiConfig {
                base_url: default_base_url(),
                api_key: String::new(),
                model: default_model(),
                temperature: default_temperature(),
                max_tokens: 0,
                stream: default_stream(),
                timeout_secs: default_timeout(),
                capabilities: ProviderCapabilitiesConfig::default(),
            },
            app: AppConfig::default(),
            host: HostConfig::default(),
            sync: SyncConfig::default(),
            qq: QqConfig::default(),
            server: ServerConfig::default(),
            weixin: WeixinConfig::default(),
            openai: OpenAiServerConfig::default(),
            outbox: crate::outbox::OutboxConfig::default(),
            local: LocalConfig::default(),
            relay: RelayConfig::default(),
            plugins: HashMap::new(),
        }
    }
}

/// 应用配置的默认值实现。
impl Default for AppConfig {
    /// 用默认提示词、目录等填充应用配置。
    fn default() -> Self {
        Self {
            system_prompt: default_system_prompt(),
            history_limit: default_history_limit(),
            sessions_dir: default_sessions_dir(),
            plugins_dir: default_plugins_dir(),
            plugin_paths: Vec::new(),
            all_plugins: false,
            data_dir: default_data_dir(),
        }
    }
}

/// API 配置的默认值实现。
impl Default for ApiConfig {
    /// 用默认端点、模型与采样参数填充 API 配置。
    fn default() -> Self {
        Self {
            base_url: default_base_url(),
            api_key: String::new(),
            model: default_model(),
            temperature: default_temperature(),
            max_tokens: 0,
            stream: default_stream(),
            timeout_secs: default_timeout(),
            capabilities: ProviderCapabilitiesConfig::default(),
        }
    }
}

// ---- 加载、环境变量覆盖与校验 ----

impl Config {
    /// 从路径加载；文件不存在时用全默认值（配合纯环境变量运行）。
    pub fn load(path: &Path) -> Result<Self> {
        let cfg = Self::parse(path)?;
        cfg.validate()?;
        Ok(cfg)
    }

    /// 只解析配置、不校验 API Key / 端点。`--sync` 模式不用 AI，避免被 Key 缺失拦住。
    pub fn parse(path: &Path) -> Result<Self> {
        let mut cfg = if path.exists() {
            let text = std::fs::read_to_string(path)
                .with_context(|| format!("读取配置失败：{}", path.display()))?;
            toml::from_str(&text).with_context(|| format!("解析配置失败：{}", path.display()))?
        } else {
            Config::default()
        };
        cfg.apply_env();
        Ok(cfg)
    }

    /// 环境变量优先级高于配置文件，只覆盖显式设置的项。
    fn apply_env(&mut self) {
        if let Ok(v) = std::env::var("AI_REPLY_API_KEY") {
            self.api.api_key = v;
        }
        if let Ok(v) = std::env::var("QQBOT_APP_ID") {
            self.qq.app_id = v.trim().to_string();
        }
        if let Ok(v) = std::env::var("QQBOT_APP_SECRET") {
            self.qq.app_secret = v.trim().to_string();
        }
        if let Ok(v) = std::env::var("QQBOT_API_BASE") {
            if !v.trim().is_empty() {
                self.qq.api_base = v.trim().to_string();
            }
        }
        if let Ok(v) = std::env::var("QQBOT_TOKEN_BASE_URL") {
            if !v.trim().is_empty() {
                self.qq.token_base_url = v.trim().to_string();
            }
        }
        if let Ok(v) = std::env::var("WEIXIN_BASE_URL") {
            if !v.trim().is_empty() {
                self.weixin.base_url = v.trim().to_string();
            }
        }
        if let Ok(v) = std::env::var("WEIXIN_DEFAULT_CHARACTER") {
            if !v.trim().is_empty() {
                self.weixin.default_character = v.trim().to_string();
            }
        }
        if let Ok(v) = std::env::var("AI_REPLY_LLAMA_SERVER") {
            if !v.trim().is_empty() {
                self.local.runtime = v.trim().to_string();
            }
        }
        if let Ok(v) = std::env::var("AI_REPLY_LOCAL_MODEL") {
            if !v.trim().is_empty() {
                self.local.model_path = v.trim().to_string();
                self.local.enabled = true;
            }
        }
        // 中转站：开关、端口与三路上游密钥可用环境变量覆盖，密钥不进被跟踪的配置文件。
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_ENABLED") {
            self.relay.enabled = matches!(v.to_lowercase().as_str(), "1" | "true" | "yes");
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_PORT") {
            if let Ok(p) = v.trim().parse() {
                self.relay.port = p;
            }
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_LLM_MODE") {
            if !v.trim().is_empty() {
                self.relay.llm.mode = v.trim().to_lowercase();
            }
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_LLM_API_KEY") {
            self.relay.llm.api_key = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_ASR_API_KEY") {
            self.relay.asr.api_key = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_TTS_API_KEY") {
            self.relay.tts.api_key = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_TTS_VOICES") {
            self.relay.tts.voices = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_BALANCE_API_KEY") {
            self.relay.balance.api_key = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_RELAY_SHERPA_LIB_DIR") {
            self.relay.sherpa_lib_dir = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_BASE_URL") {
            self.api.base_url = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_MODEL") {
            self.api.model = v;
        }
        if let Ok(v) = std::env::var("AI_REPLY_TEMPERATURE") {
            if let Ok(n) = v.parse() {
                self.api.temperature = n;
            }
        }
        if let Ok(v) = std::env::var("AI_REPLY_STREAM") {
            self.api.stream = matches!(v.to_lowercase().as_str(), "1" | "true" | "yes");
        }
        if let Ok(v) = std::env::var("AI_REPLY_NO_STREAM") {
            if matches!(v.to_lowercase().as_str(), "1" | "true" | "yes") {
                self.api.stream = false;
            }
        }
        // 插件路径可用环境变量整体覆盖（逗号分隔），方便从任意目录启动 CLI 复刻。
        if let Ok(v) = std::env::var("AI_REPLY_PLUGIN_PATHS") {
            let paths: Vec<String> = v
                .split(',')
                .map(|p| p.trim().to_string())
                .filter(|p| !p.is_empty())
                .collect();
            if !paths.is_empty() {
                self.app.plugin_paths = paths;
            }
        }
        // 通用前缀覆盖任意插件设置：AI_REPLY_PLUGIN_<ID>_<KEY>。
        const PREFIX: &str = "AI_REPLY_PLUGIN_";
        for (key, val) in std::env::vars() {
            if let Some(rest) = key.strip_prefix(PREFIX) {
                let mut parts = rest.splitn(2, '_');
                if let (Some(id), Some(setting)) = (parts.next(), parts.next()) {
                    self.plugins
                        .entry(id.to_lowercase())
                        .or_default()
                        .settings
                        .insert(setting.to_lowercase(), val);
                }
            }
        }
    }

    /// 上游地址安全校验：只允许 https，或指向本机回环的 http（本机 llama-server）。
    /// 拒绝带用户名密码的地址与占位符，防止把中转站变成 SSRF 跳板。
    pub fn is_safe_upstream_url(url: &str) -> bool {
        let t = url.trim();
        if t.is_empty() || t.contains('@') || t.contains('{') || t.contains('}') {
            return false;
        }
        if t.starts_with("https://") {
            return true;
        }
        if let Some(rest) = t.strip_prefix("http://") {
            let host = rest
                .split('/')
                .next()
                .unwrap_or("")
                .rsplit_once(':')
                .map(|(h, _)| h.trim_matches('[').trim_matches(']'))
                .unwrap_or(rest.split('/').next().unwrap_or(""));
            return matches!(host, "127.0.0.1" | "localhost" | "::1");
        }
        false
    }

    /// 中转站端口与上游地址校验；`--serve` 无头模式也会调用，避免端口冲突静默失败。
    pub fn validate_relay(&self) -> Result<()> {
        if !self.relay.enabled {
            return Ok(());
        }
        if self.relay.port == self.server.port {
            anyhow::bail!("[relay].port {} 与管理 API 端口相同", self.relay.port);
        }
        if self.openai.enabled && self.relay.port == self.openai.port {
            anyhow::bail!("[relay].port {} 与 OpenAI 端点端口相同", self.relay.port);
        }
        if self.local.enabled && self.relay.port == self.local.port {
            anyhow::bail!("[relay].port {} 与本机模型端口相同", self.relay.port);
        }
        let mode = self.relay.llm.mode.trim().to_lowercase();
        if !matches!(mode.as_str(), "online" | "local" | "off") {
            anyhow::bail!("[relay.llm].mode 只能是 online / local / off");
        }
        for (label, url) in [
            ("relay.llm.base_url", &self.relay.llm.base_url),
            ("relay.asr.base_url", &self.relay.asr.base_url),
            ("relay.tts.base_url", &self.relay.tts.base_url),
            ("relay.balance.base_url", &self.relay.balance.base_url),
        ] {
            if !url.trim().is_empty() && !Self::is_safe_upstream_url(url) {
                anyhow::bail!("{label} 必须是无凭证的 https 地址或本机回环 http 地址");
            }
        }
        if self.relay.local_asr.enabled {
            for (label, path) in [
                ("relay.local_asr.model", &self.relay.local_asr.model),
                ("relay.local_asr.tokens", &self.relay.local_asr.tokens),
            ] {
                if path.trim().is_empty() || !Path::new(path.trim()).is_file() {
                    anyhow::bail!("{label} 必须指向存在的模型文件");
                }
            }
        }
        if self.relay.local_tts.enabled {
            for (label, path) in [
                ("relay.local_tts.model", &self.relay.local_tts.model),
                ("relay.local_tts.tokens", &self.relay.local_tts.tokens),
            ] {
                if path.trim().is_empty() || !Path::new(path.trim()).is_file() {
                    anyhow::bail!("{label} 必须指向存在的模型文件");
                }
            }
        }
        Ok(())
    }

    /// 判断 API 端点是否指向本机回环地址（本机模型无需真实 API Key）。
    pub fn is_local_endpoint(&self) -> bool {
        let base = self.api.base_url.trim().to_lowercase();
        (base.starts_with("http://127.0.0.1")
            || base.starts_with("http://localhost")
            || base.starts_with("http://[::1]"))
            && (self.local.enabled || self.local.model_path.trim().len() > 0)
    }

    /// 缺 Key / 端点非法时给出可操作报错，而不是等到第一次请求才失败。
    pub fn validate(&self) -> Result<()> {
        if self.api.api_key.trim().is_empty() && !self.is_local_endpoint() {
            anyhow::bail!("缺少 API Key：在 config.toml 的 [api].api_key 填写，或设置环境变量 AI_REPLY_API_KEY");
        }
        if !(self.api.base_url.starts_with("https://") || self.api.base_url.starts_with("http://"))
        {
            anyhow::bail!("api.base_url 必须以 http:// 或 https:// 开头");
        }
        if !(0.0..=2.0).contains(&self.api.temperature) {
            anyhow::bail!("api.temperature 必须在 0.0..=2.0 之间");
        }
        let caps = &self.api.capabilities;
        for (label, url) in [
            ("files_api", &caps.files_api),
            ("web_search_api", &caps.web_search_api),
        ] {
            if !url.trim().is_empty() && (!url.starts_with("https://") || url.contains('@')) {
                anyhow::bail!("api.capabilities.{label} 必须是无凭证的 https 地址");
            }
        }
        if caps.supports_file_parsing && caps.files_api.trim().is_empty() {
            anyhow::bail!("开启 api.capabilities.supports_file_parsing 时必须填写 https files_api");
        }
        self.validate_relay()?;
        Ok(())
    }

    /// 把相对路径解析到项目根（可执行文件所在目录的上一级 target 目录上一级）。
    pub fn resolve_path(&self, rel: &str) -> PathBuf {
        let p = Path::new(rel);
        if p.is_absolute() {
            return p.to_path_buf();
        }
        std::env::current_dir()
            .unwrap_or_else(|_| PathBuf::from("."))
            .join(p)
    }

    /// 实际要扫描的插件根目录。配置里写了 plugin_paths 就以它为准，
    /// 否则退回旧的单目录 plugins_dir，保证老 config.toml 不用改也能跑。
    pub fn plugin_roots(&self) -> Vec<PathBuf> {
        let rels = if self.app.plugin_paths.is_empty() {
            vec![self.app.plugins_dir.clone()]
        } else {
            self.app.plugin_paths.clone()
        };
        rels.iter().map(|r| self.resolve_path(r)).collect()
    }

    /// 取指定插件的配置，未配置时返回默认（无自定义设置）。
    pub fn plugin_config(&self, id: &str) -> PluginConfig {
        self.plugins.get(id).cloned().unwrap_or_default()
    }

    /// 指定插件是否启用：显式开关优先，否则按默认白名单。
    pub fn plugin_enabled(&self, id: &str) -> bool {
        self.plugins
            .get(id)
            .map(|pc| pc.is_enabled(id))
            .unwrap_or_else(|| DEFAULT_ENABLED_PLUGINS.contains(&id))
    }
}

// ---- 单测 ----

#[cfg(test)]
mod tests {
    use super::*;

    /// 验证默认配置各字段齐全且合理。
    #[test]
    fn default_config_is_complete() {
        let c = Config::default();
        assert_eq!(c.api.base_url, "https://api.openai.com/v1");
        assert!(c.api.stream);
        assert_eq!(c.app.history_limit, 40);
    }

    /// 验证最小 TOML 能解析且缺省字段走默认值。
    #[test]
    fn parse_minimal_toml() {
        let c: Config = toml::from_str(
            r#"
            [api]
            api_key = "sk-test"
            model = "deepseek-chat"

            [app]
            history_limit = 10
        "#,
        )
        .unwrap();
        assert_eq!(c.api.api_key, "sk-test");
        assert_eq!(c.api.model, "deepseek-chat");
        assert_eq!(c.app.history_limit, 10);
        // 未写的字段走默认值，不能是 0 / 空。
        assert!(c.api.stream);
        assert!(!c.app.plugins_dir.is_empty());
    }

    /// 验证缺少 API Key 时校验失败。
    #[test]
    fn validate_requires_key() {
        let c = Config::default();
        assert!(c.validate().is_err());
    }

    /// 验证服务商能力声明：fail-closed、必须 https、快照不含端点与密钥。
    #[test]
    fn provider_capabilities_validate_and_snapshot() {
        let mut c: Config = toml::from_str(
            r#"
            [api]
            api_key = "sk-test"
            [api.capabilities]
            supports_file_parsing = true
            files_api = "https://api.deepseek.com/files"
        "#,
        )
        .unwrap();
        c.validate().unwrap();
        let snap = c.api.capabilities.snapshot();
        assert_eq!(snap["capabilities"]["file_parsing"], true);
        let text = snap.to_string();
        assert!(!text.contains("sk-test"));
        assert!(!text.contains("api.deepseek.com"));

        // 开了开关但没给 files_api：校验失败，绝不放行。
        c.api.capabilities.files_api.clear();
        assert!(c.validate().is_err());
        // 非 https 地址拒绝。
        c.api.capabilities.files_api = "http://api.example.com/files".into();
        assert!(c.validate().is_err());
    }

    /// 验证 plugin_paths 会覆盖旧的 plugins_dir 单目录配置。
    #[test]
    fn plugin_paths_override_legacy_dir() {
        let c: Config = toml::from_str(
            r#"
            [api]
            api_key = "sk-test"
            [app]
            plugins_dir = "plugins"
            plugin_paths = ["plugins", "my-custom-plugins"]
        "#,
        )
        .unwrap();
        assert_eq!(c.app.plugin_paths.len(), 2);
        let roots = c.plugin_roots();
        assert_eq!(roots.len(), 2);
        assert!(roots[0].ends_with("plugins"));
        assert!(roots[1].ends_with("my-custom-plugins"));
    }

    /// 验证插件的启用开关与自定义设置能被解析。
    #[test]
    fn plugin_settings_parse() {
        let c: Config = toml::from_str(
            r#"
            [plugins.hello]
            enabled = true
            [plugins.hello.settings]
            style = "自然"
        "#,
        )
        .unwrap();
        assert_eq!(
            c.plugin_config("hello").settings.get("style").unwrap(),
            "自然"
        );
    }

    /// 默认只有联网搜索与出行服务启用，其余插件默认关闭；显式开关能覆盖默认。
    #[test]
    fn default_enabled_plugins_are_whitelisted() {
        let c: Config = toml::from_str(
            r#"
            [api]
            api_key = "sk-test"
            [plugins.hello]
            enabled = true
            [plugins.anniversary.settings]
            foo = "bar"
            [plugins.web-search]
            enabled = false
        "#,
        )
        .unwrap();
        assert!(!c.plugin_enabled("web-search"));
        assert!(c.plugin_enabled("travel-buddy"));
        assert!(c.plugin_enabled("hello"));
        assert!(!c.plugin_enabled("calculator"));
        assert!(!c.plugin_enabled("anniversary"));
        assert!(!c.plugin_enabled("gomoku"));
        assert_eq!(
            c.plugin_config("anniversary").settings.get("foo").unwrap(),
            "bar"
        );
    }
}
