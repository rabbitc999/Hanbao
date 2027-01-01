#!/usr/bin/env python3
"""桌面 Lua 解释器里跑五子棋插件的完整对弈流程。

不需要模拟器：用 App 注入的同一份 json / util，给 host_* 提供桩函数，
验证 idle 静默 → new → move → 结构化棋盘状态输出 → 胜负判定 → stop 回 idle → 会话隔离。
和猜拳不同，这里用户走子文本对 AI 可见；用途：改棋类规则 / 状态机后先跑这个。
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PLUGINS = ROOT / "plugins"
JSON_LIB_LUA = ROOT / "app/src/main/assets/lua/plugin_json_lib.lua"
UTIL_LUA = ROOT / "app/src/main/assets/lua/plugin_util.lua"
STRINGS_LIB_LUA = ROOT / "app/src/main/assets/lua/plugin_strings_lib.lua"
LUA_EXE = ROOT / "android-lua/target/release/lua54.exe"

# 给插件提供的 host_* 桩 + 驱动：按脚本里传进来的动作序列调用 handle_tool，
# 每一步打印关键字段，断言由 Python 侧做。
HARNESS = r"""
local plugin_dir, json_lib, util_lib, strings_lib = ...
dofile(json_lib)
if util_lib then dofile(util_lib) end
if strings_lib then dofile(strings_lib) end

local kv = {}
local chat = {}
local settings = {}
local __session = '1'
function __set_session(id) __session = tostring(id) end
function host_setting(k) return settings[k] or '' end
function host_chat_get(k) return chat[__session .. '|' .. k] or '' end
function host_chat_set(k, v) chat[__session .. '|' .. k] = v end
function host_kv_get(k) return kv[k] or '' end
function host_kv_set(k, v) kv[k] = v end
function host_millis() return '1765000000000' end
function host_now() return '2026-12-18T00:00:00Z' end
function host_log(...) end
function host_debug(...) end
function host_info(...) end
function host_warn(...) end
function host_error(...) end
function host_read_asset(rel)
  local f = io.open(plugin_dir .. '/' .. rel, 'r')
  if not f then return nil end
  local s = f:read('*a'); f:close(); return s
end
local __modules = {}
function require(name)
  if __modules[name] ~= nil then return __modules[name] end
  local rel = name:gsub('%.', '/')
  local source = host_read_asset(rel .. '.lua') or host_read_asset(rel .. '/init.lua')
  if not source then error('module not found: ' .. name) end
  local chunk = assert(load(source, '@' .. rel))
  local module = chunk(name)
  if module == nil then module = true end
  __modules[name] = module
  return module
end

dofile(plugin_dir .. '/main.lua')

-- 从环境变量读动作序列（JSON 数组：每项 {name, args}），逐条执行并打印结果
local seq_file = os.getenv('BOARD_TEST_SEQ')
local f = assert(io.open(seq_file, 'r'))
local seq_text = f:read('*a'); f:close()
local seq = json.decode(seq_text)
for _, step in ipairs(seq) do
  if step.session then __set_session(step.session) end
  if step.settings then
    for k, v in pairs(step.settings) do settings[k] = tostring(v) end
  end
  -- 预置会话隔离缓存：用于构造特定棋面（如提子计数）验证状态输出
  if step.chat then
    for k, v in pairs(step.chat) do chat[__session .. '|' .. k] = v end
  end
  local summary
  if step.hook == 'on_outbound' then
    -- 宿主语义：无 on_outbound 钩子的插件不接管对话，原文照发；有钩子时返回空串表示不接管。
    local rewritten = (type(on_outbound) == 'function')
      and (on_outbound(json.encode({ text = step.text or '', conversation_id = 12 })) or '')
      or ''
    summary = {
      hook = 'on_outbound',
      out = (rewritten == '') and (step.text or '') or rewritten,
    }
  elseif step.hook == 'on_prompt' then
    summary = {
      hook = 'on_prompt',
      out = (type(on_prompt) == 'function')
        and (on_prompt(json.encode({ text = step.text or '', conversation_id = 12 })) or '')
        or '',
    }
  else
    local raw = handle_tool(step.name, json.encode(step.args or {}))
    local res = json.decode(raw)
    summary = {
      hook = 'handle_tool',
      ok = res.ok,
      stopped = res.stopped or false,
      error = res.error or '',
      winner = res.winner or '',
      status = res.status or '',
      passes = res.passes or 0,
      has_result = type(res.result) == 'table',
      result_text = (function()
        if type(res.result) ~= 'table' then return '' end
        local r = res.result
        return '黑' .. tostring(r.black) .. '/白' .. tostring(r.white) .. '/winner' .. tostring(r.winner)
      end)(),
      has_board = type(res.board_state) == 'table' and type(res.board_state.board) == 'table' and #res.board_state.board > 0,
      over = type(res.board_state) == 'table' and res.board_state.over or false,
      text = type(res.direct_reply) == 'table' and res.direct_reply.text or '',
      review = res.review or '',
      review_input = res.review_input or '',
      selected = type(res.board_state) == 'table' and res.board_state.selected or 0,
      record = (type(res.panel) == 'table' and res.panel.record) or false,
      -- 对局指标（三款棋类画布棋盘上方展示）：手数、轮次、执棋方与各棋种专有指标
      move_count = type(res.board_state) == 'table' and res.board_state.move_count or -1,
      turn = type(res.board_state) == 'table' and res.board_state.turn or -1,
      player_side = type(res.board_state) == 'table' and res.board_state.player_side or 0,
      komi = type(res.board_state) == 'table' and res.board_state.komi or 0,
      dead_count = type(res.board_state) == 'table' and res.board_state.dead_count or 0,
      captures = (type(res.board_state) == 'table' and res.board_state.captures) or {},
      last = type(res.board_state) == 'table' and res.board_state.last or 0,
      forbidden = type(res.board_state) == 'table' and res.board_state.forbidden == true or false,
      black_count = type(res.board_state) == 'table' and res.board_state.black_count or -1,
      white_count = type(res.board_state) == 'table' and res.board_state.white_count or -1,
      red_count = type(res.board_state) == 'table' and res.board_state.red_count or -1,
      in_check = type(res.board_state) == 'table' and res.board_state.in_check == true or false,
      has_board_result = type(res.board_state) == 'table'
        and type(res.board_state.result) == 'table'
        and res.board_state.result.black ~= nil,
    }
  end
  print('STEP', json.encode(summary))
end
"""


def run(plugin_id: str, steps: list[dict], tmp: Path) -> list[dict]:
    """用桌面 Lua 解释器执行指定插件的测试步骤序列，返回每步 STEP 结果列表。"""
    json_lib = tmp / "json_lib.lua"
    if not json_lib.exists():
        json_lib.write_text(JSON_LIB_LUA.read_text(encoding="utf-8"), encoding="utf-8")
    harness = tmp / f"harness_{plugin_id}.lua"
    harness.write_text(HARNESS, encoding="utf-8")
    seq_file = tmp / f"seq_{plugin_id}.json"
    seq_file.write_text(json.dumps(steps, ensure_ascii=False), encoding="utf-8")
    import os

    env = dict(os.environ)
    env["BOARD_TEST_SEQ"] = str(seq_file)
    result = subprocess.run(
        [
            str(LUA_EXE),
            str(harness),
            str(PLUGINS / plugin_id),
            str(json_lib),
            str(UTIL_LUA),
            str(STRINGS_LIB_LUA),
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=env,
    )
    if result.returncode != 0:
        raise RuntimeError(f"{plugin_id} 脚本失败：\n{result.stdout}\n{result.stderr}")
    out = []
    for line in result.stdout.splitlines():
        if line.startswith("STEP") and "\t" in line:
            # Lua print 用 tab 分隔：STEP\t{json}
            out.append(json.loads(line.split("\t", 1)[1]))
    return out


def check(cond: bool, msg: str, failures: list[str]) -> None:
    """条件不满足时把失败信息追加到 failures 列表。"""
    if not cond:
        failures.append(msg)


def main() -> int:
    """运行五子棋插件回归测试，全部通过返回 0，否则返回 1 或 2。"""
    if not LUA_EXE.is_file():
        print(f"缺少 Lua 解释器：{LUA_EXE}", file=sys.stderr)
        return 2
    failures: list[str] = []
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)

        # ---- 五子棋：对话不唤醒 → 新局 → 落子 → 棋盘状态 → stop 回 idle → 会话隔离 ----
        g_idle = run(
            "gomoku",
            [
                {"hook": "on_outbound", "text": "我今天被棋子绊倒了"},
                {"hook": "on_prompt", "text": "我想和你下一局五子棋"},
                {"hook": "on_prompt"},
                {"hook": "on_prompt", "text": "我不想下五子棋了"},
                {"name": "gomoku", "args": {"action": "status"}},
            ],
            tmp,
        )
        check(len(g_idle) == 5, f"五子棋 idle 步数应为 5，实际 {len(g_idle)}", failures)
        if len(g_idle) == 5:
            check(
                g_idle[0]["out"] == "我今天被棋子绊倒了",
                f"五子棋对话不接管原文：{g_idle[0]['out']}",
                failures,
            )
            for idx in (1, 2, 3):
                check(
                    g_idle[idx]["out"] == "",
                    f"五子棋不应由对话唤醒：{g_idle[idx]}",
                    failures,
                )
            check(not g_idle[4]["ok"], "五子棋未开局查棋面应失败", failures)

        g = run(
            "gomoku",
            [
                {"name": "gomoku", "args": {"action": "new", "side": "black"}},
                {"name": "gomoku", "args": {"action": "move", "row": 8, "col": "H"}},
                {"name": "gomoku", "args": {"action": "status"}},
                {"name": "gomoku", "args": {"action": "undo"}},
                {"name": "gomoku", "args": {"action": "stop"}},
                {"hook": "on_prompt"},
                {"name": "gomoku", "args": {"action": "status"}},
            ],
            tmp,
        )
        check(len(g) == 7, f"五子棋步数应为 7，实际 {len(g)}", failures)
        if len(g) == 7:
            check(
                g[0]["ok"] and g[0]["has_board"],
                "五子棋 new 应回结构化棋盘状态",
                failures,
            )
            check(
                g[0]["move_count"] == 0
                and g[0]["turn"] == 1
                and g[0]["player_side"] == 1
                and g[0]["forbidden"] is False
                and g[0]["black_count"] == 0
                and g[0]["white_count"] == 0,
                f"五子棋开局指标应初始化：{g[0]}",
                failures,
            )
            check(
                g[1]["ok"] and g[1]["has_board"], "五子棋 move 应回棋盘状态", failures
            )
            check(
                g[1]["move_count"] == 2
                and g[1]["turn"] == 1
                and g[1]["black_count"] == 1
                and g[1]["white_count"] == 1
                and g[1]["last"] >= 1,
                f"五子棋落子后应计手数、棋子数与末手：{g[1]}",
                failures,
            )
            check(
                g[2]["ok"] and g[2]["has_board"], "五子棋 status 应回棋盘状态", failures
            )
            check(g[3]["ok"], "五子棋 undo 应成功", failures)
            check(g[4]["ok"] and g[4]["stopped"], "五子棋 stop 应成功", failures)
            check(g[5]["out"] == "", "五子棋对话不唤醒", failures)
            check(not g[6]["ok"], "五子棋 stop 后查棋面应失败", failures)

        # 对话里的结束词不再终止棋局，结束只由专有界面的 stop 按钮 / 工具调用触发。
        g_stop_text = run(
            "gomoku",
            [
                {"name": "gomoku", "args": {"action": "new"}},
                {"hook": "on_outbound", "text": "不玩了，停"},
                {"hook": "on_prompt"},
                {"name": "gomoku", "args": {"action": "status"}},
            ],
            tmp,
        )
        check(
            len(g_stop_text) == 4,
            f"五子棋文本不结束步数应为 4，实际 {len(g_stop_text)}",
            failures,
        )
        if len(g_stop_text) == 4:
            check(
                g_stop_text[1]["out"] == "不玩了，停",
                f"五子棋对话不应改写原文：{g_stop_text[1]['out']}",
                failures,
            )
            check(g_stop_text[2]["out"] == "", "五子棋对话不应注入提示", failures)
            check(g_stop_text[3]["ok"], "五子棋对话说停不应结束棋局", failures)

        # HTML 画布点击 tap：直接传 0-based 行列号，Lua 规则层换算格点
        g_tap = run(
            "gomoku",
            [
                {"name": "gomoku", "args": {"action": "new"}},
                {"name": "gomoku", "args": {"action": "tap", "row": 7, "col": 7}},
                {"name": "gomoku", "args": {"action": "tap", "row": 7, "col": 7}},
            ],
            tmp,
        )
        check(
            len(g_tap) == 3 and all(s["ok"] for s in g_tap[:2]),
            f"五子棋 tap 点击应成功落子：{g_tap[:2]}",
            failures,
        )
        check(
            not g_tap[2]["ok"] and "已经有子" in g_tap[2]["error"],
            "五子棋 tap 重复落同一格应失败",
            failures,
        )
        check(
            g_tap[0]["has_board"] and g_tap[0]["over"] is False,
            "五子棋开局应回未终局棋盘状态",
            failures,
        )
        check(
            g_tap[0]["record"] is False,
            f"五子棋必须声明 panel.record=false，禁止棋盘落库到对话：{g_tap[0]['record']}",
            failures,
        )

        # 棋谱 review：对局结束后取完整棋谱供 AI 评价，含棋谱关键词（不触发开局提示）
        g_review = run(
            "gomoku",
            [
                {"name": "gomoku", "args": {"action": "new"}},
                {"name": "gomoku", "args": {"action": "move", "row": 8, "col": "H"}},
                {"name": "gomoku", "args": {"action": "review"}},
            ],
            tmp,
        )
        check(
            len(g_review) == 3
            and "完整棋谱" in g_review[2]["review"]
            and "第1手" in g_review[2]["review"],
            f"五子棋 review 应返回完整棋谱：{g_review[2].get('review', '')[:80]}",
            failures,
        )
        check(
            "不要报出任何棋盘坐标" in g_review[2]["review"]
            and "别讲出来" in g_review[2]["review"],
            "五子棋 review 应自带禁念坐标的复盘要求",
            failures,
        )
        # 胜负分明：材料用绝对角色AI / 玩家+ 明确的本局结果，不让 AI 把输赢说反
        check(
            "角色约定" in g_review[2]["review"]
            and "AI 执" in g_review[2]["review"]
            and "玩家执" in g_review[2]["review"]
            and "本局结果" in g_review[2]["review"],
            f"五子棋 review 应分清角色与胜负：{g_review[2].get('review', '')[:120]}",
            failures,
        )
        # 棋谱点评文本走普通聊天，棋类插件不注入任何提示词
        g_review_prompt = run(
            "gomoku",
            [
                {
                    "hook": "on_prompt",
                    "text": g_review[2]["review"],
                    "session": "review",
                },
            ],
            tmp,
        )
        check(g_review_prompt[0]["out"] == "", "五子棋不应在对话中注入提示词", failures)

        # 会话隔离：会话2 独立开局，不读会话1 的棋局
        g2 = run(
            "gomoku",
            [
                {"name": "gomoku", "args": {"action": "new"}, "session": "2"},
            ],
            tmp,
        )
        check(g2 and g2[0]["ok"], "五子棋会话2应能独立开局", failures)

        # ---- 设置驱动：执棋方 / 禁手 / 复盘开关（AI 固定最强档，不设难度） ----
        # 五子棋：本地固定档位应手能 new + move
        out = run(
            "gomoku",
            [
                {"settings": {"difficulty": "easy"}},  # 遗留设置应被忽略
                {"name": "gomoku", "args": {"action": "new"}},
                {"name": "gomoku", "args": {"action": "move", "row": 8, "col": "H"}},
            ],
            tmp,
        )[1:]
        check(
            len(out) == 2 and all(s["ok"] and s["has_board"] for s in out),
            f"五子棋固定档位应能落子：{out}",
            failures,
        )

        # 五子棋：玩家执白时 AI（黑）先手落子
        g_white = run(
            "gomoku",
            [
                {"settings": {"player_side": "white"}},
                {"name": "gomoku", "args": {"action": "new"}},
                {"name": "gomoku", "args": {"action": "status"}},
            ],
            tmp,
        )[1:]
        check(
            "你执白" in g_white[0]["text"],
            f"五子棋玩家执白应提示：{g_white[0]['text']}",
            failures,
        )
        check(
            g_white[0]["move_count"] == 1
            and g_white[0]["turn"] == 2
            and g_white[0]["player_side"] == 2
            and g_white[0]["black_count"] == 1
            and g_white[0]["white_count"] == 0,
            f"五子棋玩家执白应由 AI 执黑先落一手并轮到玩家：{g_white[0]}",
            failures,
        )

        # 五子棋：复盘开关关掉后 review 返回空串
        g_no_review = run(
            "gomoku",
            [
                {"settings": {"review_enabled": "false"}},
                {"name": "gomoku", "args": {"action": "new"}},
                {"name": "gomoku", "args": {"action": "move", "row": 8, "col": "H"}},
                {"name": "gomoku", "args": {"action": "review"}},
            ],
            tmp,
        )[1:]
        check(
            g_no_review[2]["ok"] and g_no_review[2]["review"] == "",
            f"五子棋关掉复盘后 review 应为空：{g_no_review[2]['review'][:80]}",
            failures,
        )

        # 累计战绩：预置黑方四连，玩家补第五子获胜后退出，review 应告诉 AI 用户赢的比较多
        g_win_board = [0] * 225
        for c in range(3, 7):
            g_win_board[7 * 15 + c] = 1
            g_win_board[0 * 15 + c] = 2
        g_win_state = {
            "board": g_win_board,
            "moves": [
                7 * 15 + 3, 0 * 15 + 3,
                7 * 15 + 4, 0 * 15 + 4,
                7 * 15 + 5, 0 * 15 + 5,
                7 * 15 + 6, 0 * 15 + 6,
            ],
            "player_side": 1,
            "ai_side": 2,
            "review_enabled": True,
            "forbidden": False,
            "last": 0 * 15 + 6,
            "last_color": 2,
            "turn": 1,
        }
        g_win = run(
            "gomoku",
            [
                {"chat": {"gomoku.state": json.dumps(g_win_state, ensure_ascii=False)}},
                {"name": "gomoku", "args": {"action": "move", "row": 8, "col": "H"}},
                {"name": "gomoku", "args": {"action": "review"}},
            ],
            tmp,
        )
        check(
            g_win[1]["ok"] and g_win[1]["winner"] == 1,
            f"五子棋补五子应判玩家获胜：{g_win[1]}",
            failures,
        )
        check(
            "累计战绩" in g_win[2]["review"]
            and "我（AI）赢了 0 次" in g_win[2]["review"]
            and "用户赢了 1 次" in g_win[2]["review"]
            and "用户赢的比较多" in g_win[2]["review"],
            f"五子棋退出应告诉 AI 累计战绩：{g_win[2].get('review', '')[-140:]}",
            failures,
        )

    if failures:
        for f in failures:
            print("FAIL", f)
        print(f"五子棋测试失败：{len(failures)} 项")
        return 1
    print("五子棋测试全部通过")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
