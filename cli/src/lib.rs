//! companion_core — 憨包的对话内核库。
//!
//! 手机端单聊链路的 Rust 等价实现（角色 / DSH 上下文 / 工具循环 / 关系与情绪 / 滚动摘要 / Lua 插件），
//! 供命令行 REPL、QQ / 微信机器人与本地 API / 浏览器管理台（`--serve` 全量服务）共用。
//! 手机端仍是移动端真相源；本库只对齐提示词、存储 schema 与插件协议。
//!
//! 通道与运维模块的分工：
//! - [`qqbot`] / [`weixin`]：两个机器人通道共用同一个 [`service::CompanionService`]；
//!   `--serve` 全量服务不再需要 `--qq` / `--robot` / `--weixin` 开关，也不再看旧配置里的
//!   `[qq].enabled` / `[weixin].enabled`（只要凭证齐全就尝试启动，失败只告警不阻塞本地 API）。
//! - [`outbox`]：QQ / 微信共用的持久化限流待发队列，进程重启后自动续发。
//! - [`autostart`] / [`backup`]：开机自启动与手机备份同步；`installed` / `latest_backup`
//!   公开为只读查询，供管理台回显状态，不修改系统或文件。
//! - [`local_llm`]：本机 llama.cpp 推理托管（显卡探测、GGUF 解析与 HF 下载校验、
//!   `llama-server` 进程托管与降级策略）；`--serve` 另起独立 OpenAI 兼容端口时由
//!   `api::openai_router` 只暴露 `POST /chat/completions`。
//! - [`tray`]：Windows 系统托盘图标；左键单击直达浏览器管理台，右键菜单可退出服务，
//!   给无终端的自启动后台形态提供入口。

// ---- 同步锁容错 ----

/// 获取 `Mutex` 守卫；若先前持有者 panic 导致锁中毒，则恢复内部数据继续运行，
/// 避免机器人通道、待发队列或管理台因一次异常彻底不可用。
pub(crate) fn lock_or_recover<T>(mutex: &std::sync::Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

/// 获取 `RwLock` 写守卫；锁中毒时恢复内部数据（口径同 [`lock_or_recover`]）。
pub(crate) fn write_or_recover<T>(
    lock: &std::sync::RwLock<T>,
) -> std::sync::RwLockWriteGuard<'_, T> {
    lock.write().unwrap_or_else(|e| e.into_inner())
}

/// OpenAI 兼容的 chat/completions 客户端：流式 SSE 解析、工具调用与本地降级策略。
pub mod ai;
/// 本地 HTTP/WS API（`--serve`）：给本地 GUI 与脚本对接的管理与调试接口。
pub mod api;
/// 提示词组装：稳定区、动态区与输出契约，口径对齐手机端 PromptAssembler。
pub mod assembler;
/// 入站附件下载与图片编码（QQ / 微信共用），含 SSRF 防护与体积上限。
pub mod attachments;
/// 开机（登录）自启动登记：Windows 注册表 Run 项与 Linux autostart。
pub mod autostart;
/// 手机备份同步服务：局域网 TCP 中转，供 App 把备份推到电脑或从电脑恢复。
pub mod backup;
/// stdio JSON 帧桥（`--bridge`）：给非 Rust 宿主用的开放接口，stdout 只写协议帧。
pub mod bridge;
/// 内置性格标签定义表，供角色导出 / 导入时校验定义一致。
pub mod builtin_traits;
/// 一轮对话的取消令牌，供 `/stop`、API abort、idle 回收与 AI / 工具 / 摘要共享。
pub mod cancel;
/// 减少关心频率：统计助手已关心次数并渲染动态区提示块。
pub mod care;
/// 单聊对话引擎：一次 turn 串起上下文组装、AI 请求、工具循环、持久化与出站。
pub mod chat;
/// 角色设定数据模型：人格标签、强度滑块、自定义标签、关系与情绪档案。
pub mod companion;
/// 配置加载：TOML 文件为基底，环境变量覆盖敏感项。
pub mod config;
/// DSH 上下文组装：稳定前缀、动态快照、时间块与完整轮裁剪。
pub mod context;
/// 用户意图评价层：纯函数关键词判定，供关系与情绪评价共用。
pub mod intent;
/// 本机 llama.cpp 推理托管：显卡探测、模型下载、GGUF 解析与 llama-server 进程管理。
pub mod local_llm;
/// 情绪动力学：v/a/tension 状态、事件衰减与评价过期。
pub mod mood;
/// 限流 / 风控时的持久化待发队列（QQ 与微信共用），进程重启后自动续发。
pub mod outbox;
/// 角色定位与角色级能力开关，键名与默认值对齐手机端 PersonaSettings。
pub mod persona;
/// Lua 插件系统：插件清单、权限门控、宿主 API 与工具执行。
pub mod plugin;
/// 服务商能力桥接：把当前端点的视觉 / 联网 / 文件解析能力收敛为只读快照。
pub mod provider_capabilities;
/// QQ 机器人运行时：网关、入站处理、斜杠命令与出站发送。
pub mod qqbot;
/// 二维码 SVG 与终端渲染（QQ / 微信扫码登录共用）。
pub mod qr;
/// 手机端局域网中转站：透明转发大模型、ASR、TTS 与余额查询。
pub mod relay;
/// 结构化回复解析：ChatReply JSON 协议（正文 / 图片 / 文件 / 指令）。
pub mod reply;
/// CompanionService：配置、存储、实例表、并发与事件广播的统一入口。
pub mod service;
/// 持久化：角色档案、会话、情绪事件、摘要游标与图片文件。
pub mod storage;
/// 单聊滚动摘要：把超窗历史压成摘要注入动态上下文。
pub mod summary;
/// 提示词模板引擎：变量替换、if 条件与 for 循环。
pub mod template;
/// 角色导入 / 导出：App 与 CLI 互通的统一 JSON 文件格式。
pub mod transfer;
/// Windows 系统托盘图标：无终端后台服务时打开管理台与退出的入口。
pub mod tray;
/// 微信 ClawBot（iLink）通道运行时：长轮询收消息、节流分块发送与待发队列补发。
pub mod weixin;
