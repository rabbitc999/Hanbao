-- 中国象棋对弈：玩家 vs AI。规则在 rules.lua，应手在 modules/txc.lua
-- （数值表 data/txc-tables.json）。参考来源：https://github.com/rabbitc999/Chess
--   源文件：Chess/chess/src/{txc,txcTables,board,moves,ai}.ts。
-- 对弈档位小孩 / 大人 / 老头，设置 ai_level 默认为 oldman（老头）。
-- 普通聊天不自动唤醒：对局只在加号面板专有画布页进行；对话里本工具只暴露 action=review，
-- 用来读取当前棋局棋谱做总结，不再由 AI 开局、走子、求和或认输。
-- 棋局状态存 host_chat_*（按会话隔离），每次返回结构化棋盘状态(board_state) + 胜负说明。

local R = require('rules')
local txc = require('modules.txc')
local RED, BLACK = R.RED, R.BLACK

local STATE_KEY = 'xiangqi.state'
local TALLY_KEY = 'xiangqi.tally'

-- ---- 设置读取 ----

--- 读取插件设置，空值回落到默认值
---@param key string 键名
---@param fallback any 缺省值
---@return string 设置值或默认值
local function setting(key, fallback)
  local v = type(host_setting) == 'function' and host_setting(key) or ''
  if v == nil or v == '' then return fallback end
  return tostring(v)
end

-- ---- AI 选点 ----
-- 把 90 格棋盘转成 FEN 交给 modules/txc.lua 选着；档位由设置 ai_level 控制（child/adult/oldman）。
-- 任何异常或选点不在合法着法表里时，回退确定性首个合法着法。

local FEN_LETTERS = { 'K', 'A', 'B', 'N', 'R', 'C', 'P' }

--- 90 格棋盘转 FEN（口径同 Chess/chess/src/board.ts 的 toFen：row0 为黑方底线、大写红小写黑）
---@param board table 1..90 棋盘
---@param side number 行棋方（RED / BLACK）
---@return string FEN
local function to_fen(board, side)
  local rows = {}
  for row = 0, 9 do
    local text, empty = '', 0
    for col = 0, 8 do
      local p = board[row * 9 + col + 1]
      if p == 0 then
        empty = empty + 1
      else
        if empty > 0 then text = text .. empty; empty = 0 end
        local ch = FEN_LETTERS[p % 8]
        text = text .. ((math.floor(p / 8) == RED) and ch or ch:lower())
      end
    end
    if empty > 0 then text = text .. empty end
    rows[#rows + 1] = text
  end
  return table.concat(rows, '/') .. ' ' .. ((side == RED) and 'w' or 'b')
end

--- 读取 AI 搜索档位：child=2 / adult=3 / oldman=4（默认老头）
---@return number 原版菜单档位
local function ai_depth()
  local level = setting('ai_level', 'oldman')
  return txc.DIFFICULTY_DEPTH[level] or txc.DIFFICULTY_DEPTH.oldman
end

--- 选择着法（档位由 ai_level 控制）
---@param board table 1..90 棋盘
---@param side number 行棋方（RED / BLACK）
---@return table|nil 选中的合法着法
local function ai_choose(board, side)
  local moves = R.legal_moves(board, side)
  if #moves == 0 then return nil end
  local ok, chosen = pcall(function()
    local pos = txc.txcFromFen(to_fen(board, side))
    local r = txc.txcSearch(pos, ai_depth())
    local from = txc.fcSquareToSquare(r.bestMove.from)
    local to = txc.fcSquareToSquare(r.bestMove.to)
    for _, mv in ipairs(moves) do
      if mv.from == from and mv.to == to then return mv end
    end
    return nil
  end)
  if ok and chosen then return chosen end
  return moves[1] -- 确定性合法着法兜底，绝不崩溃
end

--- 读取对局设置
---@return boolean 复盘开关
-- 复盘开关：从设置页读取，开局时固化进棋局状态。
local function ai_settings()
  return setting('review_enabled', 'true') ~= 'false'
end

local FILES = { 'a','b','c','d','e','f','g','h','i' }

--- 把 HTML 画布点击的行列号（0-based）转换为棋盘格号（1..90）
---@param row number 行（0~9）
---@param col number 列（0~8）
---@return number|nil 格号，越界返回 nil
-- 几何渲染全在 HTML 画布里，宿主只按行列号查规则层。
local function tap_to_sq(row, col)
  if type(row) ~= 'number' or type(col) ~= 'number' then return nil end
  if not R.in_board(row, col) then return nil end
  return R.sq(row, col)
end

-- ---------- 状态存取 ----------

--- 从缓存加载对局状态
---@return table 对局状态
local function load_state()
  local raw = type(host_chat_get) == 'function' and host_chat_get(STATE_KEY) or ''
  if raw == '' then return nil end
  local ok, st = pcall(json.decode, raw)
  if not ok or type(st) ~= 'table' or type(st.board) ~= 'table' or #st.board ~= 90 then return nil end
  return st
end

--- 把对局状态写入缓存
---@param st table 对局状态
---@return table|any 处理结果
local function save_state(st)
  if type(host_chat_set) == 'function' then host_chat_set(STATE_KEY, json.encode(st)) end
end

-- ---------- 本会话累计战绩 ----------
-- 为什么单独存 host_chat_*：一局棋的 xiangqi.state 在 stop 时清空，累计胜负要跨局保留，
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

--- 记一局象棋结果到累计战绩（每局只记一次）
---@param st table 对局状态
---@param status table 当前对局结果状态
---@return nil 无返回值
local function settle(st, status)
  if not status or not status.over or st.counted then return end
  st.counted = true
  if status.winner == -1 then bump_tally('draw')
  elseif status.winner == st.player_side then bump_tally('user')
  else bump_tally('ai') end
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

--- 解析格位文本
---@param v any 数值
---@return any 处理结果
-- 坐标解析：接受 "e3" / "E3" / "e,3" / 数字 sq
local function parse_square(v)
  if type(v) == 'number' then
    if v >= 1 and v <= 90 then return math.floor(v) end
    return nil
  end
  local s = tostring(v or ''):upper():gsub('%s', '')
  local colCh, rowNum = s:match('^([A-I])(%d)$')
  if colCh and rowNum then
    local c = string.byte(colCh) - string.byte('A')
    local r = tonumber(rowNum)
    if r >= 0 and r <= 9 then return R.sq(r, c) end
  end
  local a, b = s:match('^(%d+)%s*,%s*(%d+)$')
  if a and b then
    local r, c = tonumber(a), tonumber(b)
    if R.in_board(r, c) then return R.sq(r, c) end
  end
  return nil
end

--- 格式化格位文本
---@param s string 字符串
---@return string 格式化文本
local function fmt_sq(s)
  return FILES[R.col_of(s)+1] .. R.row_of(s)
end

--- 返回当前对局状态
---@param st table 对局状态
---@return any 处理结果
-- 人为终局（求和 / 认输）无法从棋盘局面推导，单独记在 st.result 里。
-- current_status 优先返回它，好让终局落库 / 复盘 / 按钮禁用全部复用既有逻辑。
-- result='draw' 双方和棋；'resign' 表示玩家认输、AI 获胜。
local function current_status(st)
  if st.result == 'draw' then
    return { over = true, winner = -1, reason = 'draw' }
  end
  if st.result == 'resign' then
    return { over = true, winner = st.ai_side, reason = 'resign' }
  end
  return R.game_status(st.board, st.turn, st.halfmove or 0)
end

--- 判断是否记录了上一手
---@param st table 对局状态
---@return boolean 判断结果
local function has_last(st)
  return type(st.last_to) == 'number' and st.last_to >= 1
end

-- ---- 复盘材料（长文案读 string.lua） ----
-- 为什么迁移：复盘要求与结果句很长，且与工具规格一样需要逐字稳定，统一由 string.lua 维护；
-- 边界：strings.get 的 key 缺失时返回空串，因此只在本插件 string.lua 已随包发布时调用。

--- 把对局记录格式化为文本
---@param st table 对局状态
---@return any 处理结果
-- 完整棋谱文本：对局结束后回传宿主，让 AI 能评价全局。
-- history 逐手存 {from, to, side}，用坐标记谱（列 a-i / 行 0-9），简明且无歧义。
local function record_text(st)
  local h = st.history
  if type(h) ~= 'table' or #h == 0 then return '' end
  local parts = {}
  -- record_move 模板按 {0}=手数、{1}=红黑、{2}=起点、{3}=终点格式化，输出与迁移前一致。
  for i, mv in ipairs(h) do
    local side = mv.side == RED and '红' or '黑'
    parts[#parts+1] = strings.get('record_move', i, side, fmt_sq(mv.from), fmt_sq(mv.to))
  end
  local status = current_status(st)
  -- 这段是注入给 AI 自己读的 prompt：一律用绝对角色AI / 玩家写清楚谁执什么、谁赢了。
  -- 绝不能用你/我——AI 会把材料里的你当成自己，导致把胜负说反。
  -- record_head 用 {1} 取 AI 执棋、{0} 取玩家执棋。
  local ai_color = (st.ai_side == RED) and '红' or '黑'
  local player_color = (st.player_side == RED) and '红' or '黑'
  local head = strings.get('record_head', player_color, ai_color)
  local result
  if status.reason == 'resign' then
    -- 玩家主动认输：赢家是 AI，但要点明是认输，别让 AI 复盘时说成自己把对方将死了。
    result = strings.get('result_resign', (st.ai_side == RED) and '红棋' or '黑棋')
  elseif status.reason == 'draw' or status.winner == -1 then
    if st.result == 'draw' then
      result = strings.get('result_draw_offer')
    else
      result = strings.get('result_draw_50')
    end
  elseif status.over then
    local who = (status.winner == st.ai_side) and 'AI（你自己）' or '玩家'
    result = strings.get('result_win', who, (status.winner == RED and '红棋' or '黑棋'))
  else result = strings.get('result_unfinished') end
  -- review_guide 与棋谱一起回传宿主，禁止 AI 在点评里报坐标。
  return head .. table.concat(parts, '；') .. result .. strings.get('review_guide')
end

--- 按对局结果生成回复
---@param st table 对局状态
---@param status string|table 状态
---@param extra string|table 附加内容
---@return nil 无返回值
local function reply(st, status, extra)
  local selected = (type(st.selected) == 'number' and st.selected >= 1) and st.selected or 0
  local text
  if status.over then
    if status.reason == 'resign' then
      text = '你认输了，AI（' .. (status.winner == RED and '红方' or '黑方') .. '）获胜。想再来一局说新开一盘象棋。'
    elseif status.winner == -1 then
      text = '和棋。想再来一局说新开一盘象棋。'
    else
      local who = status.winner == st.player_side and '你' or 'AI'
      text = (status.winner == RED and '红方' or '黑方') .. '（' .. who .. '）赢了！'
    end
  else
    text = (extra or '') .. '轮到你走。'
  end
  local winnerStr = ''
  if status.over then winnerStr = status.winner == -1 and 'draw' or (status.winner == RED and 'red' or 'black') end
  -- board_state 是 HTML 画布的单一状态源（不回传 AI）；按钮 / 选子提示由 HTML 渲染。
  local legal_targets = {}
  if selected >= 1 and st.board[selected] ~= 0 and not status.over then
    for _, mv in ipairs(R.legal_moves(st.board, R.color_of(st.board[selected]))) do
      if mv.from == selected and st.board[mv.to] == 0 then legal_targets[#legal_targets + 1] = mv.to end
    end
  end
  -- 盘面双方棋子数：从棋盘直接统计，走子吃子后自动同步
  local red_count, black_count = 0, 0
  for i = 1, 90 do
    local p = st.board[i]
    if p >= 1 and p <= 7 then red_count = red_count + 1
    elseif p >= 9 and p <= 15 then black_count = black_count + 1 end
  end
  return json.encode({
    ok = true,
    content = status.over and ('象棋结束：' .. text) or ('象棋进行中。' .. text),
    direct_reply = { text = text },
    status = status.over and status.reason or 'playing',
    winner = winnerStr,
    last_to = has_last(st) and st.last_to or 0,
    in_check = R.in_check(st.board, st.turn),
    panel = {
      text = text,
      done = status.over,
      -- 对弈棋盘 / 战况不进会话记录：画布页只在 record=true 时落库，
      -- 聊天里也靠这个标记跳过 direct_reply 落库（见宿主 ToolDirectReply）。
      record = false,
    },
    board_state = {
      game = 'xiangqi',
      board = st.board,
      rows = 10, cols = 9,
      player_side = st.player_side,
      winner = winnerStr,
      over = status.over,
      turn = st.turn,
      selected = selected,
      legal_targets = legal_targets,
      last_from = has_last(st) and st.last_from or 0,
      last_to = has_last(st) and st.last_to or 0,
      -- 对局指标：画布棋盘上方直接展示，口径与棋局状态一致
      move_count = #(st.history or {}),
      in_check = R.in_check(st.board, st.turn) and not status.over,
      red_count = red_count,
      black_count = black_count,
    },
  })
end

-- ---------- 入口 ----------

--- 声明工具规格（不依赖 on_prompt/SKILL 注入；对话里只开放 review 做棋谱总结，
--- 对局从聊天加号面板的专有画布页进行，画布直连不受此枚举限制）
---@return string 工具规格 JSON
function spec()
  return json.encode({
    name = 'xiangqi',
    brief = '中国象棋棋谱总结，只读取完整棋谱供复盘点评',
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
      content = st and '中国象棋已结束。' or '当前没有进行中的中国象棋对局，已保持未开局状态。',
      direct_reply = { text = '这盘象棋结束啦，想再来随时说。' },
    })
  end

  if action == 'new' then
    local side = tostring(args.side or 'red')
    local player_side = (side == 'black') and BLACK or RED
    local review = ai_settings()
    st = {
      board = R.initial_board(),
      player_side = player_side,
      ai_side = R.opposite(player_side),
      review_enabled = review,
      turn = RED,  -- 红先
      halfmove = 0,
      history = {},
      last_from = 0,
      last_to = 0,
      selected = 0,
    }
    save_state(st)
    local extra = '新开一盘，你执' .. (player_side == RED and '红' or '黑') .. '（红先）。'
    -- 玩家执黑时 AI（红）先走一步
    if st.player_side == BLACK then
      local mv = ai_choose(st.board, st.ai_side)
      if mv then
        st.last_from, st.last_to = mv.from, mv.to
        st.history[#st.history+1] = { from = mv.from, to = mv.to, side = st.ai_side }
        R.do_move(st.board, mv)
        st.turn = st.player_side
      end
    end
    local status = current_status(st)
    settle(st, status)
    save_state(st)
    return reply(st, status, extra)
  end

  if not st then
    return json.encode({ ok = false, error = '还没有棋局。对局只能在聊天加号面板打开象棋画布页进行，对话里本工具只用 review 总结棋谱。' })
  end

  -- HTML 画布点击落子（两段式：先点自己的子选中，再点目标走子）。
  -- row/col 是 0-based 行列号，tap_to_sq 换算格点。本地直接驱动，
  -- 复用和 move 相同的合法性校验 + AI 应手，不经过模型。
  if action == 'tap' then
    local sq = tap_to_sq(tonumber(args.row), tonumber(args.col))
    if not sq then
      return json.encode({ ok = false, error = '点击位置无效，请点棋盘交叉点。' })
    end
    local st0 = current_status(st)
    if st0.over then return reply(st, st0, '这盘已经结束了，想再来就说新开一盘。') end
    if st.turn ~= st.player_side then
      return json.encode({ ok = false, error = '还没轮到你走。' })
    end

    local selected = (type(st.selected) == 'number' and st.selected >= 1) and st.selected or 0
    -- 第一次点：选中己方棋子（再点同一格取消选中）
    if selected == 0 or selected == sq then
      local piece = st.board[sq]
      if selected == sq then
        st.selected = 0
        save_state(st)
        return reply(st, current_status(st), '已取消选中。')
      end
      if piece == 0 or R.color_of(piece) ~= st.player_side then
        return json.encode({ ok = false, error = '请先点你自己的棋子（' .. (st.player_side == RED and '红' or '黑') .. '方）。' })
      end
      st.selected = sq
      save_state(st)
      return reply(st, current_status(st), '已选中 ' .. fmt_sq(sq) .. '，再点目标位置落子。')
    end

    -- 第二次点：把 selected→sq 当作一步 move 执行
    local from = selected
    local chosen = nil
    for _, mv in ipairs(R.legal_moves(st.board, st.player_side)) do
      if mv.from == from and mv.to == sq then chosen = mv break end
    end
    st.selected = 0
    if not chosen then
      save_state(st)
      return json.encode({ ok = false, error = '这步不合法，已取消选中。' })
    end
    return handle_tool('xiangqi', json.encode({ action = 'move', from = fmt_sq(from), to = fmt_sq(sq) }))
  end

  -- 画布页结束前取棋谱：返回完整对局文本供 AI 评价，不改棋局状态。
  -- 复盘：设置 review_enabled=false 时不点评棋谱，但退出时仍把本会话累计战绩告诉 AI
  if action == 'review' then
    local review = st.review_enabled ~= false and record_text(st) or ''
    return json.encode(review_payload(review))
  end

  -- 主动求和 / 认输：写一个人为终局结果，交给 reply 复用终局的落库 + 复盘链路。
  -- 和棋双方无赢家；认输时玩家输、AI（ai_side）赢。已在终局的棋局不再重复结束。
  if action == 'draw' or action == 'resign' then
    if current_status(st).over then
      return reply(st, current_status(st), '这盘已经结束了，想再来就说新开一盘。')
    end
    st.result = (action == 'resign') and 'resign' or 'draw'
    st.selected = 0
    local status = current_status(st)
    settle(st, status)
    save_state(st)
    return reply(st, status)
  end

  if action == 'status' then
    return reply(st, current_status(st), '')
  end

  if action == 'move' then
    local st0 = current_status(st)
    if st0.over then return reply(st, st0, '这盘已经结束了，想再来就说新开一盘。') end
    if st.turn ~= st.player_side then
      return json.encode({ ok = false, error = '还没轮到你走。' })
    end
    local from, to = parse_square(args.from), parse_square(args.to)
    if not from or not to then
      return json.encode({ ok = false, error = '坐标无效。用列 a~i + 行 0~9，例如 from=e7、to=e4。' })
    end
    local piece = st.board[from]
    if piece == 0 or R.color_of(piece) ~= st.player_side then
      return json.encode({ ok = false, error = '起点没有你的棋子。' })
    end
    -- 找匹配的合法走法
    local chosen = nil
    for _, m in ipairs(R.legal_moves(st.board, st.player_side)) do
      if m.from == from and m.to == to then chosen = m break end
    end
    if not chosen then
      return json.encode({ ok = false, error = '这步不合法。' })
    end

    local cap = R.do_move(st.board, chosen)
    st.halfmove = (cap == 0) and ((st.halfmove or 0) + 1) or 0
    st.last_from, st.last_to = chosen.from, chosen.to
    st.history[#st.history+1] = { from = chosen.from, to = chosen.to, side = st.player_side }
    st.turn = st.ai_side

    local s1 = current_status(st)
    if s1.over then
      settle(st, s1)
      save_state(st)
      return reply(st, s1, '')
    end

    -- AI 应手（档位由 ai_level 设置）
    local mv = ai_choose(st.board, st.ai_side)
    if mv then
      cap = R.do_move(st.board, mv)
      st.halfmove = (cap == 0) and ((st.halfmove or 0) + 1) or 0
      st.last_from, st.last_to = mv.from, mv.to
      st.history[#st.history+1] = { from = mv.from, to = mv.to, side = st.ai_side }
      st.turn = st.player_side
    end
    local s2 = current_status(st)
    settle(st, s2)
    save_state(st)
    return reply(st, s2, '')
  end

  return json.encode({ ok = false, error = '未知操作：' .. action })
end

--- 处理工具调用
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
function handle(args_json) return handle_tool('xiangqi', args_json) end
