-- 围棋对弈：19 路标准棋盘。提子 / 禁自杀 / 简单劫，终局中国数子法（贴目 6.5）。
-- 棋局状态存进 host_chat_*（按会话隔离），每个角色 / 会话各下一盘、互不串。
-- 每次调用返回结构化棋盘状态（board_state），由 HTML 画布渲染；终局后可标记死子重新结算。
-- 规则与应手分别拆到 modules/rules.lua（纯规则）与 modules/heuristic.lua（本地离线应手）。
-- 普通聊天不注册 / 不注入任何钩子：对局只在聊天加号面板的专有画布页进行；
-- 对话里本工具只暴露 action=review 读取完整棋谱做总结，不再由 AI 开局、落子或收尾。
-- 画布棋盘上方展示对局状态指标：手数、当前行棋方、双方提子数、贴目、虚着次数与死子数。

local R = require('modules.rules')
local heuristic = require('modules.heuristic')

local N = R.N
local CELLS = R.CELLS
local EMPTY, BLACK, WHITE, PASS = R.EMPTY, R.BLACK, R.WHITE, R.PASS
local STATE_KEY = 'go.state'
local TALLY_KEY = 'go.tally'

--- 读取插件设置，空值回落到默认值
---@param key string 键名
---@param fallback any 缺省值
---@return string 设置值或默认值
local function setting(key, fallback)
  local v = type(host_setting) == 'function' and host_setting(key) or ''
  if v == nil or v == '' then return fallback end
  return tostring(v)
end

--- 返回相反颜色或方向
---@param c number 列号
---@return string|number 相反颜色或方向
local function opposite(c) return R.opposite(c) end

-- 列字母：A~T 跳过 I（围棋记谱惯例，避免和 1 混）。行 1~19。
local COLS = 'ABCDEFGHJKLMNOPQRST'
--- 列索引转字母
---@param c number 列号
---@return any 处理结果
local function col_letter(c) return COLS:sub(c + 1, c + 1) end
--- 把列字母转索引
---@param s string 字符串
---@return any 处理结果
local function parse_col(s)
  s = tostring(s or ''):upper()
  local i = COLS:find(s, 1, true)
  if i then return i - 1 end
  if s:match('^%d+$') then
    local n = tonumber(s)
    if n and n >= 1 and n <= 19 then return n - 1 end
  end
  return nil
end
--- 把棋子代码转换为名称
---@param c number 列号
---@return any 处理结果
local function stone_name(c) return c == BLACK and '黑棋' or '白棋' end

--- 把 HTML 画布点击的行列号（0-based）转换为线性格号（1..361）
---@param row number 行（0~18）
---@param col number 列（0~18）
---@return number|nil 线性格号，越界返回 nil
-- 几何渲染全在 HTML 画布里；宿主只把行列号交给规则层。
local function tap_to_pos(row, col)
  if type(row) ~= 'number' or type(col) ~= 'number' then return nil end
  if not R.inboard(row, col) then return nil end
  return R.idx(row, col)
end

-- ---------- AI 选点（本地离线固定档位）----------

--- 调用本地固定档位选点，并避开劫争禁止点
---@param board table 棋盘
---@param side number 行棋方
---@param seed number 兼容旧接口的种子
---@param ko_point number 劫争禁止点（0 表示无劫）
---@return number 落点或 PASS
local function ai_move(board, side, seed, ko_point)
  return heuristic.choose(board, side, nil, seed, ko_point)
end

--- 读取对弈设置（执棋方 / 复盘开关）
---@return boolean 复盘开关, number 玩家执棋
local function ai_settings()
  local review = setting('review_enabled', 'true') ~= 'false'
  local player_side = setting('player_side', 'black') == 'white' and WHITE or BLACK
  return review, player_side
end

-- ---------- 状态存取 ----------

--- 从缓存加载对局状态
---@return table 对局状态
local function load_state()
  local raw = type(host_chat_get) == 'function' and host_chat_get(STATE_KEY) or ''
  if raw == '' then return nil end
  local ok, st = pcall(json.decode, raw)
  if not ok or type(st) ~= 'table' or type(st.board) ~= 'table' or #st.board ~= CELLS then return nil end
  if type(st.dead) ~= 'table' then st.dead = {} end
  if type(st.moves) ~= 'table' then st.moves = {} end
  -- 旧存档没有提子计数时按 0 起算，避免升级后读到 nil 报错
  st.cap_black = tonumber(st.cap_black) or 0
  st.cap_white = tonumber(st.cap_white) or 0
  return st
end

--- 把对局状态写入缓存
---@param st table 对局状态
---@return nil 无返回值
local function save_state(st)
  if type(host_chat_set) == 'function' then host_chat_set(STATE_KEY, json.encode(st)) end
end

-- ---------- 本会话累计战绩 ----------
-- 为什么单独存 host_chat_*：一局棋的 go.state 在 stop 时清空，累计胜负要跨局保留，
-- 退出画布时随 review 告诉 AI 谁赢的比较多；只存当前会话，按会话隔离。

--- 读取累计战绩（ai 为 AI 赢、user 为玩家赢、draw 为和棋）
---@return table 战绩表
local function load_tally()
  local raw = type(host_chat_get) == 'function' and host_chat_get(TALLY_KEY) or ''
  local ok, t = pcall(json.decode, raw)
  if ok and type(t) == 'table' then
    return { ai = tonumber(t.ai) or 0, user = tonumber(t.user) or 0, draw = tonumber(t.draw) or 0 }
  end
  return { ai = 0, user = 0, draw = 0 }
end

--- 记一次胜负到累计战绩
---@param kind string ai / user / draw
---@return nil 无返回值
local function bump_tally(kind)
  local t = load_tally()
  t[kind] = (t[kind] or 0) + 1
  if type(host_chat_set) == 'function' then host_chat_set(TALLY_KEY, json.encode(t)) end
end

--- 生成给 AI 看的累计战绩一句话；还没有分出过胜负时返回空串
---@return string 战绩文本
local function tally_text()
  local t = load_tally()
  if t.ai + t.user + t.draw == 0 then return '' end
  local leader = '双方打平'
  if t.ai > t.user then leader = '我赢的比较多'
  elseif t.user > t.ai then leader = '用户赢的比较多' end
  return strings.get('tally_text', t.ai, t.user, t.draw, leader)
end

--- 组合退出时给 AI 的复盘材料：能复盘就附上棋谱并追加累计战绩，不能复盘只回累计战绩
---@param base string 棋谱与复盘要求，空串表示不做棋谱总结
---@return table 含 review 与可选 review_input 的返回表
local function review_payload(base)
  local tally = tally_text()
  if tally == '' then return { ok = true, review = base } end
  if base ~= '' then
    return { ok = true, review = base .. '\n\n' .. tally .. strings.get('tally_join_guide') }
  end
  return {
    ok = true,
    review = tally .. strings.get('tally_only_guide'),
    review_input = strings.get('tally_input'),
  }
end

--- 判断是否记录了上一手
---@param st table 对局状态
---@return boolean 判断结果
local function has_last(st) return type(st.last) == 'number' and st.last >= 1 end

--- 按已有着法数推算轮到哪一方：黑始终先行，虚着也计入轮次，所以只看手数奇偶。
---@param st table 对局状态
---@return number 当前行棋方（BLACK 或 WHITE）
local function turn_color(st)
  local n = type(st.moves) == 'table' and #st.moves or 0
  return (n % 2 == 0) and BLACK or WHITE
end

--- 统计已标记的死子数量（只数值为 true 的键，供画布指标展示）。
---@param dead table 以字符串格号为键的死子表
---@return number 死亡棋子数
local function dead_count(dead)
  local n = 0
  for _, v in pairs(dead or {}) do if v then n = n + 1 end end
  return n
end
--- 返回上一手的标记文本
---@param st table 对局状态
---@return any 处理结果
--- 把得分明细格式化为文本
---@param rs table 结果列表
---@return any 处理结果
-- 数子结果文本
local function score_text(rs)
  if not rs then return '' end
  if rs.winner == 0 then return '和棋' end
  return stone_name(rs.winner) .. '胜 ' .. rs.margin .. ' 目'
end

-- ---- 复盘材料（长文案读 string.lua） ----
-- 为什么迁移：复盘要求与结果句很长，且与工具规格一样需要逐字稳定，统一由 string.lua 维护；
-- 边界：strings.get 的 key 缺失时返回空串，因此只在本插件 string.lua 已随包发布时调用。

--- 把对局记录格式化为文本
---@param st table 对局状态
---@return any 处理结果
local function record_text(st)
  local moves = st.moves
  if type(moves) ~= 'table' or #moves == 0 then return '' end
  local parts = {}
  local side = st.player_side
  -- 逐手摘要走 record_move 模板（{0}=着法，{1}=手数），只在存在有效着法时追加。
  for i, p in ipairs(moves) do
    local label = (side == st.player_side) and '玩家' or 'AI'
    local move_label
    if p == PASS then
      move_label = label .. '虚着'
    elseif type(p) == 'number' then
      local r, c = R.rc(p)
      move_label = label .. ' ' .. col_letter(c) .. (r + 1)
    end
    if move_label then
      parts[#parts+1] = strings.get('record_move', move_label, i)
    end
    side = opposite(side)
  end
  -- record_head 用 {1} 取 AI 执棋、{0} 取玩家执棋，保持绝对角色称呼，避免 AI 把胜负说反。
  local ai_color = (st.ai_side == BLACK) and '黑' or '白'
  local player_color = (st.player_side == BLACK) and '黑' or '白'
  local head = strings.get('record_head', player_color, ai_color)
  local result
  if not st.result then result = strings.get('result_unfinished')
  elseif st.result.winner == 0 then result = strings.get('result_draw')
  else
    local who = (st.result.winner == st.ai_side) and 'AI（你自己）' or '玩家'
    result = strings.get('result_win', who, stone_name(st.result.winner), score_text(st.result))
  end
  -- review_guide 与棋谱一起回传宿主，禁止 AI 在点评里报坐标。
  return head .. table.concat(parts, '；') .. result .. strings.get('review_guide')
end

--- 返回获胜方对应的分值
---@param st table 对局状态
---@return any 处理结果
local function winner_value(st)
  if not st.result then return '' end
  if st.result.winner == 0 then return 'draw' end
  return st.result.winner
end

--- 按对局结果生成回复
---@param st table 对局状态
---@param extra string|table 附加内容
---@return any 处理结果
-- 把一次调用的结果打包：结构化棋盘状态交给 HTML 画布渲染，text 说清棋况
local function reply(st, extra)
  local winner = winner_value(st)
  local text
  if st.result then
    text = '本局结束，' .. score_text(st.result) .. '。' .. (extra or '')
  elseif st.passes == 1 then
    text = '对方选择虚着，轮到你。若你也虚着，本局即终局结算。' .. (extra or '')
  else
    text = (extra or '') .. '轮到你落子。'
  end
  local content
  if st.result then content = '围棋对局结束，' .. score_text(st.result) .. '。'
  elseif st.passes == 1 then content = '围棋进行中，对方虚着，等待你应对。'
  else content = '围棋进行中。' end

  return json.encode({
    ok = true,
    content = content,
    direct_reply = { text = text },
    winner = winner,
    last = has_last(st) and st.last or 0,
    passes = st.passes or 0,
    result = st.result or json.null,
    panel = {
      text = text,
      done = st.result ~= nil,
      record = false,
    },
    board_state = {
      game = 'go',
      board = st.board,
      size = N,
      player_side = st.player_side,
      winner = winner,
      over = st.result ~= nil,
      last = has_last(st) and st.last or 0,
      dead = st.dead,
      -- 对局状态指标：画布棋盘上方直接展示，口径与规则模块一致
      move_count = #(st.moves or {}),
      turn = st.result and 0 or turn_color(st),
      captures = { black = st.cap_black or 0, white = st.cap_white or 0 },
      komi = R.KOMI,
      passes = st.passes or 0,
      dead_count = dead_count(st.dead),
      result = st.result or json.null,
    },
  })
end

-- ---------- 落子 / 终局 ----------

--- 判断 AI 是否应当停一手
---@param board table 棋盘
---@param side string 行棋方
--- 把 JSON 字符串键的死子表转成规则模块用的数字格号集合
---@param dead table 以字符串格号为键的死子表
---@return table 数字格号集合
local function dead_positions(dead)
  local out = {}
  for k in pairs(dead or {}) do
    local n = tonumber(k)
    if n then out[n] = true end
  end
  return out
end

---@param dead any 死子集合
---@return any 处理结果
-- AI 虚着判定：对方刚虚着且自己领先时接受终局（同 TS session.shouldAiPass）
local function ai_should_pass(board, side, dead)
  local sc = R.score_board(board, dead_positions(dead))
  local lead = (side == BLACK) and (sc.black - sc.white) or (sc.white - sc.black)
  return lead > 0
end

--- 结束对局并返回结果
---@param st table 对局状态
---@return nil 无返回值
local function finish(st)
  st.result = R.score_board(st.board, dead_positions(st.dead))
  -- 每局只在第一次分出结果时记一次战绩；标记死子重算不会重复计数
  if st.result and not st.counted then
    st.counted = true
    if st.result.winner == 0 then bump_tally('draw')
    elseif st.result.winner == st.player_side then bump_tally('user')
    else bump_tally('ai') end
  end
end

--- 生成 AI 的回复着法
---@param st table 对局状态
---@return any 处理结果
-- 玩家落子或虚着后，AI 应手
local function ai_reply(st)
  if st.result then return end
  if st.passes == 1 and ai_should_pass(st.board, st.ai_side, st.dead) then
    -- AI 接受终局：也虚着
    st.passes = 2
    st.last = 0; st.last_color = EMPTY
    st.moves[#st.moves + 1] = PASS
    finish(st)
    return
  end
  local pos = ai_move(st.board, st.ai_side, 0, st.ko)
  if pos == PASS then
    st.passes = (st.passes or 0) + 1
    st.last = 0; st.last_color = EMPTY
    st.moves[#st.moves + 1] = PASS
    if st.passes >= 2 then finish(st) end
    return
  end
  local res = R.play_move(st.board, pos, st.ai_side)
  if not res then return end
  st.board = res.board
  st.ko = res.ko_point
  st.last = pos; st.last_color = st.ai_side
  st.moves[#st.moves + 1] = pos
  st.passes = 0
  st.dead = {}
  -- 提子数按提子方累计：black 记黑棋提掉的白子，white 记白棋提掉的黑子
  local captured = #(res.captured or {})
  if captured > 0 then
    if st.ai_side == BLACK then st.cap_black = (st.cap_black or 0) + captured
    else st.cap_white = (st.cap_white or 0) + captured end
  end
end

-- ---------- 入口（无对话钩子，仅工具调用）----------

--- 声明工具规格（长描述读 string.lua；对话里只开放 review 做棋谱总结，
--- 对局从聊天加号面板的专有画布页进行，画布直连不受此枚举限制）
---@return string 工具规格 JSON
function spec()
  return json.encode({
    name = 'go',
    brief = '围棋棋谱总结，只读取完整棋谱供复盘点评',
    description = strings.get('spec_desc'),
    parameters = { type = 'object', properties = {
      action = { type = 'string', description = strings.get('action_desc'), enum = {'review'} }
    }, required = {'action'} }
  })
end

--- 按工具名分发到对应处理函数
---@param name string 名称
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle_tool(name, args_json)
  local ok, args = pcall(json.decode, args_json or '{}')
  if not ok or type(args) ~= 'table' then
    return json.encode({ ok = false, error = '参数不是合法 JSON' })
  end

  local action = tostring(args.action or 'status')
  local st = load_state()

  if action == 'stop' then
    host_chat_set(STATE_KEY, '')
    return json.encode({
      ok = true,
      stopped = true,
      content = st and '围棋已结束。' or '当前没有进行中的围棋对局，已保持未开局状态。',
      direct_reply = { text = '这盘围棋结束啦，想再来随时说。' },
    })
  end

  if action == 'new' then
    local review, player_side = ai_settings()
    if args.side == 'white' and setting('player_side', '') == '' then player_side = WHITE end
    if args.side == 'black' and setting('player_side', '') == '' then player_side = BLACK end
    st = {
      board = R.empty_board(),
      moves = {},
      player_side = player_side,
      ai_side = opposite(player_side),
      review_enabled = review,
      turn = BLACK,  -- 围棋黑先
      ko = 0,
      passes = 0,
      last = 0,
      last_color = EMPTY,
      dead = {},
      result = nil,
      cap_black = 0,
      cap_white = 0,
    }
    -- 玩家执白时 AI（黑）先手落一子，保证黑始终先行、轮次与棋色对应
    if player_side == WHITE then ai_reply(st) end
    save_state(st)
    local extra = '新开一盘，你执' .. (player_side == BLACK and '黑（先手）' or '白（后手）') .. '。'
    return reply(st, extra)
  end

  if not st then
    return json.encode({ ok = false, error = '还没有棋局。对局只能在聊天加号面板打开围棋画布页进行，对话里本工具只用 review 总结棋谱。' })
  end

  -- HTML 画布点击落子：row/col 是 0-based 行列号，走 tap_to_pos 换算格点
  if action == 'tap' then
    local p = tap_to_pos(tonumber(args.row), tonumber(args.col))
    if not p then
      return json.encode({ ok = false, error = '落子位置无效，请点棋盘交叉点。' })
    end
    if st.result then
      -- 终局后点棋盘 = 标记 / 取消死子
      return handle_tool('go', json.encode({ action = 'dead', row = math.floor((p-1)/19) + 1, col = col_letter((p-1) % 19) }))
    end
    local r, c = R.rc(p)
    return handle_tool('go', json.encode({ action = 'move', row = r + 1, col = col_letter(c) }))
  end

  -- 复盘：设置 review_enabled=false 时不点评棋谱，但退出时仍把本会话累计战绩告诉 AI
  if action == 'review' then
    local review = st.review_enabled ~= false and record_text(st) or ''
    return json.encode(review_payload(review))
  end

  if action == 'undo' then
    local n = #st.moves
    -- 玩家执白时第一手是 AI 的黑棋开局，属于不可悔的基线
    local base = (st.player_side == WHITE) and 1 or 0
    if n <= base then return reply(st, '还没有落子可悔。') end
    -- 回退到玩家上一手之前：退掉 AI 应手 + 玩家那手（最多 2 手）
    local undo = math.min(2, n - base)
    for _ = 1, undo do table.remove(st.moves) end
    -- 从着法序列重建棋盘（提子 / 劫争 / 提子计数都要正确回滚）
    local board = R.empty_board()
    local ko, side, last, last_color = 0, BLACK, 0, EMPTY
    local caps = { [BLACK] = 0, [WHITE] = 0 }
    for _, p in ipairs(st.moves) do
      if p ~= PASS then
        local res = R.play_move(board, p, side)
        if res then
          board = res.board; ko = res.ko_point; last = p; last_color = side
          caps[side] = caps[side] + #(res.captured or {})
        end
      else
        last = 0; last_color = EMPTY; ko = 0
      end
      side = opposite(side)
    end
    st.board, st.ko, st.last, st.last_color = board, ko, last, last_color
    st.cap_black, st.cap_white = caps[BLACK], caps[WHITE]
    st.turn = turn_color(st)
    st.passes, st.result, st.dead = 0, nil, {}
    save_state(st)
    return reply(st, '已悔棋。')
  end

  if action == 'status' then return reply(st, '') end

  -- 终局后标记 / 取消死子，重新数子
  if action == 'dead' then
    if not st.result then
      return json.encode({ ok = false, error = '对局还没结束，终局后才能标记死子。' })
    end
    local row, col = tonumber(args.row), parse_col(args.col)
    if not row or not col or row < 1 or row > 19 then
      return json.encode({ ok = false, error = '位置无效：行 1~19，列 A~T（跳过 I）。' })
    end
    local p = R.idx(row - 1, col)
    if st.board[p] == EMPTY then
      return json.encode({ ok = false, error = '这里没有棋子，不能标记死子。' })
    end
    -- 死子表以字符串格号为键，保证 json.encode 序列化后能完整往返
    local key = tostring(p)
    if st.dead[key] then st.dead[key] = nil else st.dead[key] = true end
    finish(st)
    save_state(st)
    return reply(st, '已更新死子标记，重新数子。')
  end

  if action == 'pass' then
    if st.result then
      return reply(st, '这盘已经结束了，想再来就说新开一盘。')
    end
    if turn_color(st) ~= st.player_side then
      return json.encode({ ok = false, error = '还没轮到你落子。' })
    end
    st.passes = (st.passes or 0) + 1
    st.moves[#st.moves + 1] = PASS
    st.last = 0; st.last_color = EMPTY
    st.ko = 0
    if st.passes >= 2 then
      finish(st)
      save_state(st)
      return reply(st, '双方连续虚着，本局终局结算。')
    end
    save_state(st)
    ai_reply(st)
    save_state(st)
    return reply(st, '')
  end

  if action == 'move' then
    if st.result then
      return reply(st, '这盘已经结束了，想再来就说新开一盘。')
    end
    if turn_color(st) ~= st.player_side then
      return json.encode({ ok = false, error = '还没轮到你落子。' })
    end
    local row, col = tonumber(args.row), parse_col(args.col)
    if not row or not col or row < 1 or row > 19 then
      return json.encode({ ok = false, error = '落子位置无效：行 1~19，列 A~T（跳过 I）。' })
    end
    local p = R.idx(row - 1, col)
    if st.board[p] ~= EMPTY then
      return json.encode({ ok = false, error = '这里已经有子了，换个位置。' })
    end
    if p == st.ko then
      return json.encode({ ok = false, error = '劫争：不能立即回提这个点，先在别处下一手。' })
    end
    local res = R.play_move(st.board, p, st.player_side)
    if not res then
      return json.encode({ ok = false, error = '禁止自杀：落在这里自己的棋子会没有气。' })
    end
    st.board = res.board
    st.ko = res.ko_point
    st.last = p; st.last_color = st.player_side
    st.moves[#st.moves + 1] = p
    st.passes = 0
    st.dead = {}
    -- 提子数按提子方累计：black 记黑棋提掉的白子，white 记白棋提掉的黑子
    local captured = #(res.captured or {})
    if captured > 0 then
      if st.player_side == BLACK then st.cap_black = (st.cap_black or 0) + captured
      else st.cap_white = (st.cap_white or 0) + captured end
    end
    save_state(st)
    ai_reply(st)
    save_state(st)
    return reply(st, '')
  end

  return json.encode({ ok = false, error = '未知操作：' .. action })
end

--- 处理工具调用
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle(args_json) return handle_tool('go', args_json) end
