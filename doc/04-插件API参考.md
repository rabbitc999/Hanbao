# 插件 API 参考

面向**直接写插件的人**，照着本文就能从零做出一个能加载、能调用的插件。概念与架构见 [03-插件开发](03-插件开发.md)，用户怎么开关插件见 [01-使用指南](01-使用指南.md) 第 9 节。

本文只讲两件事。

- **入口** 宿主在什么时候、用什么参数调用你的 Lua 函数；
- **出口** 你的 Lua 能调用哪些 `host_*` 能力、参数和返回值是什么。

所有跨边界数据**一律是 JSON 字符串**，JNI 不传 Map、table、函数，Lua 侧用注入的 `json` 模块自己解包。这是理解下面全部签名的前提。

---

## 0. 三分钟最小插件

一个目录 + 两个文件即可加载。内置插件源码放在项目根 `plugins/<id>/`，改完跑 `python tools/build_plugins.py debug|release` 同步到 `app/src/main/assets/plugins/`（构建产物；主仓内置插件全量打包，`--all-plugin` 仅为兼容旧命令保留）；用户插件打包成 zip 后，在插件页点右上角导入，填 zip 直链自动下载安装，或选本地文件，重启 App 后在插件列表打开它。

```text
my-plugin/
  manifest.toml   必需：声明能力（兼容老插件 manifest.json）
  string.lua      可选：长文案表，顶层 `key = '文案'` 赋值
  main.lua        必需：入口脚本
```

`manifest.toml`（提示词增强型）

```toml
id = "my-plugin"
name = "我的插件"
authorId = "rabbitc"
version = "1.0.0"
kind = ["prompt"]
hooks = ["on_prompt"]
entry = "main.lua"

[[settings]]
section = "风格"
[[settings.items]]
key = "enabled"
type = "bool"
default = "true"
label = "启用"
[[settings.items]]
key = "tone"
type = "string"
default = "温柔"
label = "语气"
```

`main.lua`

```lua
function on_prompt(ctx_json)
  local ctx = json.decode(ctx_json or '{}')
  if host_setting('enabled') ~= 'true' then
    return json.encode({ inject_skill = false, fragment = '' })
  end
  return json.encode({
    inject_skill = true,
    fragment = '用户当前在聊' .. tostring(ctx.text or '') .. '，请用简短口吻回应。'
  })
end
```

工具型插件把 `kind` 改成 `["tool"]`，`hooks` 改成 `[]`，并实现 `specs()` + `handle_tool()`（见 §2.2）。

**纯静态规则不必写 `on_prompt`**。manifest 里加 `promptText` 字段写一段文本，宿主拼提示词时直接注入。
`main.lua` 留空即可。适合你有能力真正完成下面的事这类固定声明。与 `on_prompt` 并存时声明式在前、
Lua 片段在后；`inject_skill` 只由 `on_prompt` 决定。可导入的完整示例见仓库 `examples/capability-guide/`（把目录打包成 zip 后从本地导入）。

---

## 1. 加载流程（入口是怎么被找到的）

理解顺序，才知道"我写的函数什么时候会被调用"

```text
App 启动
  → PluginManager.start()
      → 展开 app/src/main/assets/plugins/（构建产物）到 filesDir/builtin_plugins/
      → scan()：读 manifest.toml（兼容 manifest.json），校验 id / entry / timer 间隔等
      → enable(id)（仅上次开启过的插件）：
          建 LuaState → openSafeLibs() → 设 30s 预算
          → 注入 json / strings 模块 + require 加载器
          → 按权限注册 host_* 函数（HostApi.register）
          → 载入 manifest.entry（debug=main.lua 源码 / release=main.luac 字节码）
          → detectHooks(HOOK_NAMES)：探测 9 个事件钩子是否存在
          → 调 on_load(ctx)
          → refreshTools()：调 spec()/specs() 注册工具
  → 运行期：事件钩子 / 工具函数按需调用
```

**关键点**

- **默认启用的插件才会建 LuaState** 具体名单见 [项目口径说明](07-项目口径说明.md)，其余插件用户不打开就不建 LuaState，你的脚本一行都不会跑。
- **事件钩子要预探测** 只有 `HOOK_NAMES` 里的 8 个函数会被 `getGlobal` 探测并缓存；没导出的钩子不会被调用，也不报错。
- **工具函数不探测** `spec()`、`specs()`、`handle()`、`handle_tool()` 由框架直接按名调用，不需要写进 `manifest.hooks`，但**必须声明 `kind: ["tool"]`** 才会注册。
- **失败隔离** 单个钩子抛异常 → 记运行日志 + 连续失败计数，满 5 次自动禁用该插件，不影响聊天主流程。

---

## 2. 入口，宿主调用 Lua 的函数

### 2.1 事件钩子（`HOOK_NAMES`，需写进 `manifest.hooks`）

宿主探测以下全局函数是否存在；存在才在对应时机调用。参数里的 `ctx` 都是 **JSON 字符串**，返回值按表中契约（也是 JSON 字符串）。

| 钩子 | 签名 | 触发时机 | 返回值 |
|:---|:---|:---|:---|
| `on_load` | `on_load(ctx)` | 插件启用完成时（一次） | 忽略 |
| `on_prompt` | `on_prompt(ctx)` | 组装单聊上下文时 | `{inject_skill, fragment}` |
| `on_before_send` | `on_before_send(ctx)` | 用户点发送前 | `{action, text?}` |
| `on_command` | `on_command(cmd, args)` | 输入框输入 `/xxx` | `{action, ...}` |
| `on_timer` | `on_timer(id)` | 定时器到点 | `{action, ...}` |
| `on_settings_changed` | `on_settings_changed(key, value)` | 用户在设置页改了配置项 | 忽略 |

各钩子的 `ctx`、入参实际字段（由宿主构造，插件只能读）

| 钩子 | 入参内容 | 示例 |
|:---|:---|:---|
| `on_load` | `ctx.plugin_id`、`ctx.enabled` | `{"plugin_id":"my-plugin","enabled":true}` |
| `on_prompt` | `ctx.role`（角色名）、`ctx.conversation_id`（会话 id）、`ctx.text`（当前输入，截断 200 字）、`ctx.companion_settings`（按插件 id 分组的角色级设置，仅声明 `promptEnhancement` 且角色总开关开启的插件有值；插件优先读它，读不到回落 `host_setting`） | `{"role":"小雪","conversation_id":12,"text":"今天去哪","companion_settings":{"language-boost":{"style":"温柔"}}}` |
| `on_before_send` | `ctx.text`（待发送原文） | `{"text":"帮我查一下"}` |
| `on_command` | `cmd` 是命令名字符串（不含 `/`）；`args` 是 JSON 字符串 `{"args":"后面的参数"}` | `on_command("当前位置", '{"args":"刷新"}')` |
| `on_timer` | `id` 是 manifest 里声明的 `timer.id` 字符串 | `on_timer("daily")` |
| `on_settings_changed` | `key` 配置项 key；`value` 新值（secret 类型是 `ks:` 密文引用） | `on_settings_changed("style", "傲娇")` |

**`on_prompt` 返回值**（`PluginPromptFragment`，必须是 `{ ... }` 开头的 JSON）

```json
{ "inject_skill": true, "fragment": "注入到动态区的文字" }
```

- `inject_skill: true` → 同时注入 manifest 技能文档组里的共享文档（`SKILL.md` 等非 `SKILL.<工具名>.md` 条目，整组都是工具专属时退回整组）；`false` → 只注入 `fragment`。工具专属文档不在 `on_prompt` 全量注入，只在该工具 `load_skill` 或参数不合法时按需追加。
- `fragment` 为空字符串表示不追加内容。
- 多个插件的片段按插件 id 排序拼接；**只进动态区，不进稳定 system**（改开关不会打穿缓存前缀）。
- 不注入时直接返回 `{"inject_skill":false,"fragment":""}`。

**`on_before_send` 返回值**（`PluginAction`），改写、取消本次发送。

```json
{ "action": "cancel" }
{ "action": "send_message", "text": "改写后的文本" }
```

- `action = "cancel"` → 取消发送；
- 其他合法 action → 取 `text` 字段作为实际发送文本，`text` 为空则放行原文。

**`on_command`、`on_timer` 返回值**（`PluginAction`）

```json
{ "action": "notify", "message": "给用户看的提示" }
```

`action` 白名单（不在名单内的值被忽略并记运行日志）

| action | 含义 | 消费字段 |
|:---|:---|:---|
| `send_message` | 发一条消息 | `text` |
| `inject_prompt` | 注入提示词 | — |
| `open_url` | 打开网页（仅 http、https） | `url` |
| `launch_app` | 拉起 App | `package` |
| `notify` | Toast 提示 | `message` |
| `none` | 什么都不做 | — |
| `cancel` | 取消（`on_before_send` 专用） | — |

注意，`on_command` 一旦有插件返回动作，**命令本身不落库、不发给模型**；多个插件按 id 排序，取第一个给出合法动作的。

### 2.2 工具函数（`kind: ["tool"]`）

框架调用顺序（兼容新旧两套协议，均支持）

```text
声明：优先 specs()（返回数组，一个插件可导出多个工具），否则退回 spec()（单个对象）
执行：优先 handle_tool(name, args_json)，否则退回 handle(args_json)
```

**`specs()`** — 返回工具声明数组 JSON 字符串。每项是一个 `ToolSpec`

```lua
function specs()
  return json.encode({
    {
      name = 'my_tool',
      brief = '一句话短说明，进稳定区目录',
      when = '用户要做某件具体的事',
      description = '给模型看的完整说明：什么时候用、怎么用',
      parameters = { type = 'object', properties = {
        query = { type = 'string', description = '查询内容' }
      }, required = { 'query' } }
    }
  })
end
```

| 字段 | 类型 | 说明 |
|:---|:---|:---|
| `name` | string | 工具名，必填；缺失则该条被跳过 |
| `description` | string | 完整说明，模型在加载 SKILL 时看 |
| `brief` | string | 稳定区短目录用的一句话；空则取 `description` 首句（截 48 字） |
| `when` | string | 触发场景声明，如 `用户要查驾车 / 步行 / 骑行 / 公交路线`；宿主会把所有非空声明按工具名排序自动拼成能力清单条目（形如 `- 触发场景 → 调 <工具名>`），模板不再硬编码工具名 |
| `parameters` | object | JSON Schema（`type/properties/required`）；缺省按 `{"type":"object"}` |

单工具插件可只写 `spec()` 返回单个对象（不套数组）。

**`handle_tool(name, args_json)`** — 按工具名分发；`args_json` 是模型给的参数 JSON 字符串。返回**结果信封** JSON 字符串

```lua
function handle_tool(name, args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then
    return json.encode({ ok = false, error = '参数不是合法 JSON' })
  end
  if name == 'my_tool' then
    return json.encode({
      ok = true,
      tool = name,
      data = { result = '...' },
      content = '给模型读的文本',
      direct_reply = { text = '直接给用户看的正文' }
    })
  end
  return json.encode({ ok = false, error = '未知工具：' .. tostring(name) })
end
```

**结果信封字段**

| 字段 | 类型 | 说明 |
|:---|:---|:---|
| `ok` | bool | **决定气泡成功、失败**：`false` 时工具气泡显示失败，且 `direct_reply` 失效 |
| `content` | string | 回填给模型的结果文本；模型基于它生成最终回复 |
| `direct_reply` | object | 可选，直接上屏、不回传 AI（见下） |
| `data`、其他 | any | 自定义字段，随结果一起回填，方便模型读结构化数据 |

`direct_reply`（`ok=true` 时生效）可任意组合四种内容

```json
{
  "ok": true,
  "direct_reply": {
    "text": "正文",
    "html": "<section>...</section>",
    "files": [{ "name": "结果.csv", "content": "..." }]
  }
}
```

- `text`、`html`、`files` 至少有一个非空才生效；只认正文的场合会把 html 转成代码块、文件转成占位。旧 SVG 画布协议已退役，模型画图的 `image[{type:svg}]` 不受影响。
- 总长度上限 64,000 字符。

**`handle(args_json)`** — 单工具入口，`handle_tool` 不存在时回退到它；出行服务插件（独立仓库 TravelHanbaoPlugins）的 `handle` 对应 `amap_route`，`handle_tool` 按工具名分发全部四个工具。

### 2.3 聊天入口启动参数（`ui[].launch`）

manifest 声明 `ui:[{"point":"chat_more","label":"纪念日","icon":"icon.svg","launch":{...}}]` 后，插件出现在聊天+更多面板。点入口的行为由 `launch` 决定

- **HTML 画布模式**（交互选择页），manifest 声明 `permissions` 含 `ui:webview` 与 `[webview] entry = "web/index.html"`（联网另声明 `webview:<域名>`），`launch` 带 `tool`、`args`、`title`。宿主打开铺满页面的 `PluginCanvasWebView` 并按 `args` dispatch 工具，结果经 `window.onState(stateJson)` 注入 HTML；HTML 自绘界面，交互走 `canvas://action?d=<base64url(json)>`，退出走 `canvas://close`，都不经模型。`panel` 只保留 `{ text, done, record }`；`panel.record`（bool，缺省 false）由插件声明终局是否落进会话，缺省 false 时画布页与聊天页都不落库（棋盘、战况不泄漏到对话，棋类用这个），要保留结果的工具显式声明 `true`。
- **直接执行模式**（无需选择），`launch` 带 `direct = true` 时，宿主直接 dispatch 一次工具，把 `direct_reply` 作为一条助手消息落库上屏。**不需要用户先选任何东西**。
- 未声明 `launch` 的入口回退到插件详情页（名称、权限、卸载）。

交互式界面统一走 HTML、WebView 画布协议（见 `doc/03-插件开发.md` §7）。

### 2.4 消息长按菜单扩展点（`ui[].point = "message_action"`）

已启用插件在 manifest 声明 `ui:[{"point":"message_action","label":"翻译","icon":"icon.svg","launch":{"tool":"translate_msg","args":"{\"target\":\"en\"}","direct":true}}]` 后，宿主长按任意非系统消息时自动追加菜单项（最多 4 项，`label` 最多 8 字，`icon` 同 `chat_more` 走 `PluginIconSvg` 渲染，缺省回退默认图标）；宿主不硬编码任何插件 id 或业务参数。

- 资格判定（`MessageActionProtocol.eligibleExtension`），插件已启用 + 声明 `point = "message_action"` 且带 `launch` + `launch.tool` 在 `specs()`、`spec()` 导出的工具列表中。
- 参数注入（`MessageActionProtocol.mergeArgs`）保留 `launch.args` 的原有键，固定注入结构化 `message` 对象（文本各截断 4,000 字，不做 HTML 拼接）

```json
{"target":"en","message":{"id":42,"role":"user","text":"纯文字","display":"带 [图片] 占位的展示文字","createdAt":1760000000000,"sender":"我","conversationId":7}}
```

- `launch.direct = true`，宿主直接 dispatch 一次工具；返回 `direct_reply` 时落一条助手消息上屏，否则把 `result.content` 回填到输入框（最多 4,000 字），不经模型；无角色、插件停用、工具失败以 Toast 提示。
- `launch.direct = false`（或缺省），打开 `PluginCanvasActivity` 加载 `[webview].entry` 的 HTML 画布页，以合并后的 `args` 开局（仍需 `ui:webview` 权限）。

---

## 3. 出口，Lua 调用宿主的 `host_*` API

### 3.1 命名与调用约定

- 实际注册到 Lua 全局表的名字是**下划线形式**（如 `host_read_asset`）；文档里写的 `host.xxx` 只是记号。
- 传参只接受**标量、JSON 字符串**；跨边界不要传 table、函数、userdata。
- **按权限注册** manifest 没声明的权限，对应函数**根本不存在**，调用即 `attempt to call a nil value`。稳妥写法先判类型，`if type(host_location_json) == 'function' then ... end`。
- 所有调用都在插件专用后台线程执行，30 秒墙钟预算；宿主函数不做阻塞 UI 的操作。

### 3.2 JSON 模块（`json`，无权限要求）

注入的纯 Lua 模块，处理上下文解包与结果打包。

| 函数 | 说明 |
|:---|:---|
| `json.decode(str)` | JSON 字符串 → Lua table；解析失败抛 Lua error，建议 `pcall` |
| `json.encode(v)` | Lua table、标量 → JSON 字符串；不支持函数、userdata |
| `json.object()` | 返回空对象标记；用来区分 `{}` 和 `[]`（空表默认编码成 `[]`） |
| `json.null` | null 哨兵值 |

```lua
local ok, args = pcall(json.decode, args_json or '{}')
if not ok or type(args) ~= 'table' then return json.encode({ok=false, error='参数非法'}) end
local empty_obj = json.encode(json.object())  -- '{}' 而不是 '[]'
```

> `host_json_encode`、`host_json_decode` 也存在，但它们是**把 JSON 字符串规范化**（解析后回写字符串），并不会返回 Lua table。要在 Lua 里读字段请用 `json.decode`。

### 3.3 日志与调试（无权限要求）

| 函数 | 说明 |
|:---|:---|
| `host_log(...)` | 多参数空格拼接写插件运行日志（落 Room `plugin_logs` 表）；首参是 `debug/info/warn/error` 时按级别记 |
| `host_debug(...)`、`host_info(...)`、`host_warn(...)`、`host_error(...)` | 直接按级别记 |
| `host_now()` | 当前 UTC 时间 ISO 字符串 |
| `host_millis()` | 毫秒时间戳字符串（限流、缓存 TTL 用） |
| `host_today()` | 设备本地日期 `YYYY-MM-DD` |
| `host_time()` | 设备本地时间 `HH:mm:ss` |

```lua
host_info('正在查询', city)          -- [my-plugin][INFO] 正在查询 上海
host_error('接口失败', tostring(code))
```

日志正文截断 320 字、`plugin_logs` 每行上限 400 字、只留最近 500 行且仅保留最近 30 天（写入时与 App 启动时按 `PluginAudit.retentionCutoff()` 清理过期），结构化分类写入且可在插件设置页的运行日志筛选查看、清空。**绝不要把 secret、HTTP body 打进日志**。

### 3.4 设置与存储

| 函数 | 权限 | 参数 | 返回 |
|:---|:---|:---|:---|
| `host_setting(key)` | 无 | 配置项 key | 值字符串（未配置返回空串；secret 项返回 `ks:` 引用，取明文用 `host_secret_get`） |
| `host_kv_get(key)` | `storage` | 插件私有 key | 值字符串 |
| `host_kv_set(key, value)` | `storage` | key、值 | 无；值截断 8,000 字 |
| `host_secret_get(key)` | `secret` | 配置项 key | 解密后的明文（失败返回空串） |
| `host_secret_set(key, value)` | `secret` | key、明文 | 无；明文经 Keystore 加密后落库 |
| `host_secret_has(key)` | `secret` | key | boolean |

```lua
local function setting(key, fallback)
  local v = host_setting(key)
  return (v == '' or v == nil) and (fallback or '') or v
end
local api_key = type(host_secret_get) == 'function' and host_secret_get('api_key') or ''
```

secret 明文只存在于 Lua 栈与 Vault 中，落库的是 `ks:` 密文引用；卸载时框架会清理 Keystore 引用。

### 3.5 包内资源与跨插件模块

| 函数 | 权限 | 参数 | 返回 |
|:---|:---|:---|:---|
| `host_read_asset(rel)` | 无（天然限本包） | 相对本插件目录的路径 | 文件 UTF-8 文本；拒绝对返回 nil |
| `host_read_module(provider, rel)` | 需 `moduleDependencies` 声明 | 提供方 id、模块相对路径 | 模块源码；未声明或越界返回 nil |

`require(name)` 已被覆盖，本包 `a.b` → `a/b.lua` 或 `a/b/init.lua`（带缓存）；跨包 `require('provider:modules.name')` 需要在 manifest 里声明 `moduleDependencies`，且只能读白名单路径。共享代码**不共享数据**，模块运行在调用方 LuaState，读到的是调用方的设置与密钥。

`host_read_asset` 有路径逃逸检查，`..`、绝对路径、盘符、符号链接一律拒绝；单文件上限 256KB。大数据（如城市地铁表）要按文件切分。

### 3.6 网络

| 函数 | 权限 | 说明 |
|:---|:---|:---|
| `host_http(req_json)` | `network:<域名>` | 发起 HTTP 请求，返回信封 JSON 字符串 |
| `host_web_search(req_json)` | `system:web_search`（仅内置插件） | 联网搜索，返回 `{ok, results[], ...}` |

**`host_http` 请求 JSON**

```lua
local raw = host_http(json.encode({
  url = 'https://api.example.com/v1?q=...',   -- 必需，须 http/https
  method = 'GET',                              -- 可选，默认 GET
  body = '{"a":1}',                            -- 可选，有 body 时按 JSON 提交
  headers = { ['User-Agent'] = 'MyPlugin/1.0' }-- 可选，仅放行 UA/Accept-Language/Accept
}))
local ok, env = pcall(json.decode, raw)
-- env = { ok=true/false, status=200, body="响应文本" }；失败时 {ok=false, error="原因"}
```

**限制与门控**

- `network:` 权限按域名白名单匹配，支持精确域名与 `*.example.com` 后缀；未授权域名直接拒绝并记运行日志。
- 请求头**只放行** `User-Agent`、`Accept-Language`、`Accept`，禁止 `Authorization`、`Host`、`Cookie`。
- 超时 20 秒；响应体 ≤256KB、截断 32,000 字；**每次事件分发最多 3 次 HTTP**。
- 不允许重定向（跟随跳转被关闭）。

**`host_web_search` 请求 JSON**。`{query, backend, api_key, deepseek_key, limit}`；`backend` 取 `deepseek`、`bing`、`tavily`、`auto`，`limit` 1–8。执行层会再校验插件确实来自内置目录，用户插件即使伪造清单声明也拿不到该能力（返回 `{"ok":false,"error":"仅内置插件可用"}`）。内置 web-search 插件就是它的薄封装。

### 3.7 位置与跳转

| 函数 | 权限 | 返回 |
|:---|:---|:---|
| `host_location_json()` | `location` | 结构化快照 JSON：`{has_location, description, lat, lon, ...}` |
| `host_open_url(url)` | `open_url` | boolean；仅 http、https |
| `host_launch_app(pkg)` | `launch_app` | boolean；包名限定 `[a-zA-Z0-9._]+` |
| `host_open_uri(uri)` | `open_uri:<scheme>` | boolean；自定义 scheme（如 `amapuri`）按 manifest 白名单放行 |

位置来自 App 缓存，不是实时定位；需要新位置由宿主侧触发刷新。权限映射，manifest 声明 `location` 后，工具 dispatch 前宿主会弹 Android 定位权限框（后台 Worker 无前台页面时直接判无权限）。

### 3.8 服务商能力桥接

| 函数 | 权限 | 返回 |
|:---|:---|:---|
| `host_provider_capabilities()` | `provider:capabilities` | `{ok, capabilities:{vision,web_search,file_parsing,balance_api,files_api}, file_extensions, note}` |

只读查询当前会话绑定的服务商（无会话时用默认服务）能力，插件据此决定是否声明自己支持图片、联网、文件解析。
不要仅凭文字假装具备能力。执行层做权限与频率复查，并返回二次脱敏快照，**不含 `apiKey`、`baseUrl`、Files API 地址**。
文件识别只走服务商 `file_id`，插件不得据此做本地文字抽取或图片识别；CLI 侧同源返回 `[api.capabilities]` 脱敏快照。

### 3.9 受控系统提醒

| 函数 | 权限 | 参数 | 返回 |
|:---|:---|:---|:---|
| `host_notify(reqJson)` | `system:notify` | `{title, message}`，`message`（或 `text`）不能为空 | `true` 表示通知已发出；`false` 表示无通知权限、超频或当前环境不支持（CLI 固定返回 `false`） |

调用走执行层复查，标题 60 字、正文 240 字、每插件每分钟最多 3 条；无 POST_NOTIFICATIONS 权限时静默返回 false，插件应提示用户去系统设置放行，不要反复重试。后台定时器也可返回 `{"action":"notify","title":"...","message":"..."}` 动作 JSON，由宿主同一通道发出；同一天是否去重由插件自己用 `host_kv_*` 记录日期控制。`anniversary/main.lua` 展示了立即提醒与每日去重两种用法。

---

## 4. manifest 字段速查

| 字段 | 默认 | 说明 |
|:---|:---|:---|
| `id` | 必填 | `[a-zA-Z0-9._-]+`；同名不同作者用 `authorId.id` 命名空间并存 |
| `name`、`author`、`authorId` | — | 展示名、作者、命名空间（默认 `rabbitc`） |
| `version`、`minAppVersion`、`apiVersion` | `1.0.0`、`""`、`1` | 版本信息与 API 级别 |
| `license`、`licenseUrl` | `""`、`""` | 许可证名或 SPDX 标识，可选的许可证链接；详情页展示，列表搜索匹配 |
| `kind` | `["tool"]` | `prompt`（提示词增强）、`tool`（工具调用），可同时声明 |
| `hooks` | `[]` | 声明要探测的事件钩子（§2.1 的 9 个） |
| `commands`、`tools`、`timers` | `[]` | `/` 命令、工具名、定时器（`interval_minutes >= 15`） |
| `ui` | `[]` | UI 扩展点声明 `[{point,label,icon,launch?}]`，支持 `chat_more`（聊天加号面板）与 `message_action`（消息长按菜单）（见 §2.3、§2.4） |
| `moduleDependencies` | `[]` | 跨插件模块白名单 `[{plugin, modules:["modules/x.lua"]}]` |
| `permissions` | `[]` | 见 §5 |
| `settings` | `[]` | 设置项，支持 `section`、`group` 两级分组；单项可标 `roleScoped = true` 归属角色级提示词增强页 |
| `promptEnhancement` | `false` | 是否作为角色级提示词增强插件出现在角色提示词增强页；只有声明 true 且有 `roleScoped` 项的插件受角色开关门控 |
| `skill`、`readme` | `[]`、`README.md` | 技能文档组（Markdown 文件名列表，兼容单字符串）：`SKILL.md` 为共享说明，`SKILL.<工具名>.md` 为工具专属说明按需加载；`readme` 为详情页介绍页 |
| `entry` | `main.lua` | 入口脚本（`.lua` 或 `.luac`） |
| `webview` | 无 | HTML 画布声明 `[webview] entry = "web/index.html"`（需 `ui:webview` 权限，单文件内联，替代旧 SVG 画布协议） |

**设置项类型**。`bool`、`secret`、`image`、`text`、`number`、`int`、`date`、`dateTime`、`time`、`choice`、`enum`。`choice` 的 `options` 支持 `显示文本|存储值`，`multiple: true` 时多选、值用英文逗号连接。`image` 选图后宿主复制进 filesDir，绝不存 `content://`。

---

## 5. 权限清单

| 权限写法 | 开放的能力 |
|:---|:---|
| `storage` | `host_kv_get`、`host_kv_set` |
| `secret` | `host_secret_get`、`host_secret_set`、`host_secret_has` |
| `network:<域名>` | `host_http`（域名白名单，可写 `*.example.com`） |
| `system:web_search` | `host_web_search`（**仅内置插件生效**） |
| `history:read` | `host_history_read`（只读当前会话历史） |
| `attachment:read` | `host_attachment_read`（按需读当前会话图片切片；文件识别只走服务商） |
| `system:notify`、`system:clipboard`、`system:share`、`system:calendar` | 受控通知、剪贴板只写、系统分享、日历新建 |
| `provider:capabilities` | `host_provider_capabilities`（只读当前服务商脱敏能力快照，不含 Key 与端点） |
| `ui:webview` | 允许声明 `[webview].entry` 打开 HTML、WebView 画布（JS 不注入宿主对象） |
| `webview:<域名>` | 画布内允许发起的 https GET 域名白名单（可写 `*.example.com`，与 Lua `network:<域名>` 独立） |
| `location` | `host_location_json` |
| `open_url` | `host_open_url` |
| `launch_app` | `host_launch_app` |
| `open_uri:<scheme>` | `host_open_uri`（自定义 scheme 白名单） |

门控分三层，① manifest 声明 + 安装时用户确认 → ② 每次调用复查（域名、路径、scheme）→ ③ Android 运行时权限由宿主统一持有，插件不接触 `Context`。

---

## 6. 限制一览（硬上限）

| 项 | 上限 |
|:---|:---|
| 单插件执行预算 | 30 秒（墙钟 + 指令计数，死循环会被中断） |
| 启用插件数 | 512 |
| 连续失败自动停用 | 5 次 |
| 工具返回结果 | 64,000 字符 |
| KV 单值 | 8,000 字 |
| `host_read_asset` 单文件 | 256KB |
| HTTP | 每轮 3 次、响应 ≤256KB、截断 32,000 字、超时 20 秒 |
| 单份 SKILL 文档 | 2,000 字（注入时按 `共享 + 工具专属` 拼接，整段上限 3,000 字） |
| README.md | 12,000 字 |
| UI 节点 | 40 个、文本 200 字、payload 500 字 |
| 日志 | 正文 320 字、行、最多保留 500 行且仅保留最近 30 天 |

---

## 7. 从内置插件抄模板

以下内置插件都是可运行范例，源码在项目根 `plugins/<id>/`（assets 同名目录是构建产物）

| 想学什么 | 看哪个 |
|:---|:---|
| `on_prompt` 条件注入 + 读包内文件 + 读设置 | 独立仓库 LanguageBoostHanbaoPlugins 的 `main.lua` |
| 单工具 `spec()` + `handle_tool()` + `host_kv_*` 持久化 + HTML 画布 + `host_notify` 系统提醒 | 独立仓库 AnniversaryHanbaoPlugins 的 `main.lua` + `web/` |
| 多工具 `specs()` + `handle_tool()` + `on_prompt` / `on_timer` + `require` 模块 + 离线数据 + 路线推算 | 独立仓库 TravelHanbaoPlugins 的 `main.lua` + `modules/` |
| 薄桥接系统能力 `host_web_search` | 主仓内置 `plugins/web-search/main.lua` |

主仓内置插件目前只有 `web-search`，源码在 `plugins/web-search/` 里可作范例；纪念日与待办、五子棋、语言增强包、理科人设与工具箱、出行服务、象棋、围棋、石头剪刀布的源码在各自独立仓库。

每个插件的 `manifest.toml`、`string.lua`、`SKILL.md` 一并对照看，manifest 决定"能做什么"，string.lua 存长文案与格式化模板，SKILL.md 决定"模型怎么用"。

### 长文案与 `strings.*` API

`plugin_strings_lib.lua` 在 JSON 模块之后注入，向全局表暴露 `strings`

| 函数 | 说明 |
|:---|:---|
| `strings.get(key, ...)` | 读本插件 `string.lua` 中 `key` 的值；无参数返回原文，有参数按占位符格式化；key 不存在返回 `''` |
| `strings.has(key)` | 判断 key 是否存在 |
| `strings.format(template, ...)` | 直接格式化任意模板（`{}` 顺序、`{1}` 0 基索引、`{:2F}` 两位小数、`{{`、`}}` 字面花括号、Lua `\n` 转义） |
| `strings.load(source)`、`strings.table()` | 在独立 env 求值顶层赋值源码、返回当前插件文案表；语法错误返回空表 |

`string.lua` 不使用 `return` 或外层大括号，直接顶层 `key = '文案'`，详见 `doc/03-插件开发.md` §2.1。

---

## 8. 调试

```bash
# lua54 解释器 + 全部内置插件冒烟（无需模拟器，缺解释器自动 cargo build）
python tools/test_lua_stack.py plugins
# 单插件冒烟：用 host_* 桩跑 spec / handle / on_prompt
tools/lua_plugin_smoke.py --sample='{"query":"天气"}'
# 真机探测：debug 包专属，跑一次 on_prompt 把片段打到 logcat
# tools/device_test.py 封装了 adb 跳转 / DEBUG_PLUGIN_PROBE
```

排查顺序建议，① `manifest.toml`（或 `manifest.json`）是否被 `scan()` 拒绝（插件运行日志有 `manifest invalid`）→ ② 插件是否真的 enable（`host_log` 是否出现）→ ③ 钩子名是否写进 `hooks` 且全局函数已导出 → ④ `host_*` 调用是否因权限未声明而 nil → ⑤ 返回值是否是合法 JSON 字符串。日志写进本机数据库 `plugin_logs` 表（最近 500 行且仅保留最近 30 天），可在插件设置页运行日志筛选查看；本地调试也可直接看 logcat。

---

## 9. 常见坑

- **跨边界传 table 给宿主函数** JNI 不支持 Map，Lua table 回 Java 只取数组部分；一律先 `json.encode`。
- **忘了 `pcall(json.decode, ...)`** 非法 JSON 会直接抛错中断钩子，记一次失败，满 5 次自动禁用。
- **把 secret 值写进日志、结果正文** 日志表与聊天都会留痕，取明文只能用 `host_secret_get` 且不要外泄。
- **用 `{}` 却期望空对象** `json.encode({})` 得到 `[]`，空对象要用 `json.object()`。
- **SKILL 写进稳定 system** 必须用 `on_prompt` 的 `fragment` 或工具类 SKILL 通道，用户改开关才不会打穿缓存前缀。
- **工具失败却返回 `ok=true`** `ok` 字段直接决定气泡成败与 `direct_reply` 是否生效，业务失败务必返回 `ok=false`。
- **伪造 `system:web_search` 声明** 执行层校验内置来源，用户插件拿不到，别在这条路上浪费时间。
