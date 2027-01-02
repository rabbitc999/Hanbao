# AGENTS.md

给接手仓库的 AI 和协作者，这里只放改代码前必须知道的红线。细则按主题查 `doc/00-索引.md`。

## 真相源与口径

- Android APK 版本 **1.0.0**，以 `app/build.gradle.kts` 的 `versionName` 为准；`versionCode` 单调不减，当前 106。CLI 已拆到独立仓库 HanbaoCli，不再在本仓库；发布 tag 为三段式 `vX.Y.Z`，APK 只在 GitHub Releases 分发。
- 插件源码真相源是根 `plugins/`，`app/src/main/assets/plugins/` 是构建产物；JNI 包名 `com.rabbitc.hanbao.lua.jni`，改 `android-lua/src/lib.rs` 必须重编两 ABI `.so` 并跑 host-test。APK 默认只装 `arm64-v8a` 一套 so（避免 x86_64 让体积膨胀），CI 用 `-PincludeX86=true` 验证 x86_64 可打包后删除验证 APK。
- 版本号、单测项数、数据库 schema、插件名单与语音失败行为等易漂移口径集中在 `doc/08-项目口径说明.md`，其它文档链接指向、不重复列举具体值；改动时先改代码真相源，再只更新该文档一处，最后跑 `python tools/ci_gate.py` 核对门禁同步口径。

## 红线

1. AI 不操作手机，只允许 `adb install`，禁止点击、滑动、输入、UI dump、`am start`、截图验收。
2. Kotlin + XML、ViewBinding，不引 Compose、Fragment、Navigation；根页三个平级，二级页最多两层，`screenOrientation="portrait"`。
3. 强调色只引用 `?attr/mcAccent*`、`mcBubble*`、`mcHead`、`mcPageBg`、`mcRipple`，不写死色值；图标按钮用 vector，不用 emoji。
4. 表单改动即自动保存，不设保存按钮；危险操作二次确认；调试入口用 `BuildConfig.DEBUG` 包住。
5. 绝不泄露真实 API Key、token、密码到源码、测试、文档、日志或提交；密钥只经 Keystore、环境变量、`host_secret_get`。
6. 服务商能力只走 `ProviderCapabilityBridge`、`[api.capabilities]`，图片与文件识别只交服务商 `file_id`，软件内部不做文字抽取或 OCR。
7. 单聊上下文唯一入口 `core/context/DshContext.assemble()`；`RecentMessageCache` 只读不写；`conversations` 只存单聊。
8. 一插件一 LuaState 串行到 `plugin-lua` 单线程，禁止 UI 线程直接调；系统插件不可卸载，用户 zip 导入与系统内置 id 冲突禁止、与用户插件同 id 需确认覆盖。
9. 新增或改动代码补中文 API 注释与 `// ---- 段落 ----`，说明为什么与边界；纯注释改动不夹带行为变更。
10. 注释与展示文案禁止中文方括号引号、上游提交号；给人读的插件文档不出现算法名；提示词模板例外。
11. 发布前必须过 `sh ci.sh`（8 项门禁），`tools/release.py` 默认自动跑门禁。
12. 禁止强制提交（`git push --force`、`--force-with-lease`）与任何改写已推送历史的操作（rebase、reset 后强推、删除并重建远端分支）；撤销已推送提交只能用 `git revert` 追加反向提交。强制提交会重写历史，让同一批改动以新提交重新计入 GitHub 贡献，刷高提交数。
13. 提交标题禁止使用冒号，提交信息禁止直角引号与 @ 符号，中文冒号、英文冒号、直角引号与 @ 都不行，仓库自带 `.githooks/commit-msg` 钩子本地拒绝，CI 门禁也会拦截。

## 文档导航

- `doc/00-索引.md` 全部文档索引
- `doc/01-使用指南.md` 功能怎么用
- `doc/02-开发指南.md` 架构、数据模型、构建与测试
- `doc/03-插件开发.md`、`doc/04-插件API参考.md`，插件规范与 API
- `doc/05-关联仓库与附加插件.md` 本仓库范围、HanbaoCli 与独立插件仓库、附加插件装法
- `doc/06-棋类插件原理.md` 棋类插件实现思路
- `doc/07-架构与硬约束.md` 完整硬规则、上下文口径、情绪关系、发布与已知坑
- `doc/08-项目口径说明.md` 版本号、单测项数、数据库 schema、插件名单、语音失败行为等口径的唯一陈述处
- `doc/09-快速开始.md` 下载安装、第一次配置与从源码构建运行
