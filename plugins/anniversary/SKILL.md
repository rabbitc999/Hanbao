# anniversary — 纪念日与待办

普通聊天不自动唤醒本插件，不注入提示词也不改写用户文本。用户从聊天加号面板点纪念日打开清单，或在聊天里明确要求记录重要日子、查看待办、立刻发提醒时，显式调用本工具。

清单按插件持久化保存，跟角色会话无关；每个纪念日有名称、日期、是否每年重复与备注，每条待办有内容、截止日期、关联纪念日与完成状态。日期均用 YYYY-MM-DD。

## 调用

```json
{"action":"invoke","name":"anniversary","arguments":{"action":"panel"}}
```

参数：

- `action`（必填）：`panel` 打开清单、`anniversary_add` 新增纪念日、`anniversary_delete` 删除纪念日、`todo_add` 新增待办、`todo_done` 勾选待办、`todo_delete` 删除待办、`notify_now` 立即发送系统提醒、`status` 只看摘要
- `id`：删除或勾选时填条目的 id，从最近一次返回的 `anniversary_state` 里取
- `title`：纪念日名称或待办内容
- `date`：纪念日日期，YYYY-MM-DD（也接受 2025、12、18 这类斜杠写法，入库统一成 YYYY-MM-DD）
- `repeat_yearly`：纪念日是否每年重复，默认 true
- `due`：待办截止日期，YYYY-MM-DD，可留空
- `anniversary_id`：待办关联的纪念日 id，可留空
- `note`：备注，可留空
- `done`：待办完成状态，`todo_done` 默认 true

## 系统提醒

插件设置页有开启系统提醒与临近提醒天数两项。开启后后台每天检查一次，临近日子或到期未完成待办命中时发一条系统通知；同一天只提醒一次。用户也可以在画布里点立即提醒，或调用 `notify_now` 当场发送。若系统通知权限未授予，提醒不会发出，画布会提示去系统设置放行。

## 怎么回复

- 只说清单里实际有的内容：还有几天、哪几项待办没完成，不要替用户编造日期或事项。
- 工具返回 `anniversary_state.notice` 或 `ok=false` + `error` 时按原因提示用户补齐名称或改成 YYYY-MM-DD 格式；画布里会直接弹框告知失败原因。
- `anniversary_state` 是完整清单与当天日期，画布据此渲染，按 `days_left` 升序排好；不要复述整张清单的长表。
