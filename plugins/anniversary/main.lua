-- 纪念日与待办：记录重要的日子，并为每个日子挂上要准备的事项。
-- 数据按插件持久化保存（host_kv_*），不跟某个角色会话绑定；普通聊天不会自动唤醒本插件。
-- 每次工具调用都回传完整清单给单文件 HTML 画布渲染，同时给一句话摘要。

local K_DATA = 'anniversary_data_v1'
local K_NOTIFIED = 'anniversary_notified_date_v1'
local MAX_ITEMS = 200
local MAX_TITLE = 60
local MAX_NOTE = 240

-- 转字符串并去掉首尾空白；nil 视为空串。
local function trim(s)
  return (tostring(s or ''):gsub('^%s+', ''):gsub('%s+$', ''))
end

-- 去空白后截断到 limit 个字符，用于标题与备注入库。
local function clamp_text(s, limit)
  local t = trim(s)
  if #t > limit then t = t:sub(1, limit) end
  return t
end

-- 宽松布尔解析：接受 true/false 与 1/0、yes/no 字符串，无法识别时用 default。
local function parse_bool(v, default)
  if v == nil then return default end
  if type(v) == 'boolean' then return v end
  local s = tostring(v):lower()
  if s == 'true' or s == '1' or s == 'yes' then return true end
  if s == 'false' or s == '0' or s == 'no' then return false end
  return default
end

-- 公历日期转连续天数，避开本地时区差异；仅做整数运算。
local function days_from_civil(y, m, d)
  y = y - (m <= 2 and 1 or 0)
  local era = math.floor(y / 400)
  local yoe = y - era * 400
  local doy = math.floor((153 * (m + (m > 2 and -3 or 9)) + 2) / 5) + d - 1
  local doe = yoe * 365 + math.floor(yoe / 4) - math.floor(yoe / 100) + doy
  return era * 146097 + doe - 719468
end

-- 判断公历年份是否闰年。
local function is_leap(y)
  return (y % 4 == 0 and y % 100 ~= 0) or y % 400 == 0
end

-- 返回 y 年 m 月的天数，非法月份返回 0。
local function days_in_month(y, m)
  local t = { 31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31 }
  if m == 2 and is_leap(y) then return 29 end
  return t[m] or 0
end

-- Android 本地日期常见 2025/12/18 写法，统一接受 - 与 /，入库仍规范成 YYYY-MM-DD。
local function valid_date(s)
  local y, m, d = tostring(s or ''):match('^(%d%d%d%d)[%-/](%d%d)[%-/](%d%d)$')
  if not y then return nil end
  y, m, d = tonumber(y), tonumber(m), tonumber(d)
  if y < 1900 or y > 2199 or m < 1 or m > 12 then return nil end
  if d < 1 or d > days_in_month(y, m) then return nil end
  return y, m, d
end

-- 读取宿主本地日期，返回年月日与对应的连续天数。
local function today_ordinal()
  local y, m, d = valid_date(host_today())
  if not y then y, m, d = 2026, 1, 1 end
  return y, m, d, days_from_civil(y, m, d)
end

--  yearly=true 时求下一次纪念日（含今天）；2 月 29 日在平年落到 2 月 28 日。
local function next_occurrence(y, m, d, today, cur_y)
  local target_y = cur_y
  while target_y <= cur_y + 1 do
    local dm = days_in_month(target_y, m)
    local day = math.min(d, dm)
    local ord = days_from_civil(target_y, m, day)
    if ord >= today then
      return ord - today, target_y - y
    end
    target_y = target_y + 1
  end
  return days_from_civil(cur_y + 1, m, math.min(d, days_in_month(cur_y + 1, m))) - today, cur_y + 1 - y
end

-- 空清单结构；seq 用于生成不重复的条目 id。
local function empty_data()
  return { anniversaries = {}, todos = {}, seq = 1 }
end

-- 读取并解析持久化数据，缺失或损坏时回退为空清单。
local function load_data()
  local raw = host_kv_get(K_DATA)
  if type(raw) ~= 'string' or raw == '' then return empty_data() end
  local ok, parsed = pcall(json.decode, raw)
  if not ok or type(parsed) ~= 'table' then return empty_data() end
  local d = empty_data()
  if type(parsed.anniversaries) == 'table' then d.anniversaries = parsed.anniversaries end
  if type(parsed.todos) == 'table' then d.todos = parsed.todos end
  d.seq = tonumber(parsed.seq) or (#d.anniversaries + #d.todos + 1)
  return d
end

-- 把清单序列化后写回宿主持久化存储。
local function save_data(d)
  host_kv_set(K_DATA, json.encode(d))
end

-- 用前缀、毫秒时间戳与自增序号生成条目 id。
local function new_id(d, prefix)
  local id
  repeat
    id = prefix .. '-' .. tostring(host_millis()) .. '-' .. tostring(d.seq)
    d.seq = d.seq + 1
  until id ~= nil
  return id
end

-- 按 id 在列表中查找，返回下标与元素；未找到返回 nil。
local function find_by_id(list, id)
  if type(list) ~= 'table' or not id then return nil end
  for i, item in ipairs(list) do
    if type(item) == 'table' and item.id == id then return i, item end
  end
  return nil
end

-- 读取提醒提前天数设置，限制在 0~365，默认 7 天。
local function remind_days()
  local n = tonumber(host_setting('remind_days'))
  if not n or n < 0 then return 7 end
  if n > 365 then return 365 end
  return math.floor(n)
end

-- 汇总纪念日与待办为画布状态，计算剩余天数、年份与摘要。
local function build_state(d)
  local cy, cm, cd, today = today_ordinal()
  local window = remind_days()
  local items = {}
  local approaching = 0

  for _, a in ipairs(d.anniversaries) do
    if type(a) == 'table' then
      local y, m, day = valid_date(a.date)
      if y then
        local left, years
        if parse_bool(a.repeat_yearly, true) then
          left, years = next_occurrence(y, m, day, today, cy)
          if left >= 0 and left <= window then approaching = approaching + 1 end
        else
          left = days_from_civil(y, m, day) - today
          years = cy - y
          if left >= 0 and left <= window then approaching = approaching + 1 end
        end
        items[#items + 1] = {
          id = a.id,
          title = a.title or '',
          date = a.date,
          repeat_yearly = parse_bool(a.repeat_yearly, true),
          note = a.note or '',
          days_left = left,
          years = years,
        }
      end
    end
  end
  table.sort(items, function(a, b)
    if a.days_left ~= b.days_left then return a.days_left < b.days_left end
    return tostring(a.title) < tostring(b.title)
  end)

  local todos = {}
  local pending = 0
  for _, t in ipairs(d.todos) do
    if type(t) == 'table' then
      local done = parse_bool(t.done, false)
      if not done then pending = pending + 1 end
      local left = nil
      if valid_date(t.due) then
        local y, m, day = valid_date(t.due)
        left = days_from_civil(y, m, day) - today
      end
      todos[#todos + 1] = {
        id = t.id,
        title = t.title or '',
        due = t.due or '',
        anniversary_id = t.anniversary_id or '',
        note = t.note or '',
        done = done,
        days_left = left,
      }
    end
  end
  table.sort(todos, function(a, b)
    if a.done ~= b.done then return not a.done end
    local x, y = a.days_left, b.days_left
    if x == nil then x = 999999 end
    if y == nil then y = 999999 end
    return x < y
  end)

  local summary = string.format('%d 个纪念日、%d 个待办未完成。', #items, pending)
  if approaching > 0 then
    summary = summary .. string.format('近期有 %d 个日子临近。', approaching)
  end
  return {
    today = string.format('%04d-%02d-%02d', cy, cm, cd),
    remind_days = window,
    anniversaries = items,
    todos = todos,
    summary = summary,
    pending_todos = pending,
  }
end

-- 组装工具返回信封：文本结果、面板数据与完整清单状态。
local function reply(d, notice)
  local state = build_state(d)
  if notice and notice ~= '' then
    state.notice = notice
  end
  local text = state.summary
  if state.notice and state.notice ~= '' then
    text = state.notice .. ' ' .. text
  end
  return json.encode({
    ok = true,
    content = text,
    direct_reply = { text = text },
    panel = {
      text = text,
      done = false,
      record = false,
    },
    anniversary_state = state,
  })
end

-- 读取系统提醒开关，只有显式关闭值才视为关闭。
local function notify_enabled()
  local v = tostring(host_setting('notify_enabled') or 'true'):lower()
  return v ~= 'false' and v ~= '0' and v ~= 'no'
end

-- 生成系统提醒正文：临近纪念日 + 到期或已逾期的未完成待办。
local function reminder_body(state)
  local lines = {}
  for _, a in ipairs(state.anniversaries) do
    if a.days_left >= 0 and a.days_left <= state.remind_days then
      local when = a.days_left == 0 and '就是今天' or ('还有 ' .. tostring(a.days_left) .. ' 天')
      lines[#lines + 1] = a.title .. '：' .. when
    end
    if #lines >= 3 then break end
  end
  for _, t in ipairs(state.todos) do
    if not t.done and (t.days_left == nil or t.days_left <= state.remind_days) then
      local when = t.due == '' and '待安排' or (t.days_left < 0 and '已逾期' or (t.days_left == 0 and '今天到期' or (t.due .. ' 到期')))
      lines[#lines + 1] = '待办：' .. t.title .. '（' .. when .. '）'
    end
    if #lines >= 6 then break end
  end
  return table.concat(lines, '\n')
end

-- 调用宿主通知能力发送系统提醒，返回是否发送成功。
local function send_notify(title, body)
  if type(host_notify) ~= 'function' then return false end
  local ok, result = pcall(host_notify, json.encode({ title = title, message = body }))
  return ok and result == true
end

--- on_timer hook：每日受控检查，命中临近日子时发一条系统提醒。
---@param timer_id string 定时器标识
---@return string 动作指令 JSON
function on_timer(timer_id)
  if timer_id ~= 'anniversary_daily' or not notify_enabled() then return '{}' end
  local cy, cm, cd = today_ordinal()
  local today = string.format('%04d-%02d-%02d', cy, cm, cd)
  if host_kv_get(K_NOTIFIED) == today then return '{}' end
  local state = build_state(load_data())
  local body = reminder_body(state)
  if body == '' then return '{}' end
  host_kv_set(K_NOTIFIED, today)
  return json.encode({ action = 'notify', title = strings.get('notify_title'), message = body })
end

-- 统一的失败返回信封。
local function fail(msg)
  return json.encode({ ok = false, error = msg })
end

--- 声明工具规格
---@return string 工具规格 JSON
function spec()
  return json.encode({
    name = 'anniversary',
    brief = strings.get('spec_brief'),
    description = strings.get('spec_desc'),
    parameters = { type = 'object', properties = {
      action = { type = 'string', description = strings.get('action_desc'), enum = {
        'panel', 'anniversary_add', 'anniversary_delete',
        'todo_add', 'todo_done', 'todo_delete', 'notify_now', 'status',
      } },
      id = { type = 'string', description = '要操作条目的 id' },
      title = { type = 'string', description = '纪念日名称或待办内容' },
      date = { type = 'string', description = '日期，格式 YYYY-MM-DD' },
      due = { type = 'string', description = '待办截止日期，格式 YYYY-MM-DD，可留空' },
      repeat_yearly = { type = 'boolean', description = '纪念日是否每年重复，默认 true' },
      anniversary_id = { type = 'string', description = '待办关联的纪念日 id，可留空' },
      note = { type = 'string', description = '备注，可留空' },
      done = { type = 'boolean', description = '待办是否完成，todo_done 默认 true' },
    }, required = { 'action' } },
  })
end

--- 按工具名分发到对应处理函数
---@param name string 名称
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle_tool(name, args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then return fail('参数不是合法 JSON') end
  local action = tostring(args.action or 'panel')
  local d = load_data()

  if action == 'panel' or action == 'status' then
    return reply(d)
  end

  -- 画布退出时宿主会固定调用 review / stop；这里不做任何清理，保留清单。
  if action == 'review' then
    return json.encode({ ok = true, review = '' })
  end
  if action == 'stop' then
    return json.encode({ ok = true, stopped = true, content = '已关闭纪念日面板，清单已保留。' })
  end

  if action == 'anniversary_add' then
    local title = clamp_text(args.title, MAX_TITLE)
    if title == '' then return reply(d, '请填写纪念日名称。') end
    local y, m, day = valid_date(args.date)
    if not y then return reply(d, '日期要用 2026-05-20 或 2026/05/20 这样的格式。') end
    if #d.anniversaries >= MAX_ITEMS then return reply(d, '纪念日太多啦，先删掉一些再添加。') end
    d.anniversaries[#d.anniversaries + 1] = {
      id = new_id(d, 'a'),
      title = title,
      date = string.format('%04d-%02d-%02d', y, m, day),
      repeat_yearly = parse_bool(args.repeat_yearly, true),
      note = clamp_text(args.note, MAX_NOTE),
    }
    save_data(d)
    return reply(d)
  end

  if action == 'anniversary_delete' then
    local idx = find_by_id(d.anniversaries, args.id)
    if not idx then return reply(d, '没有找到这个纪念日，可能已经删除。') end
    table.remove(d.anniversaries, idx)
    -- 关联待办保留，只解除关联，避免误删用户写下的事项。
    for _, t in ipairs(d.todos) do
      if type(t) == 'table' and t.anniversary_id == args.id then t.anniversary_id = '' end
    end
    save_data(d)
    return reply(d)
  end

  if action == 'todo_add' then
    local title = clamp_text(args.title, MAX_TITLE)
    if title == '' then return reply(d, '请填写待办内容。') end
    local due = ''
    if args.due ~= nil and tostring(args.due) ~= '' then
      local y, m, day = valid_date(args.due)
      if not y then return reply(d, '截止日期要用 2026-05-20 或 2026/05/20 这样的格式，或留空。') end
      due = string.format('%04d-%02d-%02d', y, m, day)
    end
    local ann_id = ''
    if args.anniversary_id ~= nil and tostring(args.anniversary_id) ~= '' then
      local _, linked = find_by_id(d.anniversaries, tostring(args.anniversary_id))
      if linked then ann_id = linked.id end
    end
    if #d.todos >= MAX_ITEMS then return reply(d, '待办太多啦，先完成或删掉一些再添加。') end
    d.todos[#d.todos + 1] = {
      id = new_id(d, 't'),
      title = title,
      due = due,
      anniversary_id = ann_id,
      note = clamp_text(args.note, MAX_NOTE),
      done = false,
    }
    save_data(d)
    return reply(d)
  end

  if action == 'todo_done' then
    local _, item = find_by_id(d.todos, args.id)
    if not item then return reply(d, '没有找到这个待办，可能已经删除。') end
    item.done = parse_bool(args.done, true)
    save_data(d)
    return reply(d)
  end

  if action == 'todo_delete' then
    local idx = find_by_id(d.todos, args.id)
    if not idx then return reply(d, '没有找到这个待办，可能已经删除。') end
    table.remove(d.todos, idx)
    save_data(d)
    return reply(d)
  end

  if action == 'notify_now' then
    if not notify_enabled() then
      return reply(d, '系统提醒已关闭，可在插件设置页开启。')
    end
    local body = reminder_body(build_state(d))
    if body == '' then return reply(d, '近期没有需要提醒的纪念日或待办。') end
    local sent = send_notify(strings.get('notify_title'), body)
    local notice = sent and '系统提醒已发送。' or '系统提醒未发出，请先在设置页允许本应用发送通知。'
    local cy, cm, cd = today_ordinal()
    if sent then host_kv_set(K_NOTIFIED, string.format('%04d-%02d-%02d', cy, cm, cd)) end
    return reply(d, notice)
  end

  return fail('不认识的操作：' .. action)
end
