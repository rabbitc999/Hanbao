-- travel-buddy：出行与位置天气助手。
-- 高德路线（amap_route）+ 十八城地铁规划与信息（metro_route / metro_info）+ 指定城市天气（city_weather），
-- 并通过 on_prompt 注入当前位置与天气、on_timer 定时刷新天气缓存。
-- 单工具老契约 spec()/handle() 对应 amap_route；specs()/handle_tool() 导出全部四个工具。
-- 密钥只经 host_secret_get 在 Lua 栈内使用，不写日志、不进 prompt。
-- 地铁线路组织与时间口径见 modules/common.lua，行程推算与分段见 modules/routing.lua。
-- 位置反查见 modules/geo.lua，天气见 modules/weather.lua 与 modules/city_weather.lua。
-- 地铁信息只读紧凑数据里的 info/open/headway/crowd，输出纯文本，刻意不含任何链接。
-- 数据来源（GitHub 同步来源）：https://github.com/rabbitc999/MetroPhone （最新线网数据）
-- 与 https://github.com/rabbitc999/MetroEditor （地图数据编辑器）；同步命令 python tools/convert_metro_assets.py。
-- 行政区划数据由 python tools/convert_admin_areas.py 生成 data/cities.json 与 data/districts.json。
local C = require('modules.common')
local R = require('modules.routing')
-- 逆地理模块已与入口同插件，直接包内 require；它读本插件自己的 Key 与缓存。
local ok_amap, AMAP = pcall(require, 'modules.amap')
if not ok_amap then AMAP = nil end
local geo = require('modules.geo')
local weather = require('modules.weather')
local city_weather = require('modules.city_weather')

-- ---- 位置与天气刷新常量 ----
-- 位移超过这个距离就重新取天气（公里）。人没怎么动就不重复请求。
local MOVE_KM = 5.0
-- 天气缓存有效期（毫秒）：2 小时，和迁移前的 WeatherCachePolicy 一致。
local TTL_MS = 2 * 60 * 60 * 1000

-- 天气缓存块与采样点落 host_kv，键名沿用位置天气时期的写法，缓存口径不变。
local KV_BLOCK = 'wx_block'
local KV_CITY = 'wx_city'
local KV_AT = 'wx_at'
local KV_LAT = 'wx_lat'
local KV_LON = 'wx_lon'

--- 对字符串做 URL 百分号编码
---@param s string 字符串
---@return string 编码后的字符串
-- ---------- 通用 ----------
local function urlencode(s)
  s = tostring(s)
  return (s:gsub('[^%w%-_%.~]', function(c)
    return string.format('%%%02X', string.byte(c))
  end))
end

--- 把输入安全地转换为数值
---@param v any 数值
---@return number 数值
local function num(v) return tonumber(v) or 0 end

--- 把输入安全地转换为文本
---@param v any 数值
---@return string 文本
local function text(v)
  if v == nil then return '' end
  return tostring(v)
end

--- 把输入安全地转换为数值，空串与 nil 返回 nil（天气坐标与时间戳用）
---@param v any 值
---@return number|nil 数值或 nil
local function num_or_nil(v)
  if v == nil or v == '' then return nil end
  return tonumber(v)
end

--- 返回当前毫秒时间戳
---@return number 毫秒时间戳
local function now_ms()
  local n = tonumber(host_millis and host_millis() or '')
  return n or 0
end

--- 向键值缓存写入数据
---@param key string 键名
---@param value any 值
---@return nil 无返回值
local function kv_set(key, value)
  host_kv_set(key, text(value))
end

--- 读取插件设置，空值回落到默认值
---@param key string 键名
---@param fallback any 缺省值
---@return string 设置值或默认值
local function setting(key, fallback)
  local value = host_setting(key)
  return value == '' and (fallback or '') or value
end

--- 判断某项设置是否开启
---@param key string 键名
---@param default any 默认值
---@return boolean 是否开启
local function enabled(key, default)
  return setting(key, default and 'true' or 'false') == 'true'
end

--- 读取并缓存当前位置快照
---@return table|nil 位置快照或 nil
local function location_snapshot()
  local ok, parsed = pcall(json.decode, host_location_json())
  if ok and type(parsed) == 'table' then return parsed end
  return { has_location = false }
end

--- 在地铁网络中解析站点
---@param g table 图
---@param query string 查询内容
---@param nearest table 最近站点信息
---@param args table 参数表
---@return table|nil 站点信息或 nil
local function resolve_station(g, query, nearest, args)
  local raw = tostring(query or '')
  local current_aliases = { ['@me'] = true, ['当前位置'] = true, ['我的位置'] = true,
    ['最近站'] = true, ['最近车站'] = true }
  if current_aliases[raw] or (args and args.use_my_location == true) then
    if nearest then return nearest.name end
    return nil
  end
  if raw == '' then return nil end
  local list = C.candidates(g, raw)
  for _, name in ipairs(list) do if name == raw then return name end end
  return list[1]
end

--- 从参数或定位中解析城市
---@param args table 参数表
---@param loc any 位置
---@return string|nil 城市名或 nil
-- 城市解析：route 与 info 共用；返回 city, error, auto。
local function resolve_city(args, loc)
  local city_arg = args.city or host_setting('city')
  if C.is_auto_city(city_arg) then
    local city = C.detect_city(loc)
    if not city then
      return nil, strings.get('auto_city_error'), true
    end
    return city, nil, true
  end
  return C.city_key(city_arg), nil, false
end

--- 按出行方式构造高德 API 端点
---@param mode string 出行方式
---@return any 处理结果
-- ---------- 工具 1：高德路线规划 ----------
local function amap_endpoint(mode)
  if mode == 'walking' then return 'https://restapi.amap.com/v3/direction/walking' end
  if mode == 'bicycling' then return 'https://restapi.amap.com/v4/direction/bicycling' end
  if mode == 'transit' then return 'https://restapi.amap.com/v3/direction/transit/integrated' end
  return 'https://restapi.amap.com/v3/direction/driving'
end

-- ---- 工具 1 规格：长描述由 string.lua 提供，保持与 spec()/specs() 同源 ----
local AMAP_SPEC = {
  name = 'amap_route',
  brief = strings.get('amap_spec_brief'),
  when = '用户要查驾车 / 步行 / 骑行 / 公交路线',
  description = strings.get('amap_spec_description'),
  parameters = { type = 'object', properties = {
    origin = { type = 'string', description = strings.get('amap_origin_description') },
    destination = { type = 'string', description = strings.get('amap_destination_description') },
    mode = { type = 'string', description = strings.get('amap_mode_description') },
    city = { type = 'string', description = strings.get('amap_city_description') }
  }, required = { 'origin', 'destination' } }
}

--- 调用高德路线规划接口
---@param args table 参数表
---@return any 处理结果
local function route_amap(args)
  local key = host_secret_get('amap_key')
  if key == '' then
    return json.encode({ ok = false, error = '尚未配置高德 Web 服务 Key' })
  end
  local origin = tostring(args.origin or '')
  local destination = tostring(args.destination or '')
  if origin == '' or destination == '' then
    return json.encode({ ok = false, error = '缺少起点或终点' })
  end
  local mode = tostring(args.mode or setting('default_mode', 'driving'))
  local city = tostring(args.city or setting('default_city', ''))
  local url = amap_endpoint(mode) .. '?key=' .. urlencode(key) ..
      '&origin=' .. urlencode(origin) .. '&destination=' .. urlencode(destination)
  if mode == 'transit' and city ~= '' then url = url .. '&city=' .. urlencode(city) end

  local raw = host_http(json.encode({ url = url, method = 'GET' }))
  local ok_env, env = pcall(json.decode, raw)
  if not ok_env or type(env) ~= 'table' or not env.ok then
    return json.encode({ ok = false, error = tostring(env and env.error or '网络请求失败') })
  end
  local ok_body, body = pcall(json.decode, env.body or '')
  if not ok_body or type(body) ~= 'table' then
    return json.encode({ ok = false, error = '高德返回内容无法解析' })
  end
  if tostring(body.status) ~= '1' then
    return json.encode({ ok = false, error = tostring(body.info or '高德请求失败') })
  end

  local distance, duration, steps = 0, 0, {}
  if mode == 'transit' then
    local transits = body.route and body.route.transits or {}
    local first = transits[1]
    if first then
      distance = num(first.distance)
      duration = num(first.duration)
      local segs = first.segments or {}
      for i = 1, math.min(#segs, 8) do
        local seg = segs[i]
        local bus = seg.bus and seg.bus.buslines or {}
        steps[#steps + 1] = bus[1] and tostring(bus[1].name or bus[1].buscode or '公交') or '步行'
      end
    end
  elseif mode == 'bicycling' then
    local path = body.data and body.data.paths and body.data.paths[1]
    if path then
      distance = num(path.distance)
      duration = num(path.duration)
    end
  else
    local path = body.route and body.route.paths and body.route.paths[1]
    if path then
      distance = num(path.distance)
      duration = num(path.duration)
      if enabled('detail', true) then
        local ss = path.steps or {}
        for i = 1, math.min(#ss, 8) do
          steps[#steps + 1] = tostring(ss[i].instruction or ss[i].road or '路段 ' .. i)
        end
      end
    end
  end

  if enabled('open_in_amap', false) then
    host_open_uri('amapuri://route/plan/?sourceApplication=com.rabbitc.hanbao' ..
      '&slat=0&slon=0&dname=' .. urlencode(destination))
  end

  return json.encode({
    ok = true,
    mode = mode,
    origin = origin,
    destination = destination,
    distance_km = math.floor(distance / 100) / 10,
    duration_min = math.floor(duration / 60),
    steps = steps,
  })
end

--- 按出行方式分发到高德路线接口
---@param args_json string 参数 JSON 字符串
---@return any 处理结果
local function dispatch_amap(args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then
    return json.encode({ ok = false, error = strings.get('invalid_json_error') })
  end
  return route_amap(args)
end

-- ---------- 工具 2：地铁路线规划 ----------
-- 长 city 参数描述与三套工具规格统一放在 string.lua，避免单行过长难维护。
local ROUTE_SPEC = {
  name = 'metro_route',
  when = '用户要查地铁线路怎么坐',
  description = strings.get('route_spec_description'),
  parameters = { type = 'object', properties = {
    from = { type = 'string', description = strings.get('route_from_description') },
    to = { type = 'string', description = strings.get('route_to_description') },
    city = { type = 'string', description = strings.get('route_city_description') },
    use_my_location = { type = 'boolean', description = strings.get('route_use_my_location_description') },
    depart_time = { type = 'string', description = strings.get('route_depart_time_description') },
    detail = { type = 'boolean', description = strings.get('route_detail_description') },
  }, required = { 'from', 'to' } },
}

--- 用地铁网络规划路线
---@param args_json string 参数 JSON 字符串
---@return any 处理结果
local function route_metro(args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then
    return json.encode({ ok = false, error = strings.get('invalid_json_error') })
  end
  local loc = location_snapshot()
  local city, city_err, auto = resolve_city(args, loc)
  if not city then
    return json.encode({ ok = false, city = '', city_auto = true, error = city_err })
  end
  local net = C.network(city)
  if not net then
    return json.encode({ ok = false, error = strings.get('city_unsupported_error',
      tostring(args.city or host_setting('city'))) })
  end
  local g = C.build_graph(net)
  local t = C.travel_time(args)

  local radius = C.number(host_setting('nearest_radius_m'), 3000)
  local nearest = nil
  if loc.has_location and C.number(loc.lat, 0) ~= 0 then
    nearest = C.nearest_station(g, C.number(loc.lat, 0), C.number(loc.lon, 0), radius)
  end
  if nearest and AMAP and host_setting('use_amap_address') == 'true' then
    local row = g.stations[nearest.name]
    if row then
      local address = AMAP.reverse(row[2], row[1], false)
      if address then
        nearest.address = address.address
        nearest.city = address.city
        nearest.district = address.district
        nearest.address_provider = address.provider or '高德'
        nearest.address_attribution = address.attribution or ''
      end
    end
  end

  local from_query = args.from
  if not from_query or from_query == '' then
    if host_setting('use_current_as_start') == 'true' then from_query = '@me' end
  end
  local start = resolve_station(g, from_query, nearest, args)
  local finish = resolve_station(g, args.to, nil, args)
  if not start or not finish then
    local missing = not start and (from_query or '起点') or (args.to or '终点')
    local hints = C.candidates(g, missing)
    local names = {}
    for i = 1, math.min(6, #hints) do names[i] = hints[i] end
    if not start and not nearest and (from_query == '@me' or from_query == '当前位置') then
      return json.encode({ ok = false, city = net.city,
        error = strings.get('gps_missing_error') })
    end
    return json.encode({ ok = false, city = net.city,
      error = strings.get('stations_hint_error', table.concat(names, '、')) })
  end

  if start == finish then
    return json.encode({ ok = true, city = net.city, from = start, to = finish,
      minutes = 0, transfers = 0, steps = {}, guide = strings.get('same_station_guide') })
  end

  local prefer = tostring(args.prefer or host_setting('prefer') or '时间最短')
  local path = R.find_path(g, start, finish, prefer, t)
  if not path then
    return json.encode({ ok = false, city = net.city, error = strings.get('unreachable_error') })
  end

  local stats = R.path_stats(g, path, t, C.node_parts(path[1]))
  local transfers = R.count_transfers(g, path)
  local detail = args.detail
  if detail == nil then detail = host_setting('detail') ~= 'false' end
  local steps, guide = {}, ''
  if detail then
    steps = R.get_steps(g, path)
    guide = R.format_guide(steps)
  end

  local minutes = math.max(1, math.floor(stats.total / 60 + 0.5))
  local walk = R.walking_hint(g, start, finish, minutes)
  if walk and guide ~= '' then guide = guide .. '；' .. walk.text end

  return json.encode({
    ok = true,
    city = net.city,
    city_auto = auto,
    from = start,
    to = finish,
    nearest_station = nearest,
    from_source = (from_query == '@me' or from_query == '当前位置' or
      args.use_my_location == true) and 'gps' or 'name',
    prefer = prefer,
    depart_time = t.time,
    minutes = minutes,
    transfers = transfers,
    distance_km = C.round(C.path_distance(g, path), 1),
    time_breakdown = {
      train_min = C.round(stats.train / 60, 1),
      transfer_walk_min = C.round(stats.transfer / 60, 1),
      wait_min = C.round(stats.wait / 60, 1),
      dwell_min = C.round(stats.stop / 60, 1),
      entry_min = C.round(stats.entry / 60, 1),
    },
    steps = steps,
    guide = guide,
    walk_hint = walk and walk.text or nil,
    data_note = strings.get('data_note'),
  })
end

-- ---------- 工具 3：地铁信息查询（纯文本，无链接） ----------
-- 规格与提示文案同读 string.lua，保证纯文本输出口径不夹带网页链接。
local INFO_SPEC = {
  name = 'metro_info',
  when = '用户要查地铁线路、站点或线网信息',
  description = strings.get('info_spec_description'),
  parameters = { type = 'object', properties = {
    city = { type = 'string', description = strings.get('info_city_description') },
    kind = { type = 'string', description = strings.get('info_kind_description'), enum = { 'auto', 'station', 'line', 'network' } },
    query = { type = 'string', description = strings.get('info_query_description') },
  }, required = {} },
}

--- 把星期位掩码格式化为文本
---@param days number 星期掩码
---@return any 处理结果
local function day_text(days)
  if not days or days == '' then return '每天' end
  local has_weekday = days:find('mon', 1, true) ~= nil
  local has_weekend = days:find('sat', 1, true) ~= nil
  if has_weekday and has_weekend then return '每天' end
  if has_weekend then return '周末' end
  if has_weekday then return '工作日' end
  return days
end

--- 把秒数格式化为可读的间隔文本
---@param seconds number 秒数
---@return any 处理结果
local function interval_text(seconds)
  local sec = C.number(seconds, 0)
  if sec <= 0 then return '' end
  if sec < 60 then return sec .. ' 秒' end
  return C.round(sec / 60, 1) .. ' 分钟'
end

--- 按名称或关键词查找线路 ID
---@param g table 图
---@param query string 查询内容
---@return any 查询结果，失败返回 nil
local function find_line_id(g, query)
  local q = tostring(query or '')
  if q == '' then return nil end
  if g.info[q] then return q end
  for id, inf in pairs(g.info) do
    if inf.name == q then return id end
  end
  local digits = q:match('(%d+)')
  if digits then
    for id, inf in pairs(g.info) do
      if tostring(inf.name):find(digits .. '号线', 1, true) then return id end
    end
  end
  for id, inf in pairs(g.info) do
    if tostring(inf.name):find(q, 1, true) then return id end
  end
  return nil
end

--- 查询线路详情
---@param g table 图
---@param line_id string 线路标识
---@return table|any 处理结果
-- 线路详情：结构化 + 自然语言摘要，字段全部来自紧凑数据，无链接。
local function line_detail(g, line_id)
  local inf = g.info[line_id] or {}
  local name = inf.name or line_id
  local terminals, max_stations = {}, 0
  for _, d in pairs(g.dirs) do
    if d.line == line_id then
      local st = d.stations or {}
      local first = st[1] and st[1][1] or '?'
      local last = st[#st] and st[#st][1] or '?'
      terminals[#terminals + 1] = first .. '—' .. last
      if #st > max_stations then max_stations = #st end
    end
  end
  table.sort(terminals)
  local headway, crowd = {}, {}
  for _, row in ipairs(g.headway) do
    if row[1] == line_id then
      headway[#headway + 1] = { from = row[2], to = row[3], days = day_text(row[4]),
        interval = interval_text(row[5]) }
    end
  end
  for _, row in ipairs(g.crowd) do
    local lid = tostring(row[1]):match('^([^|]+)')
    if lid == line_id then
      crowd[#crowd + 1] = { from = row[2], to = row[3], days = day_text(row[4]),
        factor = C.number(row[5], 1) }
    end
  end
  local open = inf.open or { '', '' }
  local parts = {}
  parts[#parts + 1] = name .. '（' .. line_id .. '）'
  if inf.formation and inf.formation ~= '' then parts[#parts + 1] = '编组 ' .. inf.formation end
  if C.number(inf.speed, 0) > 0 then parts[#parts + 1] = '最高时速 ' .. inf.speed .. ' km/h' end
  if C.number(inf.year, 0) > 0 then parts[#parts + 1] = inf.year .. ' 年开通' end
  if inf.op and inf.op ~= '' then parts[#parts + 1] = '由' .. inf.op .. '运营' end
  if open[1] and open[1] ~= '' then
    parts[#parts + 1] = '运营时间 ' .. open[1] .. '—' .. open[2]
  end
  if max_stations > 0 then parts[#parts + 1] = '共 ' .. max_stations .. ' 站' end
  if #terminals > 0 then parts[#parts + 1] = '交路：' .. table.concat(terminals, '；') end
  local text = table.concat(parts, '；') .. '。'
  if #headway > 0 then
    local seg = {}
    for _, h in ipairs(headway) do
      seg[#seg + 1] = h.days .. ' ' .. h.from .. '—' .. h.to .. ' 约 ' .. h.interval
    end
    text = text .. ' 发车间隔：' .. table.concat(seg, '；') .. '。'
  end
  if #crowd > 0 then
    local seg = {}
    for _, c in ipairs(crowd) do
      seg[#seg + 1] = c.days .. ' ' .. c.from .. '—' .. c.to .. ' 拥挤系数 ' .. C.round(c.factor, 2)
    end
    text = text .. ' 拥挤时段：' .. table.concat(seg, '；') .. '。'
  end
  return {
    id = line_id, name = name, formation = inf.formation or '', speed = C.number(inf.speed, 0),
    year = C.number(inf.year, 0), operator = inf.op or '', open = { open[1] or '', open[2] or '' },
    station_count = max_stations, terminals = terminals, headway = headway, crowd = crowd,
    text = text,
  }
end

--- 查询站点详情
---@param g table 图
---@param station string 站点
---@return table|any 处理结果
local function station_detail(g, station)
  local seen, lines = {}, {}
  for _, key in ipairs(g.stationLines[station] or {}) do
    local lid = C.dir_parts(key)
    if lid and not seen[lid] and g.info[lid] then
      seen[lid] = true
      lines[#lines + 1] = lid
    end
  end
  table.sort(lines)
  local brief = {}
  for _, lid in ipairs(lines) do
    local inf = g.info[lid]
    brief[#brief + 1] = inf.name .. '（' .. (inf.formation ~= '' and inf.formation .. ' 编组' or lid) .. '）'
  end
  local is_transfer = #lines > 1
  local text = station .. '：途经 ' .. (#brief > 0 and table.concat(brief, '、') or '未知线路')
  text = text .. (is_transfer and '，可换乘。' or '。')
  return {
    name = station, lines = lines, line_names = brief, transfer = is_transfer, text = text,
  }
end

--- 查询地铁线路或站点信息
---@param args_json string 参数 JSON 字符串
---@return any 处理结果
local function info(args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then
    return json.encode({ ok = false, error = strings.get('invalid_json_error') })
  end
  local loc = location_snapshot()
  local city, city_err = resolve_city(args, loc)
  if not city then
    return json.encode({ ok = false, city = '', city_auto = true, error = city_err })
  end
  local net = C.network(city)
  if not net then
    return json.encode({ ok = false, error = strings.get('city_unsupported_error',
      tostring(args.city or host_setting('city'))) })
  end
  local g = C.build_graph(net)
  local kind = tostring(args.kind or 'auto')
  local query = tostring(args.query or '')

  if kind == 'auto' then
    if query == '' then kind = 'network'
    elseif find_line_id(g, query) then kind = 'line'
    else kind = 'station' end
  end

  if kind == 'line' then
    local line_id = find_line_id(g, query)
    if not line_id then
      return json.encode({ ok = false, city = net.city, kind = 'line',
        error = strings.get('line_not_found_error', query) })
    end
    local detail = line_detail(g, line_id)
    detail.ok = true
    detail.city = net.city
    detail.kind = 'line'
    return json.encode(detail)
  end

  if kind == 'station' then
    if query == '' then
      return json.encode({ ok = false, city = net.city, kind = 'station',
        error = strings.get('station_name_required_error') })
    end
    local list = C.candidates(g, query)
    local station = nil
    for _, name in ipairs(list) do if name == query then station = name break end end
    station = station or list[1]
    if not station then
      return json.encode({ ok = false, city = net.city, kind = 'station',
        error = strings.get('station_not_found_error', query) })
    end
    local detail = station_detail(g, station)
    detail.ok = true
    detail.city = net.city
    detail.kind = 'station'
    return json.encode(detail)
  end

  -- network：整张线网概览（线路名 + 编组），不含链接。
  local ids = {}
  for id, _ in pairs(g.info) do ids[#ids + 1] = id end
  table.sort(ids)
  local brief = {}
  for _, id in ipairs(ids) do
    local inf = g.info[id]
    brief[#brief + 1] = inf.name .. '（' .. (inf.formation ~= '' and inf.formation .. ' 编组' or id) .. '）'
  end
  return json.encode({
    ok = true, city = net.city, kind = 'network', line_count = #ids,
    lines = brief,
    text = strings.get('network_overview_text', net.city, #ids, table.concat(brief, '、')),
  })
end

-- on_timer hook：定时触发时执行周期性任务
---@param timer_id string 定时器标识
---@return string 动作指令 JSON
-- 后台刷新：由 manifest 的 timer 触发。返回 PluginAction（空表即无操作）。
function on_timer(timer_id)
  if timer_id ~= 'weather' then return {} end

  local loc = location_snapshot()
  if not loc.has_location then return {} end
  local lat, lon = num_or_nil(loc.lat), num_or_nil(loc.lon)
  if not lat or not lon then return {} end

  local now = now_ms()
  local cached_at = num_or_nil(host_kv_get(KV_AT)) or 0
  local sample_lat = num_or_nil(host_kv_get(KV_LAT))
  local sample_lon = num_or_nil(host_kv_get(KV_LON))

  -- 位移和 TTL 都没到阈值：直接跳过，省一次网络请求。
  if sample_lat and sample_lon and cached_at > 0 then
    local moved = geo.haversine(lat, lon, sample_lat, sample_lon)
    if moved < MOVE_KM and (now - cached_at) < TTL_MS then
      return {}
    end
  end

  -- 用城市中心粗坐标查天气，不把精确 GPS 发给第三方。
  local resolved = geo.resolve(lat, lon)
  if not resolved.found then return {} end
  local snapshot = weather.fetch(resolved.city_lat, resolved.city_lon, resolved.city, now)
  if not snapshot then return {} end

  kv_set(KV_BLOCK, snapshot.block)
  kv_set(KV_CITY, snapshot.city)
  kv_set(KV_AT, now)
  kv_set(KV_LAT, lat)
  kv_set(KV_LON, lon)
  return {}
end

-- ---- 提示词注入：位置提示语从 string.lua 读取，{0} 代入描述文本 ----
--- on_prompt hook：按上下文决定注入的提示词片段
---@param ctx_json string 上下文 JSON 字符串
---@return string 含 inject_skill/fragment 的 JSON
function on_prompt(ctx_json)
  local parts = {}

  -- 位置：用缓存的 GPS 现算反查（纯计算，不联网）。
  local loc = location_snapshot()
  if loc.has_location then
    local lat, lon = num_or_nil(loc.lat), num_or_nil(loc.lon)
    if lat and lon then
      local resolved = geo.resolve(lat, lon)
      if resolved.found and resolved.description ~= '' then
        parts[#parts + 1] = strings.get('location_hint', resolved.description)
      end
    elseif text(loc.description) ~= '' then
      -- 没有 GPS 但有宿主给的城市描述（老缓存），退回用它。
      parts[#parts + 1] = strings.get('location_hint', loc.description)
    end
  end

  -- 天气：只读 on_timer 抓好的缓存块，TTL 内有效。
  local cached_at = num_or_nil(host_kv_get(KV_AT)) or 0
  local block = text(host_kv_get(KV_BLOCK))
  if block ~= '' and (now_ms() - cached_at) < TTL_MS then
    parts[#parts + 1] = block
  end

  if #parts == 0 then
    return json.encode({ inject_skill = false, fragment = '' })
  end
  return json.encode({ inject_skill = false, fragment = table.concat(parts, '\n') })
end

-- ---------- 画布协议：Tab 页直连动作 ----------
-- launch.tool 固定为 amap_route，动作由 action 字段区分；界面数据放 travel_state。
local CANVAS_ACTIONS = { panel = true, status = true, run = true, suggest = true, review = true, stop = true }
-- 站名补全候选上限，避免下拉列表过长遮挡界面。
local SUGGEST_LIMIT = 10

--- 读取画布要回显的设置；高德 Key 只回传是否已配置，密钥本身不出 Lua 栈
---@return table 设置快照
local function canvas_config()
  return {
    default_mode = setting('default_mode', 'driving'),
    default_city = setting('default_city', '北京'),
    city = setting('city', '自动'),
    prefer = setting('prefer', '时间最短'),
    depart_time = setting('depart_time', ''),
    has_amap_key = tostring(host_secret_get('amap_key') or '') ~= '',
  }
end

--- 画布信封：顶层 ok 恒为 true，界面状态放 travel_state
---@param state table 画布状态
---@param text string|nil 摘要文本
---@return string JSON
local function canvas_reply(state, text)
  return json.encode({
    ok = true,
    panel = { text = text or '', done = false, record = false },
    travel_state = state,
  })
end

--- 按站名与别名匹配可补全的站点，空查询给出按名称排序的前若干个
---@param net table 地铁网络数据
---@param query string 输入内容
---@return string[] 候选站名
local function station_matches(net, query)
  local q = tostring(query or ''):gsub('^%s+', ''):gsub('%s+$', '')
  local prefix, contains, alias = {}, {}, {}
  for name, row in pairs(net.stations or {}) do
    if q == '' then
      prefix[#prefix + 1] = name
    elseif name == q then
      -- 输入已是完整站名时不再重复提示自己。
    elseif name:sub(1, #q) == q then
      prefix[#prefix + 1] = name
    elseif name:find(q, 1, true) then
      contains[#contains + 1] = name
    else
      local hit = false
      if type(row) == 'table' and type(row[4]) == 'table' then
        for _, a in ipairs(row[4]) do
          if tostring(a):find(q, 1, true) then hit = true; break end
        end
      end
      if hit then alias[#alias + 1] = name end
    end
  end
  table.sort(prefix)
  table.sort(contains)
  table.sort(alias)
  local out = {}
  for _, list in ipairs({ prefix, contains, alias }) do
    for _, name in ipairs(list) do
      if #out < SUGGEST_LIMIT then out[#out + 1] = name end
    end
  end
  return out
end

--- 按线路名匹配可补全的线路
---@param net table 地铁网络数据
---@param query string 输入内容
---@return string[] 候选线路名
local function line_matches(net, query)
  local q = tostring(query or ''):gsub('^%s+', ''):gsub('%s+$', '')
  local names = {}
  for id, inf in pairs(net.info or {}) do
    names[#names + 1] = tostring(inf.name or id)
  end
  table.sort(names)
  local out, seen = {}, {}
  for _, name in ipairs(names) do
    local hit = q == '' or name:find(q, 1, true) ~= nil or
      (name:gsub('号线', '') == q)
    if hit and not seen[name] and #out < SUGGEST_LIMIT then
      seen[name] = true
      out[#out + 1] = name
    end
  end
  return out
end

--- 解析补全用的城市：优先参数里的城市，空串回落到插件设置
---@param args table 动作参数
---@param loc table 位置快照
---@return string|nil 城市键
---@return string|nil 错误说明
local function suggest_city(args, loc)
  local city_arg = args.city
  if city_arg == nil or tostring(city_arg) == '' then
    city_arg = host_setting('city')
  end
  local city, err = resolve_city({ city = city_arg }, loc)
  return city, err
end

--- 处理站名 / 线路名补全：返回候选列表与当前解析到的城市
---@param args table 动作参数
---@return string 画布信封 JSON
local function canvas_suggest(args)
  local echo = {
    field = tostring(args.field or ''),
    request_id = args.request_id or '',
    items = {},
  }
  local loc = location_snapshot()
  local city, city_err = suggest_city(args, loc)
  if not city then
    echo.error = city_err or '无法确定城市'
    return canvas_reply({ config = canvas_config(), suggest = echo }, '')
  end
  local net = C.network(city)
  if not net then
    local city_arg = args.city
    if city_arg == nil or tostring(city_arg) == '' then city_arg = host_setting('city') end
    echo.error = strings.get('city_unsupported_error', tostring(city_arg))
    return canvas_reply({ config = canvas_config(), suggest = echo }, '')
  end
  echo.city = city
  local kind = tostring(args.kind or 'station')
  local query = tostring(args.query or '')
  if kind == 'line' then
    echo.items = line_matches(net, query)
  elseif kind == 'auto' then
    echo.items = station_matches(net, query)
    if #echo.items < SUGGEST_LIMIT then
      local seen = {}
      for _, name in ipairs(echo.items) do seen[name] = true end
      for _, name in ipairs(line_matches(net, query)) do
        if #echo.items >= SUGGEST_LIMIT then break end
        if not seen[name] then
          seen[name] = true
          echo.items[#echo.items + 1] = name
        end
      end
    end
  else
    echo.items = station_matches(net, query)
  end
  return canvas_reply({ config = canvas_config(), suggest = echo }, '')
end

--- 处理画布提交的查询动作：按工具名调用原有工具实现
---@param args table 动作参数
---@return string 画布信封 JSON
local function canvas_run(args)
  local tool = tostring(args.tool or '')
  local params = type(args.params) == 'table' and args.params or {}
  local payload = json.encode(params)
  local raw
  if tool == 'amap_route' then
    raw = dispatch_amap(payload)
  elseif tool == 'metro_route' then
    raw = route_metro(payload)
  elseif tool == 'metro_info' then
    raw = info(payload)
  elseif tool == 'city_weather' then
    raw = city_weather.handle(payload)
  else
    local last = { tool = tool, ok = false, error = '不认识的功能：' .. tool }
    return canvas_reply({ config = canvas_config(), last = last }, '')
  end
  local ok, data = pcall(json.decode, raw)
  if not ok or type(data) ~= 'table' then
    data = { ok = false, error = '结果无法解析' }
  end
  local last
  if data.ok == true then
    last = { tool = tool, ok = true, data = data }
  else
    last = { tool = tool, ok = false, error = tostring(data.error or '查询失败') }
  end
  return canvas_reply({ config = canvas_config(), last = last }, '')
end

-- ---------- 入口：老单工具契约 + 多工具分发 ----------
--- 声明工具规格（老单工具契约，对应 amap_route）
---@return string 工具规格 JSON
function spec() return json.encode(AMAP_SPEC) end

--- 声明本插件提供的全部工具规格 JSON 数组（高德路线 / 地铁规划 / 地铁信息 / 城市天气）
---@return string 工具规格 JSON 数组
function specs() return json.encode({ AMAP_SPEC, ROUTE_SPEC, INFO_SPEC, json.decode(city_weather.spec()) }) end

--- 处理工具调用（老单工具契约，对应 amap_route）
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle(args_json) return dispatch_amap(args_json) end

--- 按工具名分发到对应处理函数
---@param name string 工具名
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle_tool(name, args_json)
  -- 画布直连：launch.tool 为 amap_route，动作由 action 字段区分，界面状态放 travel_state。
  local ok, args = pcall(json.decode, args_json or '{}')
  if ok and type(args) == 'table' and type(args.action) == 'string' and CANVAS_ACTIONS[args.action] then
    local action = args.action
    if action == 'review' then return json.encode({ ok = true, review = '' }) end
    if action == 'stop' then
      return json.encode({ ok = true, stopped = true, content = '已关闭出行服务面板。' })
    end
    if action == 'run' then return canvas_run(args) end
    if action == 'suggest' then return canvas_suggest(args) end
    return canvas_reply({ config = canvas_config() }, '')
  end
  if name == 'amap_route' then return dispatch_amap(args_json) end
  if name == 'metro_info' then return info(args_json) end
  if name == 'city_weather' then return city_weather.handle(args_json) end
  return route_metro(args_json)
end
