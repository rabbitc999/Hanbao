//! 服务商能力桥接（CLI 侧）。
//!
//! 与手机端 `ProviderCapabilityBridge` 对齐：把当前 AI 端点声明的视觉 / 联网 / 文件解析能力
//! 收敛成一份只读、脱敏的快照，供本地 API 与插件 `host_provider_capabilities()` 查询。
//!
//! 硬规则：
//! - 文件识别只走服务商 `file_id`，CLI 内部不做文件文字抽取或本地 OCR；
//! - 快照绝不携带 `api_key` / `base_url` / Files API 完整地址；
//! - 声明了 `supports_file_parsing` 但未配置 https `files_api` 时视为未启用（fail-closed）。

use serde_json::{json, Value};

// ---- 能力常量与脱敏快照构造 ----
/// 允许交给服务商解析的后缀（与手机端对齐）。
pub const FILE_EXTENSIONS: &[&str] = &["pdf", "docx", "xlsx", "txt", "md", "csv"];

/// 插件可见能力快照的最大字符数。
pub const MAX_SNAPSHOT_CHARS: usize = 1200;

/// 构造脱敏能力快照：只给布尔开关、文件后缀与用途说明。
///
/// `files_api` 存在且以 https 开头时才认为文件解析可用，
/// 避免用户开了开关却没配地址，插件误以为能解析文件。
pub fn snapshot(
    supports_vision: bool,
    supports_web_search: bool,
    supports_file_parsing: bool,
    files_api: &str,
    web_search_api: &str,
) -> Value {
    let files_ready = files_api.starts_with("https://") && !files_api.contains('@');
    let web_search_ready = supports_web_search
        && (web_search_api.is_empty() || web_search_api.starts_with("https://"));
    let file_parsing = supports_file_parsing && files_ready;
    json!({
        "ok": true,
        "capabilities": {
            "vision": supports_vision,
            "web_search": web_search_ready,
            "file_parsing": file_parsing,
            "files_api": files_ready,
        },
        "file_extensions": if file_parsing { FILE_EXTENSIONS.join(",") } else { String::new() },
        "note": if file_parsing {
            "文件识别仅走服务商 Files API（file_id），CLI 内部不做文字抽取"
        } else {
            "未开启服务商文件解析；CLI 内部不做文字抽取或图片识别"
        },
    })
}

// ---- 快照二次脱敏 ----
/// 能力快照二次脱敏：即使调用方误拼进密钥或地址，也不让它们流出到插件。
pub fn sanitize(raw: &str) -> String {
    let secret = regex_like_redact(raw);
    let no_url = strip_urls(&secret);
    if no_url.len() > MAX_SNAPSHOT_CHARS {
        no_url[..MAX_SNAPSHOT_CHARS].to_string()
    } else {
        no_url
    }
}

/// 打码常见密钥形态，不引入正则依赖。
fn regex_like_redact(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let bytes = raw.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let lower = raw[i..].to_ascii_lowercase();
        let token = if lower.starts_with("sk-") {
            Some("sk-")
        } else if lower.starts_with("ks:") {
            Some("ks:")
        } else if lower.starts_with("bearer ") {
            Some("bearer ")
        } else {
            None
        };
        if let Some(prefix) = token {
            out.push_str("***");
            i += prefix.len();
            // 只吃掉连续的凭证字符，保留 JSON 分隔符（引号 / 逗号 / 空白）
            while i < bytes.len()
                && (bytes[i].is_ascii_alphanumeric() || matches!(bytes[i], b'_' | b'-' | b'.'))
            {
                i += 1;
            }
        } else {
            let ch = raw[i..].chars().next().unwrap_or(' ');
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

/// 剥掉 http(s) 地址，避免任何端点信息进入插件可见快照。
fn strip_urls(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let bytes = raw.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let rest = &raw[i..];
        if rest.starts_with("https://") || rest.starts_with("http://") {
            out.push_str("***");
            i += if rest.starts_with("https://") { 8 } else { 7 };
            while i < bytes.len() && !matches!(bytes[i], b' ' | b'"' | b'\\' | b',' | b'}' | b']') {
                i += 1;
            }
        } else {
            let ch = rest.chars().next().unwrap_or(' ');
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

// ---- 单元测试 ----
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_is_fail_closed_without_files_api() {
        let v = snapshot(true, true, true, "", "");
        assert_eq!(v["capabilities"]["vision"], true);
        assert_eq!(v["capabilities"]["file_parsing"], false);
        assert_eq!(v["file_extensions"], "");
    }

    #[test]
    fn snapshot_exposes_capabilities_without_urls_or_keys() {
        let v = snapshot(false, false, true, "https://api.deepseek.com/files", "");
        assert_eq!(v["capabilities"]["file_parsing"], true);
        assert_eq!(v["file_extensions"], "pdf,docx,xlsx,txt,md,csv");
        let text = v.to_string();
        assert!(!text.contains("api.deepseek.com"));
        assert!(!text.contains("api_key"));
    }

    #[test]
    fn sanitize_redacts_secrets_and_urls() {
        let raw =
            r#"{"ok":true,"note":"sk-abcdefghij https://api.example.com/v1/files ks:secret123"}"#;
        let safe = sanitize(raw);
        assert!(!safe.contains("sk-abcdefghij"));
        assert!(!safe.contains("ks:secret123"));
        assert!(!safe.contains("api.example.com"));
        assert!(safe.contains("\"ok\":true"));
    }
}
