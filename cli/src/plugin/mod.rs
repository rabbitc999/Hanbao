//! Lua 插件系统。
//!
//! 借鉴 ai-companion 的插件口径：每个插件一个目录（manifest.toml / manifest.json + main.lua），
//! manifest 只声明能做什么，权限门控在宿主 API 注册阶段生效——
//! 没声明的权限对应的 host_* 函数根本不进 Lua 全局表，调用即报错。

/// 插件管理器：发现与加载插件、调用 hook、执行工具，全部带错误隔离。
pub mod engine;
/// Lua 侧宿主 API（`host_*`）与权限门控。
pub mod host;
/// 注入插件 LuaState 的轻量 JSON 模块源码。
pub mod lua_json;
/// 注入插件 LuaState 的长文案库源码（与 Android 共用同一份 Lua 文件）。
pub mod lua_strings;
/// 插件清单（manifest.toml / manifest.json）解析与权限判定。
pub mod manifest;
/// `direct_reply.components` 富组件解析与校验，与 Android 侧同口径。
pub mod rich_component;

/// 对外统一暴露引擎侧的插件管理器、直接回复类型与识别函数。
pub use engine::{direct_reply, DirectReply, PluginManager};
/// 对外暴露插件清单类型（当前仅保留 API，故临时允许未使用告警）。
#[allow(unused_imports)]
pub use manifest::Manifest;
