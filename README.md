# 憨包

本地优先的 Android AI 伴侣 App，自己捏角色，接任意 OpenAI 兼容接口，像发微信一样聊天。

- 聊天记录、聊天记忆都落在本机 Room 数据库；API Key 用 Android Keystore 加密
- 除了你配置的模型服务商，没有第三方服务器参与；没有云同步、没有账号系统
- 当前版本 **1.0.0**，指的是 Android APK 的发布版本；**不打算上架任何应用商店**，通过 GitHub Releases 直接分发 APK 供下载侧载。CLI 已拆到独立仓库 [HanbaoCli](https://github.com/rabbitc999/HanbaoCli)，不随 APK 发版

## 能做什么

- **单聊** 非流式输出、等待回复时可继续发消息（排队合并成下一轮）；带时间和时区感知；正文、图片、文件、关系、情绪用 JSON 返回
- **角色** 人格标签、5 个强度滑块、MBTI（无、16 型、自定义如 3w5）、文字扮演长文本；男、女、自定义、秘密四档性别，预设头像 + 自定义上传
- **图片与画图** 多模态图片输入；模型输出的 SVG、HTML 在聊天里直接渲染，可全屏缩放，存图、存源文件
- **文件** docx、xlsx、txt、md 抽正文，PDF 转图给模型看；附件预览页看全文、翻页、缩放、另存
- **消息** 引用、收藏、多选、重新生成、查找聊天记录（内容、图片、文件）；滚动摘要
- **关系与记忆** 关系类型（可锁定）、情绪变化、聊天记忆（可手动改写、删除）
- **主动消息** WorkManager 周期检查，默认关闭
- **伙伴能力** DeepSeek、OpenAI、Gemini、智谱、阿里百炼、MiniMax、硅基流动、ElevenLabs 等 11 家预设 + 自定义；联网搜索、模型文件解析、在线语音识别、可插拔语音合成
- **角色感官** 角色编辑页的扩展设置 → 伙伴能力设置里可为耳朵（语音识别）与嘴巴（语音合成）选择服务商，系统标签排在最前，默认与大脑一致，也可指定其他模型厂商；嘴巴另提供本地离线合成与按角色选择的在线音色（含可信局域网中转站的电脑端音色清单，音色口径见 [项目口径说明](doc/08-项目口径说明.md)）；眼睛（图片识别）与手掌（文件解析）为开关，打开即跟随大脑服务，关闭则不使用该能力
- **语音输入** 按住说话发语音消息，转写文字直接进聊天记忆；伙伴能力页顶部可按需下载本地 SenseVoice 模型包（体积见 [项目口径说明](doc/08-项目口径说明.md)），就绪时优先离线识别，未下载则把录音上传给角色耳朵选定的在线 ASR 服务（非流式），本地权重不随 APK 打包
- **语音播报** 按角色嘴巴选定的服务整段非流式合成后播放，支持 DeepSeek、OpenAI 兼容、智谱、硅基流动、MiniMax、阿里百炼、ElevenLabs、按角色设置的自定义复刻音色，以及本地 Kokoro 离线合成（伙伴能力页按需下载模型，不联网不上传；模型与音色口径见 [项目口径说明](doc/08-项目口径说明.md)）；聊天页喇叭开关为角色级且默认关闭；选系统则使用手机自带合成
- **插件** Lua 脚本扩展语气、工具、命令，随 APK 分发（内置名单与打包口径见 [项目口径说明](doc/08-项目口径说明.md)），主仓内置联网搜索、纪念日与待办、五子棋与语言增强包。理科人设与工具箱（[StemHanbaoPlugins](https://github.com/rabbitc999/StemHanbaoPlugins)，`calc`/`code`/`cas`/`logic` 真实计算与理工科人设）、出行服务（[TravelHanbaoPlugins](https://github.com/rabbitc999/TravelHanbaoPlugins)，位置天气注入、高德路线、十八城地铁与城市天气）、象棋（[ChineseChessHanbaoPlugins](https://github.com/rabbitc999/ChineseChessHanbaoPlugins)）、围棋（[WeiqiHanbaoPlugins](https://github.com/rabbitc999/WeiqiHanbaoPlugins)）与石头剪刀布（[RpsHanbaoPlugins](https://github.com/rabbitc999/RpsHanbaoPlugins)）已拆为独立仓库并各自发布可导入的插件 zip；在 `build-config.toml` 的 `[[build.plugin_repos]]` 填 GitHub Release 链接即可在构建 APK 时按需注入，也可在插件页直接导入 zip。数学与逻辑题通过 `calc` 表达式求值、`code` 沙箱脚本、`cas` 计算机代数系统与 `logic` 逻辑推演真实执行再作答，设计参考 [VibeLang](https://github.com/rabbitc999/VibeLang)；Android 内置插件默认全部启用（白名单见 [项目口径说明](doc/08-项目口径说明.md)），终端用户可随时手动关闭；每次工具调用的完整参数与结果会写到插件设置页底部的工具调用记录 Markdown，角色级提示词增强默认关闭、在角色编辑页独立维护
- **电脑备份** 数据中心可把全部聊天数据加密备份到同一 Wi-Fi 下的电脑，也能从电脑加载最新备份；电脑端用独立仓库 [HanbaoCli](https://github.com/rabbitc999/HanbaoCli) 的 `hanbao-cli --sync` 服务
- **拍照** 聊天页相机按钮直接调系统相机拍照发给角色
- **数据与分享** 加密 `.bak` 导出导入、局域网分享角色、GitHub 版本检查、五套配色

## 快速开始

前置需要 Android Studio、JDK 17、Android SDK 35。

```bash
./gradlew :app:assembleDebug --offline --console=plain
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

第一次使用时，消息页右上角齿轮 → 伙伴能力 → 新建（填 baseUrl、模型名、API Key）→ 右上角＋新建角色 → 开始聊天。标题栏≡进聊天设置。

关于下载安装，本项目不打算上架 Google Play、各应用商店、App Store，只在 [GitHub Releases](https://github.com/rabbitc999/HanbaoApp/releases) 发布 APK。手机下载后点开安装，系统提示"未知来源"时放行即可；首次安装不建议卸载旧包，直接覆盖以保留聊天数据。

正式版用 `keystore/hanbao-release.jks` 签名，密码写在仓库根的 `keystore.properties`（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`，和 keystore 一起被 `.gitignore` 排除、不入库）；缺少 keystore 或密码时 release 构建会直接失败，不再回落到 Android Debug 证书。

自包含构建可用根目录 `build-config.toml` 声明嵌入的本机大模型、SenseVoice / Kokoro 语音模型与预置伙伴能力，并用 `[build.native]` 选择 ONNX / LLM 两套 so；构建期写入明文 API Key 会产生敏感包，最好不要分发。具体口径见 [项目口径说明](doc/08-项目口径说明.md)。

发布 tag（如 `v1.0.0`）与 GitHub Release 只对应 APK 的三段式 `versionName`，每次发行只发布无后缀主包 `Hanbao-<版本>.apk`，含主仓全部 4 个内置插件；带 `-all-plugin` 的包名与它是历史兼容并行名，内容一致，建议只发无后缀主包（口径见 [项目口径说明](doc/08-项目口径说明.md)）。`versionCode` 与版本号字符串解耦，无论版本怎么变化都保持单调不减（只增或不变），确保侧载覆盖安装始终能识别为升级。Rust 命令行与本机服务已拆到独立仓库 [HanbaoCli](https://github.com/rabbitc999/HanbaoCli)，不随本仓库发版，也不进 APK 的 Release 资产。

## 文档

- [文档索引](doc/00-索引.md) 全部文档导航
- [项目口径说明](doc/08-项目口径说明.md) 版本号、单测项数、数据库 schema、插件名单、语音与中转站等易漂移口径的唯一陈述处
- [使用指南](doc/01-使用指南.md) 每个功能怎么用、常见问题
- [开发指南](doc/02-开发指南.md) 架构、DSH 上下文、数据模型、构建与发布
- [插件开发](doc/03-插件开发.md) 插件包格式、宿主 API、工具调用协议
- [插件 API 参考](doc/04-插件API参考.md) 钩子与 host_* 速查
- [聊天机器人配置](doc/05-聊天机器人配置.md) QQ 机器人、微信 ClawBot、本地 API、手机备份接收、开机自启动
- [棋类插件原理](doc/06-棋类插件原理.md) 棋类插件的规则与应手思路
- [架构与硬约束](doc/07-架构与硬约束.md) 红线细则、情绪关系、发布与已知坑
- [憨包 CLI 与服务器](https://github.com/rabbitc999/HanbaoCli) 独立仓库的 Rust + Lua 命令行与本地服务器，自带内置插件与提示词模板副本，可在电脑上复刻同一套提示词与工具调用流程，并提供手机局域网中转站。

## 测试

```bash
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew :app:testDebugUnitTest --offline
python tools/test_lua_stack.py plugins          # Lua 插件冒烟（lua54 解释器），无需模拟器
```

单测 App 860 项，0 失败、0 跳过；CLI 在独立仓库 HanbaoCli 维护自己的测试。

## 数据与隐私

数据都落在本机目录，`databases/ac.db`（Room）、`files/avatar/`、`files/attachments/`、`files/backgrounds/`、`files/keys/`（Key 明文不落库）。

联网只发生在调用你配置的 AI 接口、局域网分享与电脑中转站（同一 Wi-Fi）、GitHub 版本检查（可关）以及下载可选的本地语音识别与本地语音合成模型（下载源见 [项目口径说明](doc/08-项目口径说明.md)）的时候。换机用 `.bak` 手动导，API Key 要重填。

## 开源许可

本项目以 GNU 宽通用公共许可证第 3 版（LGPL-3.0）发布，可自由使用、修改与再分发；分发修改版时须以同一许可开源并保留版权与许可声明。完整条款见 [LICENSE](LICENSE)，其中援引的 GPL-3.0 全文随附于 [LICENSE.GPL](LICENSE.GPL)。主仓内置插件随 App 以 LGPL-3.0 授权；构建期注入的附加插件仓库按其各自许可。

Lua 引擎由 [mlua](https://github.com/mlua-rs/mlua)（vendored Lua 5.4）提供，作为 Rust 依赖引入，按 MIT 许可分发；Lua 解析器、虚拟机原始代码版权归 Lua.org、PUC-Rio 所有。
