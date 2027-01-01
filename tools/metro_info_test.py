#!/usr/bin/env python3
"""地铁信息查询工具 metro_info 的桌面回归测试。

用 android-lua 的 lua54 直接加载 travel-buddy/main.lua，挂上 host_* 桩与真实紧凑数据，
验证 specs 声明、线路/站点/线网三种查询、鸦岗端点、出站换乘/公交接驳计价提示、以及输出不含 http 链接。

用法：python tools/metro_info_test.py
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LUA = ROOT / "android-lua/target/release/lua54.exe"
JSON_LIB = ROOT / "app/src/main/assets/lua/plugin_json_lib.lua"
UTIL_LIB = ROOT / "app/src/main/assets/lua/plugin_util.lua"
STRINGS_LIB = ROOT / "app/src/main/assets/lua/plugin_strings_lib.lua"
PLUGIN = ROOT / "plugins/travel-buddy"

# harness 复用 lua_plugin_smoke 的桩：plugin_dir / json_lib / util_lib / strings_lib 由 argv 传入。
HARNESS = r"""
local plugin_dir, json_lib_path, util_lib_path, strings_lib_path = ...
local function read_file(p)
  local f = io.open(p, 'r'); if not f then return nil end
  local s = f:read('*a'); f:close(); return s
end
assert(load(read_file(json_lib_path), '@json_lib'))()
assert(load(read_file(util_lib_path), '@util_lib'))()
assert(load(read_file(strings_lib_path), '@strings_lib'))()

function host_read_asset(rel)
  local f = io.open(plugin_dir .. '/' .. rel, 'r')
  if not f then return nil end
  local s = f:read('*a'); f:close(); return s
end
local __modules = {}
function require(name)
  if __modules[name] ~= nil then return __modules[name] end
  local provider, module_name = name:match('^([^:]+):(.+)$')
  if not provider then module_name = name end
  local rel = module_name:gsub('%.', '/')
  local source = host_read_asset(rel .. '.lua') or host_read_asset(rel .. '/init.lua')
  if not source then source = host_read_asset('../' .. provider .. '/' .. rel .. '.lua') end
  if not source then error('module not found: ' .. name) end
  local module = assert(load(source, '@' .. rel))(name)
  if module == nil then module = true end
  __modules[name] = module
  return module
end
function host_setting(k) return '广州' end
function host_today() return '2026-12-19' end
function host_time() return '12:00:00' end
function host_location() return '' end
function host_location_json() return '{"has_location":false}' end
function host_log(...) end
function host_read(k) return '' end
function host_write(k,v) end
function host_has(k) return false end
function host_http(req) return '' end
function host_notify(...) end
function host_open_url(...) end
function host_launch_app(...) return true end

assert(loadfile(plugin_dir .. '/main.lua'))()
local function call(name, args) return handle_tool(name, json.encode(args)) end

local specs_arr = json.decode(specs())
local names = {}
for _, sp in ipairs(specs_arr) do names[#names+1] = sp.name end
print('SPECS', table.concat(names, ','))

local line = json.decode(call('metro_info', { city='广州', kind='line', query='13号线' }))
print('LINE', json.encode({
  ok=line.ok, formation=line.formation, year=line.year, open=line.open,
  terminals=line.terminals, crowd_n=(line.crowd and #line.crowd or 0),
  has_link=(line.text:find('http') ~= nil),
}))

local st = json.decode(call('metro_info', { city='广州', kind='station', query='客村' }))
print('STATION', json.encode({
  ok=st.ok, name=st.name, transfer=st.transfer, lines=st.lines,
  has_link=(st.text:find('http') ~= nil),
}))

local net = json.decode(call('metro_info', { city='广州', kind='network' }))
print('NETWORK', json.encode({ ok=net.ok, line_count=net.line_count,
  has_link=(net.text:find('http') ~= nil) }))

local auto = json.decode(call('metro_info', { city='广州', query='客村' }))
print('AUTO_KIND', json.encode({ kind=auto.kind }))

-- 同线支线换乘：广州14号线从化客运站→镇龙，在新和换主线，应算1次换乘、2段乘车。
local r1 = json.decode(call('metro_route', { city='广州', from='从化客运站', to='镇龙', detail=true }))
print('ROUTE_XINHE\t' .. json.encode({
  ok=r1.ok, transfers=r1.transfers, n=#(r1.steps or {}),
  mid=(r1.steps and r1.steps[2] and r1.steps[2].from),
  transfer=(r1.steps and r1.steps[2] and r1.steps[2].transfer),
}))

-- 广州14号线太平→朱村：新和同线支线换乘 + 镇龙换21号线，共2次换乘、3段乘车。
local r2 = json.decode(call('metro_route', { city='广州', from='太平', to='朱村', detail=true }))
print('ROUTE_TWO\t' .. json.encode({
  ok=r2.ok, transfers=r2.transfers, n=#(r2.steps or {}),
}))

-- 步行替代提示：体育西路→天河南地铁绕行19分钟，步行约5分钟更短；只给文字提示、不接导航。
local r3 = json.decode(call('metro_route', { city='广州', from='体育西路', to='天河南', detail=true }))
print('WALK_HINT\t' .. json.encode({
  ok=r3.ok, minutes=r3.minutes, hint=r3.walk_hint,
  in_guide=(r3.walk_hint ~= nil and r3.guide:find(r3.walk_hint, 1, true) ~= nil),
  has_link=(r3.guide:find('http') ~= nil or (r3.walk_hint or ''):find('http') ~= nil),
}))
local r4 = json.decode(call('metro_route', { city='广州', from='从化客运站', to='镇龙', detail=true }))
print('WALK_NONE\t' .. json.encode({
  has_hint=(r4.walk_hint ~= nil),
}))

-- 出站换乘 / 公交接驳 / 连续计价：新导航逻辑逐条校验。
local function walk_step(res)
  for _, s in ipairs(res.steps or {}) do
    if s.kind == 'walk' then return s end
  end
  return nil
end
local v1 = json.decode(call('metro_route', { city='广州', from='建设六马路', to='淘金', detail=true }))
local v1s = walk_step(v1)
print('VIRTUAL_CONTINUOUS\t' .. json.encode({
  ok=v1.ok, minutes=v1.minutes, transfer_walk=v1.time_breakdown.transfer_walk_min,
  mode=v1s and v1s.mode, fare=v1s and v1s.fare_mode, limit=v1s and v1s.limit_minutes,
  has_hint=(v1.guide:find('30分钟内连续计价', 1, true) ~= nil),
}))
local v2 = json.decode(call('metro_route', { city='深圳', from='梅塘', to='深理工', detail=true }))
local v2s = walk_step(v2)
print('VIRTUAL_BUS\t' .. json.encode({
  ok=v2.ok, minutes=v2.minutes, transfer_walk=v2.time_breakdown.transfer_walk_min,
  mode=v2s and v2s.mode, fare=v2s and v2s.fare_mode,
  bus=(v2s and v2s.bus_lines and v2s.bus_lines[1]) or '',
  has_mode=(v2.guide:find('乘', 1, true) ~= nil and v2.guide:find('需重新计费', 1, true) ~= nil),
}))
local v3 = json.decode(call('metro_route', { city='武汉', from='武汉火车站', to='武汉站东广场', detail=true }))
print('VIRTUAL_WUHAN\t' .. json.encode({
  ok=v3.ok, minutes=v3.minutes, transfer_walk=v3.time_breakdown.transfer_walk_min,
  has_hint=(v3.guide:find('30分钟内连续计价', 1, true) ~= nil),
}))
local C = require('modules.common')
local g_dg = C.build_graph(C.network('东莞'))
local g_fs = C.build_graph(C.network('佛山'))
print('NEW_CITIES\t' .. json.encode({
  dongguan=(g_dg ~= nil and g_dg.city == '东莞'),
  foshan=(g_fs ~= nil and g_fs.city == '佛山'),
  dg_virtual=(g_dg.virtual[C.virtual_key('老街', '东门')] ~= nil),
  fs_virtual=(g_fs.virtual[C.virtual_key('建设六马路', '淘金')] ~= nil),
}))
"""


def check(cond: bool, msg: str, failures: list[str]) -> None:
    """条件不满足时把失败信息追加到 failures 列表。"""
    if not cond:
        failures.append(msg)


def main() -> int:
    """运行 HARNESS 校验地铁工具输出，全部通过返回 0，否则打印失败并返回 1。"""
    failures: list[str] = []
    # 18 城最新线网数据：虚拟换乘带计价/接驳元数据，出站换乘带计价方式，且无外链。
    # data/ 下还有行政区划表 cities.json 与 districts.json，只筛地铁城市数据（与城市同名文件）。
    files = sorted(
        p for p in (PLUGIN / "data").glob("*.json")
        if p.stem not in ("cities", "districts")
    )
    check(len(files) == 18, f"应有 18 城紧凑数据，实际 {len(files)}", failures)
    for path in files:
        data = json.loads(path.read_text(encoding="utf-8"))
        check("out_fare" in data, f"{path.name} 缺少出站换乘计价表 out_fare", failures)
        check(
            all(
                mode in ("continuous", "split")
                for mode in (data.get("out_fare") or {}).values()
            ),
            f"{path.name} 的出站换乘计价方式非法",
            failures,
        )
        for vt in data.get("virtual") or []:
            check(
                len(vt) in (3, 4), f"{path.name} 虚拟换乘条目格式非法：{vt}", failures
            )
            meta = vt[3] if len(vt) == 4 else {}
            check(
                meta.get("fare_mode", "split") in ("continuous", "split")
                and meta.get("mode", "walk") in ("walk", "bus")
                and "http" not in json.dumps(meta, ensure_ascii=False),
                f"{path.name} 虚拟换乘元数据非法或含链接：{vt}",
                failures,
            )
    with tempfile.NamedTemporaryFile(
        "w", suffix=".lua", delete=False, encoding="utf-8"
    ) as f:
        f.write(HARNESS)
        script = Path(f.name)
    try:
        proc = subprocess.run(
            [
                str(LUA),
                str(script),
                str(PLUGIN),
                str(JSON_LIB),
                str(UTIL_LIB),
                str(STRINGS_LIB),
            ],
            capture_output=True,
            text=True,
            cwd=ROOT,
        )
        if proc.returncode != 0:
            print(proc.stdout)
            print(proc.stderr, file=sys.stderr)
            print("metro_info harness 运行失败", file=sys.stderr)
            return 1
        out: dict[str, dict] = {}
        for ln in proc.stdout.splitlines():
            parts = ln.split("\t", 1)
            if len(parts) != 2:
                continue
            if parts[0] == "SPECS":
                out["SPECS"] = {"names": parts[1]}
            else:
                out[parts[0]] = json.loads(parts[1])
        specs = out.get("SPECS", {}).get("names", "")
        check(
            "metro_info" in specs and "metro_route" in specs,
            f"应声明地铁工具：{specs}",
            failures,
        )
        line = out.get("LINE", {})
        check(line.get("ok") is True, f"线路查询应成功：{line}", failures)
        check(line.get("formation") == "8A", f"13号线编组应为 8A：{line}", failures)
        check(line.get("year") == 2017, f"13号线开通年份应为 2017：{line}", failures)
        check(
            line.get("open") == ["06:00", "23:05"],
            f"运营时间不符：{line.get('open')}",
            failures,
        )
        check(line.get("crowd_n", 0) > 0, f"应含拥挤时段：{line}", failures)
        terms = line.get("terminals") or []
        check(any("鸦岗" in t for t in terms), f"13号线端点应含鸦岗：{terms}", failures)
        check(not any("朝阳" in t for t in terms), f"不应再出现朝阳：{terms}", failures)
        check(line.get("has_link") is False, "线路文本不应含链接", failures)
        st = out.get("STATION", {})
        check(
            st.get("ok") is True and st.get("name") == "客村",
            f"站点查询失败：{st}",
            failures,
        )
        check(st.get("transfer") is True, f"客村应为换乘站：{st}", failures)
        check(st.get("has_link") is False, "站点文本不应含链接", failures)
        net = out.get("NETWORK", {})
        check(
            net.get("ok") is True and net.get("line_count", 0) > 0,
            f"网络概览失败：{net}",
            failures,
        )
        check(net.get("has_link") is False, "概览文本不应含链接", failures)
        check(
            out.get("AUTO_KIND", {}).get("kind") == "station",
            "auto 应识别站点查询",
            failures,
        )
        r1 = out.get("ROUTE_XINHE", {})
        check(
            r1.get("ok") is True
            and r1.get("transfers") == 1
            and r1.get("n") == 2
            and r1.get("mid") == "新和"
            and r1.get("transfer") is True,
            f"广州14号线同线支线换乘应为1次、2段且在新和换乘：{r1}",
            failures,
        )
        r2 = out.get("ROUTE_TWO", {})
        check(
            r2.get("ok") is True and r2.get("transfers") == 2 and r2.get("n") == 3,
            f"太平→朱村应为2次换乘、3段乘车：{r2}",
            failures,
        )
        wh = out.get("WALK_HINT", {})
        check(
            wh.get("ok") is True
            and wh.get("hint")
            and "步行约" in wh["hint"]
            and "比地铁快约" in wh["hint"]
            and wh.get("in_guide") is True
            and wh.get("has_link") is False,
            f"体育西路→天河南应给出步行更快的文字提示且不含链接：{wh}",
            failures,
        )
        check(
            out.get("WALK_NONE", {}).get("has_hint") is False,
            "从化客运站→镇龙不应给出步行替代提示",
            failures,
        )
        vc = out.get("VIRTUAL_CONTINUOUS", {})
        check(
            vc.get("ok") is True
            and vc.get("mode") == "walk"
            and vc.get("fare") == "continuous"
            and vc.get("limit") == 30
            and vc.get("transfer_walk") == 5.0
            and vc.get("has_hint") is True,
            f"建设六马路→淘金应给出连续计价虚拟换乘与 5 分钟换乘耗时：{vc}",
            failures,
        )
        vb = out.get("VIRTUAL_BUS", {})
        check(
            vb.get("ok") is True
            and vb.get("mode") == "bus"
            and vb.get("fare") == "split"
            and "莞深畅行接驳线" in vb.get("bus", "")
            and vb.get("transfer_walk") == 22.0
            and vb.get("has_mode") is True,
            f"梅塘→深理工应给出公交接驳与分段计价提示：{vb}",
            failures,
        )
        vw = out.get("VIRTUAL_WUHAN", {})
        check(
            vw.get("ok") is True
            and vw.get("transfer_walk") == 5.0
            and vw.get("has_hint") is True,
            f"武汉火车站→武汉站东广场应给出连续计价与 5 分钟换乘耗时：{vw}",
            failures,
        )
        nc = out.get("NEW_CITIES", {})
        check(
            all(
                nc.get(k) is True
                for k in ("dongguan", "foshan", "dg_virtual", "fs_virtual")
            ),
            f"东莞/佛山数据与虚拟换乘应可用：{nc}",
            failures,
        )
    finally:
        script.unlink(missing_ok=True)
    if failures:
        for f in failures:
            print("FAIL", f)
        return 1
    print(
        "metro_info 测试全部通过（18城/线路/站点/概览/无链接/鸦岗端点/同线支线换乘/出站换乘与公交接驳/步行建议）"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
