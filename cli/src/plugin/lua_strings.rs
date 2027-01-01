//! 注入每个插件 LuaState 的长文案库源码（与 Android 共用同一份 Lua 文件）。
//!
//! 编译期直接嵌入 `app/src/main/assets/lua/plugin_strings_lib.lua`，保证两端
//! `strings.get(key, ...)` 的 TOML 解析与占位符格式化行为完全一致，不产生第二份实现。

/// 纯 Lua 源码，在插件脚本之前 eval，向 `_G` 注入全局 `strings`。
pub const SOURCE: &str = include_str!("../../../app/src/main/assets/lua/plugin_strings_lib.lua");
