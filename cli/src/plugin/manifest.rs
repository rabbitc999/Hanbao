//! 插件清单（manifest.toml / manifest.json）解析与权限判定。纯逻辑，可单测。

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::Path;

// ---- 清单数据结构与声明子结构 ----
/// 插件清单。宽松解析：作者多写字段不该让插件加载失败。
/// 字段口径对齐 ai-companion 的 PluginManifest，同一份 manifest 两边都能读。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Manifest {
    pub id: String,
    pub name: String,
    pub author: String,
    #[serde(rename = "authorId")]
    pub author_id: String,
    pub version: String,
    /// 许可证名或 SPDX 标识（如 MIT、Apache-2.0）；空串表示未声明。
    #[serde(default)]
    pub license: String,
    /// 许可证全文或说明链接，可选。
    #[serde(rename = "licenseUrl", default)]
    pub license_url: String,
    #[serde(rename = "apiVersion")]
    pub api_version: u32,
    /// 可选插件：默认不随标准发行版加载，配置 `all_plugins = true` 或启动加 `--all-plugin` 才纳入。
    /// 与 Android 侧 `PluginManifest.optional` 及 `tools/build_plugins.py` 的打包口径一致。
    #[serde(default)]
    pub optional: bool,
    /// 仅 CLI 默认不加载：Android 标准包默认携带（五子棋），但 CLI 默认只加载两个核心插件，
    /// 配置 `all_plugins = true` 或启动加 `--all-plugin` 才纳入；Android 侧忽略该字段。
    #[serde(rename = "cliOptional", default)]
    pub cli_optional: bool,
    /// 宿主 API 兼容区间；缺省 0 表示不限（对齐 Kotlin 侧 PluginManifest）。
    #[serde(rename = "apiVersionMin", default)]
    pub api_version_min: u32,
    #[serde(rename = "apiVersionMax", default)]
    pub api_version_max: u32,
    /// 依赖的插件（id + 最低版本）。
    #[serde(rename = "dependsOn", default)]
    pub depends_on: Vec<Dependency>,
    /// "prompt" = 只注入上下文；"tool" = 注册函数调用；可同时具备。
    #[serde(rename = "kind")]
    pub kinds: Vec<String>,
    /// 实现的 hook：on_prompt / on_outbound / on_message / on_load / on_settings_changed。
    pub hooks: Vec<String>,
    /// 工具名列表；main.lua 里要有同名全局函数，或用 spec()/handle() 单工具协议。
    pub tools: Vec<String>,
    /// 权限声明：storage / network:<host> / secret / system:web_search / location / open_url / open_uri:<scheme>。
    pub permissions: Vec<String>,
    /// 入口脚本，默认 main.lua。
    pub entry: String,
    /// 技能文档组（Markdown 文件列表）：SKILL.md 为共享说明，由 on_prompt 的 inject_skill 注入；
    /// SKILL.<工具名>.md 为工具专属说明，按需由对应工具加载。兼容老版单个字符串写法。
    #[serde(default, deserialize_with = "de_skill_files")]
    pub skill: Vec<String>,
    /// 插件介绍页文件名。
    pub readme: String,
    /// 声明式提示词片段：无需写 on_prompt 也能注入的静态文本。
    #[serde(rename = "promptText")]
    pub prompt_text: String,
    /// 插件自定义设置项，支持 section/items 嵌套（对齐原项目）。
    pub settings: Vec<SettingDef>,
    /// 声明可 require 的跨插件共享模块，如 other-plugin 的 modules/geo.lua。
    #[serde(rename = "moduleDependencies", default)]
    pub module_dependencies: Vec<ModuleDependency>,
    /// 主动触发条件（keyword / daily / idle），对齐移动端 PluginTrigger。
    #[serde(default)]
    pub triggers: Vec<Trigger>,
    /// HTML 画布入口（替代旧 SVG 画布协议），对齐移动端 `[webview]`。
    #[serde(rename = "webview", default)]
    pub webview: Option<WebViewSpec>,
}

/// HTML 画布入口声明：单文件内联 HTML，必须配 `ui:webview` 权限。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct WebViewSpec {
    pub entry: String,
}

impl WebViewSpec {
    /// 入口合法性：相对路径、无反斜杠 / `..`、以 `.html` 结尾、长度受控。
    pub fn is_valid(&self) -> bool {
        !self.entry.is_empty()
            && !self.entry.starts_with('/')
            && !self.entry.contains('\\')
            && !self.entry.split('/').any(|p| p == "..")
            && self.entry.to_ascii_lowercase().ends_with(".html")
            && self.entry.len() <= 120
    }
}

/// 主动触发条件声明；CLI 只解析与校验，主动调度由移动端宿主执行。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Trigger {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub value: String,
    #[serde(rename = "cooldownMinutes", default = "default_cooldown_minutes")]
    pub cooldown_minutes: u32,
}

/// 触发器默认冷却分钟数。
fn default_cooldown_minutes() -> u32 {
    30
}

impl Trigger {
    /// 声明是否合法：与移动端口径一致，非法声明拒绝加载。
    pub fn is_valid(&self) -> bool {
        if self.id.is_empty()
            || self.id.len() > 48
            || !self
                .id
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
            || !(1..=1440).contains(&self.cooldown_minutes)
        {
            return false;
        }
        match self.kind.as_str() {
            "keyword" => {
                let v = self.value.trim();
                !v.is_empty() && v.chars().count() <= 40
            }
            "daily" => {
                let parts: Vec<&str> = self.value.split(':').collect();
                if parts.len() != 2 {
                    return false;
                }
                match (parts[0].parse::<u32>(), parts[1].parse::<u32>()) {
                    (Ok(h), Ok(m)) => h <= 23 && m <= 59,
                    _ => false,
                }
            }
            "idle" => self.value.parse::<u32>().map(|v| v >= 15).unwrap_or(false),
            _ => false,
        }
    }
}

/// 跨插件模块依赖：允许本插件 require `<plugin>:<module>`。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct ModuleDependency {
    pub plugin: String,
    pub modules: Vec<String>,
}

/// 插件依赖声明：按 id 依赖另一插件，min_version 为空表示不限版本。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Dependency {
    pub id: String,
    #[serde(rename = "minVersion", default)]
    pub min_version: String,
}

// ---- API 版本与语义化版本比较 ----
/// 当前 CLI 宿主实现的插件 API 版本。
pub const HOST_API_VERSION: u32 = 2;

/// 语义化版本比较：只比数字段，忽略 v 前缀与预发布后缀。无法解析返回 false（保守）。
/// `actual` 为实际版本，`required` 为最低要求；返回实际版本是否 ≥ 要求。
pub fn version_at_least(actual: &str, required: &str) -> bool {
    if required.trim().is_empty() {
        return true;
    }
    /// 解析版本号为数字段数组，去 v 前缀与 -/+ 后缀，任一段非数字返回 None。
    fn parse(v: &str) -> Option<Vec<u64>> {
        let core = v.trim().to_ascii_lowercase();
        let core = core.trim_start_matches('v');
        let core = core.split(['-', '+']).next().unwrap_or("");
        if core.is_empty() {
            return None;
        }
        core.split('.').map(|p| p.parse::<u64>().ok()).collect()
    }
    let (a, b) = match (parse(actual), parse(required)) {
        (Some(a), Some(b)) => (a, b),
        _ => return false,
    };
    for i in 0..a.len().max(b.len()) {
        let ai = *a.get(i).unwrap_or(&0);
        let bi = *b.get(i).unwrap_or(&0);
        if ai > bi {
            return true;
        }
        if ai < bi {
            return false;
        }
    }
    true
}

impl Manifest {
    /// API 兼容区间是否覆盖当前宿主版本；0 表示该侧不限。
    pub fn api_compatible(&self) -> bool {
        (self.api_version_min == 0 || HOST_API_VERSION >= self.api_version_min)
            && (self.api_version_max == 0 || HOST_API_VERSION <= self.api_version_max)
    }
}

/// 清单的默认值实现：作者、版本、入口等采用通用缺省。
impl Default for Manifest {
    /// 用默认作者/版本 1.0.0/入口 main.lua 等填充清单。
    fn default() -> Self {
        Self {
            id: String::new(),
            name: String::new(),
            author: "小兔糖糖_OvO".into(),
            author_id: "rabbitc".into(),
            version: "1.0.0".into(),
            api_version: 1,
            license: String::new(),
            license_url: String::new(),
            optional: false,
            cli_optional: false,
            api_version_min: 0,
            api_version_max: 0,
            depends_on: Vec::new(),
            kinds: vec!["tool".into()],
            hooks: Vec::new(),
            tools: Vec::new(),
            permissions: Vec::new(),
            entry: "main.lua".into(),
            skill: Vec::new(),
            readme: "README.md".into(),
            prompt_text: String::new(),
            settings: Vec::new(),
            module_dependencies: Vec::new(),
            triggers: Vec::new(),
            webview: None,
        }
    }
}

// ---- 设置项定义 ----
/// 设置项定义。section/group 是标题节点（key 为空、items 非空），
/// 扁平项用 key + default；CLI 把 default 注入 host_setting，config.toml 的值覆盖。
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct SettingDef {
    #[serde(default)]
    pub key: String,
    #[serde(rename = "type", default = "default_setting_type")]
    pub kind: String,
    #[serde(default)]
    pub default: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub section: String,
    #[serde(default)]
    pub group: String,
    #[serde(default)]
    pub items: Vec<SettingDef>,
    #[serde(default)]
    pub options: Vec<String>,
    #[serde(default)]
    pub multiple: bool,
}
/// serde 默认值：设置项类型缺省为 string。
fn default_setting_type() -> String {
    "string".into()
}

// ---- 清单加载、校验与查询 ----
/// 清单的加载与校验相关方法。
impl Manifest {
    /// 从插件目录读取并解析 manifest.toml（优先）或 manifest.json，随后校验字段合法性。
    /// 两种格式字段口径一致，manifest.toml 用 camelCase 键对应 serde 字段名。
    pub fn load(dir: &Path) -> Result<Self> {
        let toml_path = dir.join("manifest.toml");
        let json_path = dir.join("manifest.json");
        let (path, is_toml) = if toml_path.is_file() {
            (toml_path, true)
        } else {
            (json_path, false)
        };
        let text = std::fs::read_to_string(&path)
            .with_context(|| format!("读取插件清单失败：{}", path.display()))?;
        let m: Manifest = if is_toml {
            toml::from_str(&text).map_err(|e| anyhow::anyhow!("{}", e))
        } else {
            serde_json::from_str(&text).map_err(|e| anyhow::anyhow!("{}", e))
        }
        .map_err(|e| anyhow::anyhow!("解析插件清单失败：{}：{e}", path.display()))?;
        m.validate()?;
        Ok(m)
    }

    /// 校验 id 合法（字母数字/-/_）、entry 为包内单文件名、API 版本兼容。
    pub fn validate(&self) -> Result<()> {
        if self.id.trim().is_empty() {
            anyhow::bail!("插件 id 不能为空");
        }
        if !self
            .id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            anyhow::bail!("插件 id 只能含字母数字、-、_：{}", self.id);
        }
        if self.entry.trim().is_empty() {
            anyhow::bail!("插件 {} 的 entry 不能为空", self.id);
        }
        let path = Path::new(&self.entry);
        if path.is_absolute() || path.components().count() != 1 {
            anyhow::bail!(
                "插件 {} 的 entry 必须是包内相对单文件名：{}",
                self.id,
                self.entry
            );
        }
        if !self.api_compatible() {
            anyhow::bail!(
                "插件 {} 要求宿主 API 版本在 [{},{}]，当前为 {}",
                self.id,
                self.api_version_min,
                self.api_version_max,
                HOST_API_VERSION,
            );
        }
        if let Some(bad) = self.triggers.iter().find(|t| !t.is_valid()) {
            anyhow::bail!(
                "插件 {} 的主动触发声明非法：{}:{}",
                self.id,
                bad.kind,
                bad.value
            );
        }
        if let Some(ref spec) = self.webview {
            if !spec.is_valid() {
                anyhow::bail!("插件 {} 的 webview 入口非法：{}", self.id, spec.entry);
            }
            if !self.has_permission("ui:webview") {
                anyhow::bail!("插件 {} 声明 webview 画布但缺少 ui:webview 权限", self.id);
            }
        }
        Ok(())
    }

    /// 是否实现了指定 hook。
    pub fn has_hook(&self, name: &str) -> bool {
        self.hooks.iter().any(|h| h == name)
    }
    /// 是否为工具型插件（注册函数调用）。
    pub fn is_tool(&self) -> bool {
        self.kinds.iter().any(|k| k == "tool")
    }
    /// 是否为提示词型插件（只注入上下文）。
    pub fn is_prompt(&self) -> bool {
        self.kinds.iter().any(|k| k == "prompt")
    }
    /// 是否声明了指定权限。
    pub fn has_permission(&self, p: &str) -> bool {
        self.permissions.iter().any(|x| x == p)
    }

    /// 把嵌套 settings（section/items）扁平化成 key → default，供 host_setting 读取。
    /// 与 ai-companion 的扁平设置视图一致：标题节点没有 key，只有 items 里的叶子才是设置。
    pub fn setting_defaults(&self) -> HashMap<String, String> {
        /// 递归遍历设置树，把每个有 key 的叶子默认值写入 out（标题节点无 key 自动跳过）。
        fn walk(defs: &[SettingDef], out: &mut HashMap<String, String>) {
            for d in defs {
                if !d.key.is_empty() {
                    out.entry(d.key.clone())
                        .or_insert_with(|| d.default.clone());
                }
                walk(&d.items, out);
            }
        }
        let mut out = HashMap::new();
        walk(&self.settings, &mut out);
        out
    }

    /// 是否有以 prefix 开头的权限（如 network:example.com）。
    pub fn has_permission_prefix(&self, prefix: &str) -> bool {
        self.permissions.iter().any(|x| x.starts_with(prefix))
    }
}

// ---- 技能文档组 ----
/// 反序列化 skill 字段：数组或单个字符串都接受，统一归一成文件列表。
/// 老插件写 `skill = "SKILL.md"` 仍能读取，空串按未声明处理。
fn de_skill_files<'de, D>(deserializer: D) -> Result<Vec<String>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum SkillField {
        One(String),
        Many(Vec<String>),
    }
    Ok(match Option::<SkillField>::deserialize(deserializer)? {
        None => Vec::new(),
        Some(SkillField::One(s)) if s.trim().is_empty() => Vec::new(),
        Some(SkillField::One(s)) => vec![s],
        Some(SkillField::Many(list)) => list,
    })
}

/// 从 SKILL.<工具名>.md 解析工具名；SKILL.md 或其它命名返回 None。
/// 工具名只允许字母数字、下划线与连字符，与 Android 端 PluginSkills.toolOf 同口径。
pub fn skill_tool_of(file_name: &str) -> Option<&str> {
    let name = file_name.trim();
    let lower = name.to_ascii_lowercase();
    let rest = lower.strip_prefix("skill.")?.strip_suffix(".md")?;
    if rest.is_empty()
        || !rest
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
    {
        return None;
    }
    Some(&name[6..name.len() - 3])
}

/// 读一份包内技能文档并去首尾空白；读不到或正文为空返回 None。
fn read_trimmed(dir: &Path, name: &str) -> Option<String> {
    std::fs::read_to_string(dir.join(name))
        .ok()
        .map(|text| text.trim().to_string())
        .filter(|text| !text.is_empty())
}

/// 选出 on_prompt 的 inject_skill 要注入的共享文档正文。
///
/// 只挑非工具专属条目（通常是 SKILL.md），整组都是工具专属文件时退回整组；
/// 未声明时按老口径读默认的 SKILL.md。读不到或正文为空的条目不参与拼接。
pub fn shared_skill_text(dir: &Path, skill_files: &[String]) -> Vec<String> {
    let declared: Vec<String> = if skill_files.is_empty() {
        vec!["SKILL.md".to_string()]
    } else {
        skill_files.to_vec()
    };
    let generic: Vec<&String> = declared
        .iter()
        .filter(|name| skill_tool_of(name).is_none())
        .collect();
    let picked: Vec<&String> = if generic.is_empty() {
        declared.iter().collect()
    } else {
        generic
    };
    picked
        .into_iter()
        .filter_map(|name| read_trimmed(dir, name))
        .collect()
}

/// 取某个工具要注入的完整说明：共享文档在前，该工具专属的 SKILL.<工具名>.md 在后。
/// 与 Android 端 PluginSkills.forTool 同口径，工具没有专属文档时只返回共享文档。
pub fn tool_skill_text(dir: &Path, skill_files: &[String], tool_name: &str) -> String {
    let declared: Vec<String> = if skill_files.is_empty() {
        vec!["SKILL.md".to_string()]
    } else {
        skill_files.to_vec()
    };
    let mut parts: Vec<String> = declared
        .iter()
        .filter(|name| skill_tool_of(name).is_none())
        .filter_map(|name| read_trimmed(dir, name))
        .collect();
    if let Some(text) = declared
        .iter()
        .find(|name| skill_tool_of(name) == Some(tool_name))
        .and_then(|name| read_trimmed(dir, name))
    {
        parts.push(text);
    }
    parts.join("\n\n")
}

// ---- 权限白名单解析 ----
/// 从权限串里取 network 允许的域名；`network:*` 表示全放行（不推荐）。
pub fn network_hosts(permissions: &[String]) -> Vec<String> {
    permissions
        .iter()
        .filter_map(|p| p.strip_prefix("network:"))
        .map(|h| h.trim().to_ascii_lowercase())
        .collect()
}

/// 从权限串里取 HTML 画布允许的域名；与 Android `CanvasProtocol.allowedDomains` 同源。
pub fn webview_hosts(permissions: &[String]) -> Vec<String> {
    permissions
        .iter()
        .filter_map(|p| p.strip_prefix("webview:"))
        .map(|h| h.trim().to_ascii_lowercase())
        .filter(|h| !h.is_empty())
        .collect()
}

/// 域名白名单判定：精确匹配或 `*.example.com` 后缀匹配。
pub fn host_allowed(patterns: &[String], host: &str) -> bool {
    let lower = host.to_ascii_lowercase();
    patterns.iter().any(|p| {
        let p = p.as_str();
        if p == "*" {
            return true;
        }
        if p == lower {
            return true;
        }
        if let Some(suffix) = p.strip_prefix("*.") {
            // 只匹配一级子域：sub.example.com 可以，a.b.example.com 不行。
            if lower == suffix {
                return true;
            }
            let dotted = format!(".{suffix}");
            if let Some(head) = lower.strip_suffix(&dotted) {
                return !head.is_empty() && !head.contains('.');
            }
        }
        false
    })
}

// ---- 单元测试 ----
#[cfg(test)]
mod tests {
    use super::*;

    /// 由 JSON 文本构造清单，供测试使用。
    fn manifest(json: &str) -> Manifest {
        serde_json::from_str(json).unwrap()
    }

    /// 验证完整清单能被解析出 hook/工具/权限/设置等字段。
    #[test]
    fn parse_full_manifest() {
        let m = manifest(
            r#"{
            "id":"clock","name":"时钟","kind":["prompt","tool"],
            "hooks":["on_prompt"],"tools":["now"],"permissions":["clock"],
            "license":"MIT","licenseUrl":"https://example.com/LICENSE",
            "settings":[{"key":"tz","default":"UTC"}]
        }"#,
        );
        assert!(m.has_hook("on_prompt"));
        assert!(m.is_tool());
        assert!(m.is_prompt());
        assert!(m.has_permission("clock"));
        assert_eq!(m.settings[0].default, "UTC");
        assert_eq!(m.author, "小兔糖糖_OvO");
        assert_eq!(m.author_id, "rabbitc");
        assert_eq!(m.api_version, 1);
        assert_eq!(m.license, "MIT");
        assert_eq!(m.license_url, "https://example.com/LICENSE");
        let plain = Manifest::default();
        assert!(plain.license.is_empty() && plain.license_url.is_empty());
    }

    /// 验证嵌套 section/items 设置被扁平化为 key → default。
    #[test]
    fn nested_setting_defaults_are_flattened() {
        let m = manifest(
            r#"{
            "id":"lb","name":"语言增强","kind":["prompt"],
            "settings":[
              {"section":"风格","items":[
                {"key":"enabled","type":"bool","default":"true","label":"启用"},
                {"key":"style","type":"choice","default":"温柔","options":["温柔","简洁"]}
              ]},
              {"section":"自定义","items":[
                {"key":"extra","type":"text","default":"保持简洁"}
              ]}
            ]
        }"#,
        );
        let defaults = m.setting_defaults();
        assert_eq!(defaults.get("enabled").map(String::as_str), Some("true"));
        assert_eq!(defaults.get("style").map(String::as_str), Some("温柔"));
        assert_eq!(defaults.get("extra").map(String::as_str), Some("保持简洁"));
        assert!(defaults.get("风格").is_none(), "标题节点不该成为设置");
    }

    /// 验证缺省字段被默认值填充。
    #[test]
    fn defaults_fill_when_fields_missing() {
        let m = manifest(r#"{"id":"x","name":"X"}"#);
        assert_eq!(m.version, "1.0.0");
        assert_eq!(m.entry, "main.lua");
        assert!(m.hooks.is_empty());
    }

    /// 验证非法 id 与越界 entry 被拒绝。
    #[test]
    fn reject_bad_id_and_entry() {
        let mut m = manifest(r#"{"id":"bad id"}"#);
        assert!(m.validate().is_err());
        m.id = "ok".into();
        m.entry = "../evil.lua".into();
        assert!(m.validate().is_err());
        m.entry = "main.lua".into();
        assert!(m.validate().is_ok());
    }

    /// 验证版本比较与 API 兼容区间判定。
    #[test]
    fn version_at_least_and_api_compatibility() {
        assert!(version_at_least("1.10.0", "1.9.0"));
        assert!(version_at_least("2.0.0", "1.99.99"));
        assert!(version_at_least("v1.3.0", "1.2.9"));
        assert!(version_at_least("1.2.0-beta", "1.2.0"));
        assert!(version_at_least("1.0.0", ""));
        assert!(!version_at_least("1.9.0", "1.10.0"));
        assert!(!version_at_least("garbage", "1.0.0"));

        let plain = manifest(r#"{"id":"x","name":"X"}"#);
        assert!(plain.api_compatible());
        let bounded = manifest(r#"{"id":"y","name":"Y","apiVersionMin":3,"apiVersionMax":4}"#);
        assert!(
            !bounded.api_compatible(),
            "当前宿主 API 版本为 2，不在 [3,4]"
        );
        assert!(bounded.validate().is_err(), "不兼容的 API 区间应拒绝加载");

        let with_dep = manifest(r#"{"id":"z","dependsOn":[{"id":"base","minVersion":"1.2.0"}]}"#);
        assert_eq!(with_dep.depends_on[0].id, "base");
        assert_eq!(with_dep.depends_on[0].min_version, "1.2.0");
    }

    /// 验证 manifest.toml 能从插件目录直接加载，且字段口径与 JSON 一致。
    #[test]
    fn load_toml_manifest_from_dir() {
        let dir = std::env::current_dir()
            .unwrap()
            .join("../.tmp-build/toml_manifest_test");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(
            dir.join("manifest.toml"),
            r#"
id = "toml-demo"
name = "TOML 示例"
apiVersion = 1
cliOptional = true
kind = ["prompt", "tool"]
hooks = []
tools = ["demo"]
permissions = ["storage"]

[[settings]]
section = "对弈设置"
[[settings.items]]
key = "player_side"
type = "choice"
default = "black"
label = "玩家执棋"
options = ["黑棋|black", "白棋|white"]

[[ui]]
point = "chat_more"
label = "示例"
[ui.launch]
tool = "demo"
args = "{\"action\":\"new\"}"
"#,
        )
        .unwrap();
        let m = Manifest::load(&dir).unwrap();
        assert_eq!(m.id, "toml-demo");
        assert!(m.cli_optional);
        assert_eq!(
            m.setting_defaults().get("player_side").map(String::as_str),
            Some("black")
        );
        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// 验证主动触发声明的解析与合法性校验，并与宿主 API 版本 2 兼容。
    #[test]
    fn trigger_declarations_validate() {
        let m = manifest(
            r#"{
            "id":"remind","name":"提醒","triggers":[
              {"id":"kw","type":"keyword","value":"喝水"},
              {"id":"daily","type":"daily","value":"09:30","cooldownMinutes":60},
              {"id":"idle","type":"idle","value":"30"}
            ]
        }"#,
        );
        assert_eq!(m.triggers.len(), 3);
        assert!(m.triggers.iter().all(|t| t.is_valid()));
        assert!(m.api_compatible());
        assert!(m.validate().is_ok());

        let bad = manifest(r#"{"id":"bad","triggers":[{"id":"x","type":"idle","value":"5"}]}"#);
        assert!(bad.validate().is_err());

        let bounded = manifest(r#"{"id":"old","apiVersionMax":1}"#);
        assert!(
            !bounded.api_compatible(),
            "宿主 API 已升到 2，老上限 1 应拒绝"
        );
    }

    /// 验证技能文档组既能读数组也能读老版单字符串，缺省为空列表。
    #[test]
    fn skill_field_accepts_array_and_legacy_string() {
        let group = manifest(r#"{"id":"calc","name":"C","skill":["SKILL.md","SKILL.calc.md"]}"#);
        assert_eq!(group.skill, vec!["SKILL.md", "SKILL.calc.md"]);

        let single = manifest(r#"{"id":"calc","name":"C","skill":"SKILL.md"}"#);
        assert_eq!(single.skill, vec!["SKILL.md"]);

        let empty = manifest(r#"{"id":"calc","name":"C","skill":""}"#);
        assert!(empty.skill.is_empty());
        assert!(manifest(r#"{"id":"x","name":"X"}"#).skill.is_empty());
    }

    /// 验证工具专属文件名解析与 on_prompt 共享文档选择口径。
    #[test]
    fn shared_skill_picks_generic_docs_only() {
        assert_eq!(skill_tool_of("SKILL.calc.md"), Some("calc"));
        assert_eq!(skill_tool_of("SKILL.run_lua.md"), Some("run_lua"));
        assert_eq!(skill_tool_of("SKILL.Calc.md"), Some("Calc"));
        assert_eq!(skill_tool_of("SKILL.md"), None);
        assert_eq!(skill_tool_of("SKILL..md"), None);
        assert_eq!(skill_tool_of("README.md"), None);

        let dir = std::env::current_dir()
            .unwrap()
            .join("../.tmp-build/skill_group_test");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("SKILL.md"), "共享规则\n").unwrap();
        std::fs::write(dir.join("SKILL.calc.md"), "calc 专属\n").unwrap();

        // 有共享文档时只注入共享文档，工具专属文档留给 load_skill。
        let picked = shared_skill_text(&dir, &["SKILL.md".into(), "SKILL.calc.md".into()]);
        assert_eq!(picked, vec!["共享规则"]);
        // 整组都是工具专属文件时退回整组，避免拿不到任何说明。
        let fallback = shared_skill_text(&dir, &["SKILL.calc.md".into()]);
        assert_eq!(fallback, vec!["calc 专属"]);
        // 未声明时按老口径读默认 SKILL.md。
        let defaulted = shared_skill_text(&dir, &[]);
        assert_eq!(defaulted, vec!["共享规则"]);
        // 按工具取完整说明：共享文档在前，工具专属文档在后；无专属文档时只返回共享文档。
        assert_eq!(
            tool_skill_text(&dir, &["SKILL.md".into(), "SKILL.calc.md".into()], "calc"),
            "共享规则\n\ncalc 专属"
        );
        assert_eq!(
            tool_skill_text(
                &dir,
                &["SKILL.md".into(), "SKILL.calc.md".into()],
                "run_lua"
            ),
            "共享规则"
        );
        assert_eq!(
            tool_skill_text(&dir, &["SKILL.calc.md".into()], "run_lua"),
            ""
        );
        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// 验证域名白名单的精确与一级子域通配符匹配。
    #[test]
    fn host_whitelist() {
        let p = vec!["api.openai.com".into(), "*.example.com".into()];
        assert!(host_allowed(&p, "api.openai.com"));
        assert!(host_allowed(&p, "sub.example.com"));
        assert!(!host_allowed(&p, "evil.com"));
        assert!(!host_allowed(&p, "a.b.example.com"), "通配符只匹配一级子域");
        assert!(host_allowed(&["*".into()], "anything.com"));
    }

    /// 验证 HTML 画布声明必须配 ui:webview 权限，且 webview: 域名与 network: 严格分开。
    #[test]
    fn webview_declaration_requires_permission() {
        let ok = manifest(
            r#"{
            "id":"canvas","name":"画布","webview":{"entry":"web/index.html"},
            "permissions":["ui:webview","webview:cdn.example.com","network:api.example.com"]
        }"#,
        );
        assert!(ok.validate().is_ok());
        assert_eq!(webview_hosts(&ok.permissions), vec!["cdn.example.com"]);
        assert_eq!(network_hosts(&ok.permissions), vec!["api.example.com"]);

        let no_perm = manifest(r#"{"id":"bad","webview":{"entry":"web/index.html"}}"#);
        assert!(no_perm.validate().is_err(), "缺 ui:webview 权限应拒绝");

        let bad_entry = manifest(
            r#"{
            "id":"bad","webview":{"entry":"../index.html"},
            "permissions":["ui:webview"]
        }"#,
        );
        assert!(bad_entry.validate().is_err(), "越界入口应拒绝");
    }
}
