#!/usr/bin/env python3
"""纪念日插件回归：纪念日增删、待办勾选、日期计算、系统提醒与每日去重。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PLUGIN = ROOT / "plugins" / "anniversary"
LUA_EXE = ROOT / "android-lua/target/release/lua54.exe"
JSON_LIB_LUA = ROOT / "app/src/main/assets/lua/plugin_json_lib.lua"
UTIL_LUA = ROOT / "app/src/main/assets/lua/plugin_util.lua"
STRINGS_LIB_LUA = ROOT / "app/src/main/assets/lua/plugin_strings_lib.lua"

HARNESS = r"""
local plugin_dir, json_lib, util_lib, strings_lib, today = ...
ROOT_DIR = plugin_dir:match('^(.*)/[^/]+$') or '.'
dofile(json_lib)
dofile(util_lib)
dofile(strings_lib)
local kv = {}
local settings = { remind_days = '7', notify_enabled = 'true' }
local notify_calls = 0
function host_kv_get(k) return kv[k] or '' end
function host_kv_set(k, v) kv[k] = v end
function host_setting(k) return settings[k] or '' end
function host_today() return today end
local ms = 1765000000000
function host_millis() ms = ms + 1000; return tostring(ms) end
function host_notify(req)
  local obj = json.decode(req)
  if not obj or not obj.message or obj.message == '' then return false end
  notify_calls = notify_calls + 1
  return true
end
function host_read_asset(rel)
  local f = io.open(plugin_dir .. '/' .. rel, 'r')
  if not f then return nil end
  local s = f:read('*a'); f:close(); return s
end
assert(loadfile(plugin_dir .. '/main.lua'))()

local f = assert(io.open(os.getenv('ANNIVERSARY_SEQ'), 'r'))
local steps = json.decode(f:read('*a'))
f:close()
local out = {}
for _, st in ipairs(steps) do
  if st.kind == 'timer' then
    out[#out + 1] = { timer = on_timer(st.id or 'anniversary_daily'), notifies = notify_calls }
  elseif st.kind == 'setting' then
    settings[st.key] = st.value
    out[#out + 1] = { setting = st.key }
  else
    local raw = handle_tool('anniversary', json.encode(st.args or {}))
    local obj = json.decode(raw)
    local state = obj.anniversary_state or {}
    local anns, todos = {}, {}
    for _, a in ipairs(state.anniversaries or {}) do
      anns[#anns + 1] = { id = a.id, title = a.title, date = a.date, days_left = a.days_left, repeat_yearly = a.repeat_yearly }
    end
    for _, t in ipairs(state.todos or {}) do
      todos[#todos + 1] = { id = t.id, title = t.title, due = t.due, done = t.done, anniversary_id = t.anniversary_id }
    end
    out[#out + 1] = {
      ok = obj.ok, error = obj.error or '', notice = state.notice or '',
      summary = state.summary or '', pending = state.pending_todos or 0,
      anns = anns, todos = todos, notifies = notify_calls,
    }
  end
end
print('RESULT\t' .. json.encode(out))
"""


def main() -> int:
    """运行纪念日插件回归流程，全部断言通过返回 0。"""
    if not LUA_EXE.is_file():
        print(f"缺少 Lua 解释器：{LUA_EXE}", file=sys.stderr)
        return 2
    import os

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        (tmp / "harness.lua").write_text(HARNESS, encoding="utf-8")
        env = dict(os.environ)
        env["ANNIVERSARY_SEQ"] = str(tmp / "seq.json")

        def run_steps(seq: list[dict]) -> list[dict]:
            """按给定步骤序列驱动 Lua 测试夹具并解析返回结果。"""
            (tmp / "seq.json").write_text(
                json.dumps(seq, ensure_ascii=False), encoding="utf-8"
            )
            res = subprocess.run(
                [
                    str(LUA_EXE),
                    str(tmp / "harness.lua"),
                    str(PLUGIN),
                    str(JSON_LIB_LUA),
                    str(UTIL_LUA),
                    str(STRINGS_LIB_LUA),
                    "2026-12-08",
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                env=env,
            )
            if res.returncode != 0:
                print(res.stdout, res.stderr, file=sys.stderr)
                raise SystemExit(1)
            line = next(
                (x for x in res.stdout.splitlines() if x.startswith("RESULT\t")), None
            )
            if not line:
                print("缺少 RESULT 输出", file=sys.stderr)
                raise SystemExit(1)
            return json.loads(line.split("\t", 1)[1])

        head = [
            {"kind": "setting", "key": "notify_enabled", "value": "true"},
            {"args": {"action": "panel"}},
            {
                "args": {
                    "action": "anniversary_add",
                    "title": "结婚纪念日",
                    "date": "2020-12-12",
                    "repeat_yearly": True,
                    "note": "送花",
                }
            },
            {
                "args": {
                    "action": "anniversary_add",
                    "title": "认识那天",
                    "date": "2026-12-10",
                    "repeat_yearly": False,
                }
            },
            {
                "args": {
                    "action": "anniversary_add",
                    "title": "日期写错",
                    "date": "2026-02-30",
                }
            },
            {"args": {"action": "todo_add", "title": "订蛋糕", "due": "2026-12-10"}},
        ]
        preview = run_steps(head)
        ann_id = preview[2]["anns"][0]["id"]
        todo_id = preview[5]["todos"][0]["id"]
        tail = [
            {
                "args": {
                    "action": "todo_add",
                    "title": "写贺卡",
                    "anniversary_id": ann_id,
                }
            },
            {"args": {"action": "todo_done", "id": todo_id, "done": True}},
            {"kind": "timer"},
            {"kind": "timer"},
            {"args": {"action": "notify_now"}},
            {"args": {"action": "anniversary_delete", "id": ann_id}},
            {"args": {"action": "todo_delete", "id": todo_id}},
            {"args": {"action": "status"}},
            {"kind": "setting", "key": "notify_enabled", "value": "false"},
            {"args": {"action": "notify_now"}},
            {
                "args": {
                    "action": "anniversary_add",
                    "title": "斜杠日期",
                    "date": "2026/12/10",
                }
            },
        ]
        out = run_steps(head + tail)

    failures: list[str] = []

    def check(cond: bool, msg: str) -> None:
        """记录一条断言失败信息，供最后统一输出。"""
        if not cond:
            failures.append(msg)

    check(out[1]["ok"] and len(out[1]["anns"]) == 0, "空清单应返回 ok")
    check(
        out[2]["ok"] and out[2]["anns"][0]["days_left"] == 4,
        f"每年重复纪念日应算出 4 天：{out[2]}",
    )
    check(
        out[3]["ok"]
        and any(
            a["title"] == "认识那天" and a["days_left"] == 2 for a in out[3]["anns"]
        ),
        f"一次性纪念日应算出 2 天：{out[3]}",
    )
    check(
        out[4]["ok"]
        and "日期要用" in out[4]["notice"]
        and len(out[4]["anns"]) == len(out[3]["anns"]),
        f"非法日期应弹框提示且不入库：{out[4]}",
    )
    check(
        "今天" not in out[1]["summary"], f"摘要不应带当天日期文案：{out[1]['summary']}"
    )
    check(out[5]["ok"] and out[5]["pending"] == 1, "新增待办应计入未完成")
    ann_id = out[2]["anns"][0]["id"]
    check(
        out[6]["ok"] and out[6]["todos"][1]["anniversary_id"] == ann_id,
        f"待办应能关联纪念日：{out[6]}",
    )
    todo_id = out[5]["todos"][0]["id"]
    check(out[7]["ok"] and out[7]["pending"] == 1, "勾选一条待办后应剩 1 项未完成")
    check(
        json.loads(out[8]["timer"]).get("action") == "notify",
        f"未提醒当天应返回 notify 动作：{out[8]}",
    )
    check(
        out[9]["timer"] == "{}" and out[9]["notifies"] == 0,
        f"同一天定时器应去重：{out[9]}",
    )
    check(
        out[10]["ok"]
        and "系统提醒已发送" in out[10]["notice"]
        and out[10]["notifies"] == 1,
        f"立即提醒应发出系统通知：{out[10]}",
    )
    check(
        out[11]["ok"]
        and len(out[11]["anns"]) == 1
        and all(t["anniversary_id"] == "" for t in out[11]["todos"]),
        f"删除纪念日只解除待办关联：{out[11]}",
    )
    check(out[12]["ok"] and len(out[12]["todos"]) == 1, "删除待办应生效")
    check(out[13]["ok"] and out[13]["pending"] == 1, "最终应剩 1 项未完成待办")
    check(
        out[15]["ok"]
        and "系统提醒已关闭" in out[15]["notice"]
        and out[15]["notifies"] == 1,
        f"关闭系统提醒后不应再发通知：{out[15]}",
    )
    check(
        out[16]["ok"]
        and any(
            a["title"] == "斜杠日期" and a["date"] == "2026-12-10"
            for a in out[16]["anns"]
        ),
        f"Android 斜杠日期应规范化入库：{out[16]}",
    )

    if failures:
        for f in failures:
            print("FAIL:", f, file=sys.stderr)
        return 1
    print("纪念日插件测试全部通过（增删 / 待办 / 日期 / 系统提醒 / 去重）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
