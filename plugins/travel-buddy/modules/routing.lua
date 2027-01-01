-- 路径搜索与结果整理：Dijkstra、换乘统计、时间分解、分段与自然语言指引。

local C = require('modules.common')
local M = {}

--- 在站点图上求最短路径
---@param g table 图
---@param start string|table 起点
---@param finish string|table 终点
---@param w string|number 权重
---@param t number 时间
---@param exclude_special any 是否排除特殊边
---@return any 处理结果
local function dijkstra(g, start, finish, w, t, exclude_special)
  local starts = g.stationLines[start] or {}
  local dist, prev, heap = {}, {}, {}
  -- 数值 for 替代 ipairs：ipairs 每次迭代要调用迭代器闭包，热路径上有开销
  -- （微基准 3.6x）。这两处是最内层热循环，优先去掉闭包调用。
  for i = 1, #starts do
    local dir_key = starts[i]
    local line = C.dir_parts(dir_key)
    if not (exclude_special and g.lineSpecial[line]) then
      local id = C.node(dir_key, start)
      dist[id] = 0
      C.heap_push(heap, id, 0)
    end
  end
  local found = nil
  while #heap > 0 do
    local cur = C.heap_pop(heap)
    if cur.cost <= (dist[cur.id] or math.huge) + 1e-9 then
      local dir_key, station = C.node_parts(cur.id)
      if station == finish then
        if not (exclude_special and g.lineSpecial[C.dir_parts(dir_key)]) then
          found = cur.id
          break
        end
      end
      local edges = g.adj[cur.id] or {}
      for i = 1, #edges do
        local edge = edges[i]
        local cost = C.edge_cost(g, cur.id, edge.node, w, t, exclude_special)
        if cost >= 0 then
          local nd = cur.cost + cost
          if nd < (dist[edge.node] or math.huge) - 1e-9 then
            dist[edge.node] = nd
            prev[edge.node] = cur.id
            C.heap_push(heap, edge.node, nd)
          end
        end
      end
    end
  end
  if not found then return nil end
  local path, id = {}, found
  while id do
    path[#path + 1] = id
    id = prev[id]
  end
  for i = 1, math.floor(#path / 2) do
    path[i], path[#path - i + 1] = path[#path - i + 1], path[i]
  end
  return path
end

--- 在图中查找路径
---@param g table 图
---@param start string|table 起点
---@param finish string|table 终点
---@param prefer string 偏好
---@param t number 时间
---@return table|nil 路径或 nil
function M.find_path(g, start, finish, prefer, t)
  local w = C.weights_for(prefer)
  return dijkstra(g, start, finish, w, t, true) or
    dijkstra(g, start, finish, w, t, false)
end

--- 判断同一线路内两个方向键是否属于不同支线/运行交路，必须下车换乘另一趟车。
--- 同一交路的正反方向（起终点互换）或同方向分段运营的延续（共用起点或终点）不算换车。
--- 例如广州 14 号线在新和：东风/广州火车站支线 ↔ 新和/镇龙主线，必须算一次换乘。
---@param dir1 string 方向键
---@param dir2 string 方向键
---@return boolean 是否同线支线/交路切换
function M.is_branch_switch(dir1, dir2)
  if dir1 == dir2 then return false end
  local line1, s1, e1 = C.dir_parts(dir1)
  local line2, s2, e2 = C.dir_parts(dir2)
  if not s1 or not e1 or not s2 or not e2 or line1 ~= line2 then return false end
  if (s1 == e2 and e1 == s2) or s1 == s2 or e1 == e2 then return false end
  return true
end

--- 统计换乘次数：线路变化或同线不同支线/交路切换各算一次；最后一跳虚拟换乘不算。
---@param g table 图
---@param path table 路径
---@return number 换乘次数
function M.count_transfers(g, path)
  local total = 0
  for i = 1, #path - 1 do
    local d1, s1 = C.node_parts(path[i])
    local d2, s2 = C.node_parts(path[i + 1])
    if C.dir_parts(d1) ~= C.dir_parts(d2) or M.is_branch_switch(d1, d2) then
      local last_virtual = (i == #path - 1) and g.virtual[C.virtual_key(s1, s2)]
      if not last_virtual then total = total + 1 end
    end
  end
  return total
end

--- 统计路径信息
---@param g table 图
---@param path table 路径
---@param t number 时间
---@param start_dir string 起始方向
---@return table 路径统计
function M.path_stats(g, path, t, start_dir)
  local train, stop, transfer, entry, wait = 0, 0, 0, 0, 0
  local has_ride = false
  for i = 1, #path - 1 do
    local d1, s1 = C.node_parts(path[i])
    local d2, s2 = C.node_parts(path[i + 1])
    if d1 == d2 then
      has_ride = true
      train = train + C.run_for(g, d1, s1, s2)
      stop = stop + C.number(g.dwell[C.node(d1, s1)], C.number(g.op.dwell, 45))
    else
      -- 异名站站外换乘用虚拟换乘的步行/公交接驳耗时，不套站内换乘缺省时间。
      local virtual = (s1 ~= s2) and g.virtual[C.virtual_key(s1, s2)] or nil
      if virtual then
        transfer = transfer + virtual
      else
        transfer = transfer + C.transfer_seconds(g, s1, d1, d2)
      end
      local next_dir = C.node_parts(path[i + 1])
      local ride_after = (i + 1 < #path) and (next_dir == d2)
      if ride_after then wait = wait + C.boarding_wait(g, d2, t) end
    end
  end
  if has_ride then
    entry = C.number(g.op.entry, 120) * 2
    local first_dir = start_dir
    if not first_dir then first_dir = C.node_parts(path[1]) end
    wait = wait + C.boarding_wait(g, first_dir, t)
  else
    stop, entry, wait = 0, 0, 0
  end
  return { train = train, stop = stop, transfer = transfer, entry = entry, wait = wait,
    total = train + stop + transfer + entry + wait }
end

--- 把路径转换为分步指引
---@param g table 图
---@param path table 路径
---@return table 分步指引
function M.get_steps(g, path)
  local raw = {}
  local current_dir, current_stations = nil, {}
  for _, id in ipairs(path) do
    local d, s = C.node_parts(id)
    if d ~= current_dir and current_dir then
      raw[#raw + 1] = { dir = current_dir, stations = current_stations }
      current_dir, current_stations = d, {}
    end
    current_dir = d
    current_stations[#current_stations + 1] = s
  end
  if current_dir then raw[#raw + 1] = { dir = current_dir, stations = current_stations } end

  local steps = {}
  for idx, seg in ipairs(raw) do
    local stations = seg.stations
    local start_station, end_station = stations[1], stations[#stations]
    if idx > 1 and #stations > 0 then
      local prev = raw[idx - 1].stations
      local prev_end = prev[#prev]
      if prev_end and prev_end ~= start_station then
        local walk = g.virtual[C.virtual_key(prev_end, start_station)]
        if walk then
          local meta = C.virtual_meta(g, prev_end, start_station) or {}
          steps[#steps + 1] = {
            kind = 'walk', from = prev_end, to = start_station,
            minutes = math.max(1, math.floor(walk / 60 + 0.5)),
            mode = meta.mode or 'walk',
            bus_lines = meta.bus_lines,
            fare_mode = meta.fare_mode or 'split',
            limit_minutes = meta.limit_minutes,
            note = meta.note,
          }
        end
      end
    end
    if #stations >= 2 then
      local dir_key = seg.dir
      local line_id, dir_start, dir_end = C.dir_parts(dir_key)
      local ordered = g.dirStations[dir_key] or {}
      local index_of = {}
      for i, name in ipairs(ordered) do index_of[name] = i end
      local actual_end = dir_end
      local dtype = g.dirType[dir_key] or ''
      if dtype:lower() == 'inner' then
        actual_end = (stations[2] or actual_end) .. '（内环）'
      elseif dtype:lower() == 'outer' then
        actual_end = (stations[2] or actual_end) .. '（外环）'
      elseif index_of[start_station] and index_of[end_station] and
          index_of[start_station] > index_of[end_station] then
        actual_end = dir_start
      end
      local ride_seconds = 0
      for i = 1, #stations - 1 do
        ride_seconds = ride_seconds + C.run_for(g, dir_key, stations[i], stations[i + 1])
      end
      local status = idx > 1 and C.transfer_status(g, start_station,
        raw[idx - 1].dir, dir_key) or ''
      local out_station = status == 'out_station'
      local out_fare_mode = nil
      local virtual_walk = 0
      if idx > 1 then
        if out_station then
          out_fare_mode = C.out_fare_mode(g, start_station, raw[idx - 1].dir, dir_key)
        end
        local prev = raw[idx - 1].stations
        local walk = g.virtual[C.virtual_key(prev[#prev], start_station)]
        if walk then
          out_station = true
          virtual_walk = math.max(1, math.floor(walk / 60 + 0.5))
          local meta = C.virtual_meta(g, prev[#prev], start_station) or {}
          out_fare_mode = meta.fare_mode or 'split'
        end
      end
      steps[#steps + 1] = {
        kind = 'ride', line_id = line_id, dir = dir_key,
        line = g.lineNames[line_id] or line_id,
        from = start_station, to = end_station,
        direction = actual_end, stops = #stations - 1,
        minutes = math.max(1, math.floor(ride_seconds / 60 + 0.5)),
        transfer = idx > 1, out_station = out_station,
        out_fare_mode = out_fare_mode,
        walk_minutes = virtual_walk,
      }
    end
  end

  --- 合并同线相邻乘车段；支线/交路切换必须下车换乘，不能合并成一段。
  local merged = {}
  for _, step in ipairs(steps) do
    local last = merged[#merged]
    if last and last.kind == 'ride' and step.kind == 'ride' and
        last.line_id == step.line_id and not M.is_branch_switch(last.dir, step.dir) and
        not last.out_station and not step.out_station and
        last.to == step.from then
      last.to = step.to
      last.stops = last.stops + step.stops
      last.minutes = last.minutes + step.minutes
      last.direction = step.direction
    else
      merged[#merged + 1] = step
    end
  end
  return merged
end

-- ---- 步行替代建议（仅文字提示，不接高德导航） ----

--- 按两站坐标估算步行距离与时间；只有步行明显快于地铁时才给出文字建议。
--- 口径与参考实现的步行建议一致：
--- 经纬度换算成局部平面曼哈顿距离，乘 1.2 膨胀系数、按 1.35 米/秒折算分钟。
---@param g table 站点图
---@param start string 起点站
---@param finish string 终点站
---@param metro_minutes number 地铁方案总耗时（分钟）
---@return table|nil 步行建议或 nil
function M.walking_hint(g, start, finish, metro_minutes)
  local a, b = g.stations[start], g.stations[finish]
  if not a or not b or not a[1] or not a[2] or not b[1] or not b[2] then return nil end
  local lon1, lat1 = C.number(a[1], 0), C.number(a[2], 0)
  local lon2, lat2 = C.number(b[1], 0), C.number(b[2], 0)
  if lat1 == 0 or lon1 == 0 or lat2 == 0 or lon2 == 0 then return nil end
  local lat_diff = (lat1 - lat2) * 111320
  local lon_diff = (lon1 - lon2) * 111320 * math.cos(math.rad((lat1 + lat2) / 2))
  local distance = math.abs(lat_diff) + math.abs(lon_diff)
  local minutes = distance * 1.2 / 1.35 / 60
  local faster = metro_minutes - minutes
  if faster < 1 then return nil end
  local dm, wm, fm = math.floor(distance + 0.5), math.floor(minutes + 0.5), math.floor(faster + 0.5)
  return {
    text = string.format('温馨建议：步行约%d分钟(约%d米)，比地铁快约%d分钟', wm, dm, fm),
    minutes = wm,
    distance_m = dm,
    faster_min = fm,
  }
end

--- 把分步指引格式化为文本
---@param steps table 分步指引列表
---@return string 指引文本
function M.format_guide(steps)
  local parts = {}
  for i, step in ipairs(steps) do
    if step.kind == 'walk' then
      local bus = step.mode == 'bus' and type(step.bus_lines) == 'table' and #step.bus_lines > 0
      local how = bus and ('乘' .. table.concat(step.bus_lines, '、') .. '约' .. step.minutes .. '分钟')
        or ('步行约' .. step.minutes .. '分钟')
      local fare = C.fare_hint(step.fare_mode or 'split', step.limit_minutes)
      local tail = fare ~= '' and ('（' .. fare .. '）') or ''
      parts[#parts + 1] = (i > 1 and '从' .. step.from .. '出站' or '') ..
        how .. '到' .. step.to .. tail
    elseif not step.transfer then
      parts[#parts + 1] = '乘坐开往' .. step.direction .. '方向的' .. step.line ..
        '，' .. step.stops .. '站到' .. step.to
    else
      local kind = step.out_station and '出站换乘' or '换乘'
      local phrase = '在' .. step.from .. kind .. '开往' .. step.direction ..
        '方向的' .. step.line .. '，' .. step.stops .. '站到' .. step.to
      -- 异名站换乘的计价说明已写在 walk 段里，这里只补同站出站换乘的计价提示。
      if step.out_station and (step.walk_minutes or 0) == 0 then
        local fare = step.out_fare_mode == 'split' and '需重新计费'
          or (step.out_fare_mode == 'continuous' and '连续计价' or '')
        if fare ~= '' then phrase = phrase .. '（' .. fare .. '）' end
      end
      parts[#parts + 1] = phrase
    end
  end
  return table.concat(parts, '；')
end

return M
