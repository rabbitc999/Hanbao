-- 五子棋对弈，15×15 标准棋盘，默认长连算胜，设置页可开黑方禁手。
-- 普通聊天不自动唤醒（无 on_prompt、on_outbound 钩子），对局只在聊天加号面板的专有画布页进行；
-- 对话里本工具只暴露 action=review，用来读取当前棋局棋谱做总结，不再由 AI 开局、落子或收尾。
-- 应手由 modules/engine.lua 本地离线完成，固定一档、不区分难度。
-- 参考来源 https://github.com/rabbitc999/Chess （Chess/gomoku/src/engine.ts）。
-- 棋局状态存进 host_chat_*（按会话隔离），所以每个角色、会话各下一盘，互不串。
-- 每次调用都回结构化棋盘状态（board_state），由 HTML 画布渲染，并在 text 里说清胜负。

local engine = require('modules.engine')
local forbidden = require('modules.forbidden')

local N = 15
local CELLS = N * N
local EMPTY, BLACK, WHITE = 0, 1, 2
local STATE_KEY = 'gomoku.state'
local TALLY_KEY = 'gomoku.tally'
local DIRS = { {0,1}, {1,0}, {1,1}, {1,-1} }

--- 读取插件设置，空值回落到默认值
---@param key string 键名
---@param fallback any 缺省值
---@return string 设置值或默认值
-- 设置读取：复盘开关、禁手开关、玩家执棋；应手固定一档，无难度或引擎选择项。
local function setting(key, fallback)
  local v = type(host_setting) == 'function' and host_setting(key) or ''
  if v == nil or v == '' then return fallback end
  return tostring(v)
end

-- ---------- 基础工具 ----------

--- 把行列转换为线性索引
---@param r number 半径
---@param c number 列号
---@return any 处理结果
local function idx(r, c) return r * N + c + 1 end          -- r,c ∈ [0,14] → 1..225
--- 把位置拆成行列
---@param p table 棋子或位置对象
---@return any 处理结果
local function rc(p) local i = p - 1; return math.floor(i / N), i % N end
--- 返回相反颜色或方向
---@param c number 列号
---@return string|number 相反颜色或方向
local function opposite(c) return c == BLACK and WHITE or BLACK end
--- 判断坐标是否在棋盘内
---@param r number 半径
---@param c number 列号
---@return boolean 是否在棋盘内
local function inboard(r, c) return r >= 0 and r < N and c >= 0 and c < N end
--- 把数值限制在指定区间内
---@param v any 数值
---@param lo any 下界
---@param hi any 上界
---@return number 限制后的数值
local function clamp(v, lo, hi) if v < lo then return lo end if v > hi then return hi end return v end

-- 本盘是否启用禁手（开局时固化）。启用时黑方长连不算胜，且黑方不能落禁手点。
local FORBIDDEN_ON = false
--- 判断禁手规则下的胜负
---@param board table 棋盘
---@param pos table 位置
---@param color string 棋子颜色
---@param n number 数量
---@return any 处理结果
local function win_with_forbidden(board, pos, color, n)
  if n < 5 then return false end
  -- 禁手规则下黑棋恰好五子才算赢，长连（>5）是禁手，不算胜
  if FORBIDDEN_ON and color == BLACK and n > 5 then return false end
  return true
end

--- 创建空棋盘
---@return table 空棋盘
local function empty_board()
  local b = {}
  for i = 1, CELLS do b[i] = EMPTY end
  return b
end

--- 列索引转字母
---@param c number 列号
---@return any 处理结果
local function col_letter(c)
  return string.char(string.byte('A') + c)
end

--- 把 HTML 画布点击的格号（0-based 行列）转换为线性位置（1..225）
---@param row number 行（0~14）
---@param col number 列（0~14）
---@return number|nil 线性格号，越界返回 nil
-- 几何渲染全在 HTML 画布里；宿主只把点击的行列号原样交给规则层，不再依赖 SVG viewBox。
local function tap_to_pos(row, col)
  if type(row) ~= 'number' or type(col) ~= 'number' then return nil end
  if not inboard(row, col) then return nil end
  return idx(row, col)
end

--- 把棋子代码转换为名称
---@param c number 列号
---@return any 处理结果
local function stone_name(c)
  return c == BLACK and '黑棋' or '白棋'
end

-- ---------- 规则 ----------

--- 统计某方向上的连续棋子数
---@param board table 棋盘
---@param r number 半径
---@param c number 列号
---@param color string 棋子颜色
---@param dr number 行方向增量
---@param dc number 列方向增量
---@return table|any 处理结果
local function stone_count(board, r, c, color, dr, dc)
  local n, rr, cc = 0, r + dr, c + dc
  while inboard(rr, cc) and board[idx(rr, cc)] == color do
    n = n + 1; rr = rr + dr; cc = cc + dc
  end
  return n
end

--- 判断winningmove
---@param board table 棋盘
---@param pos table 位置
---@param color string 棋子颜色
---@return boolean 判断结果
-- 落在 pos 是否成五（长连算赢）
local function is_winning_move(board, pos, color)
  if board[pos] ~= EMPTY then return false end
  local r, c = rc(pos)
  for _, d in ipairs(DIRS) do
    local dr, dc = d[1], d[2]
    local n = 1 + stone_count(board, r, c, color, dr, dc)
              + stone_count(board, r, c, color, -dr, -dc)
    if win_with_forbidden(board, pos, color, n) then return true end
  end
  return false
end

--- 判断最后一手是否形成获胜
---@param board table 棋盘
---@param pos table 位置
---@param color string 棋子颜色
---@return any 处理结果
local function winner_of_last(board, pos, color)
  if not pos or pos < 1 or board[pos] ~= color then return false end
  local r, c = rc(pos)
  for _, d in ipairs(DIRS) do
    local dr, dc = d[1], d[2]
    local n = 1 + stone_count(board, r, c, color, dr, dc)
              + stone_count(board, r, c, color, -dr, -dc)
    if win_with_forbidden(board, pos, color, n) then return true end
  end
  return false
end

--- 判断棋盘是否已满
---@param board table 棋盘
---@return boolean 是否已满
local function board_full(board)
  for i = 1, CELLS do if board[i] == EMPTY then return false end end
  return true
end

--- 判断对局是否结束
---@param board table 棋盘
---@param last table 上一手
---@param last_color string 上一手的颜色
---@return any 处理结果
-- 只检查最后一手，判断终局，返回 0=和棋、1=黑胜、2=白胜、nil=未结束
local function game_over(board, last, last_color)
  if last and last_color and winner_of_last(board, last, last_color) then return last_color end
  if board_full(board) then return 0 end
  return nil
end

-- ---------- AI ----------

--- 列出目标位置附近的格子
---@param board table 棋盘
---@return table|any 处理结果
local function nearby_cells(board)
  local marked = {}
  local any = false
  for p = 1, CELLS do
    if board[p] ~= EMPTY then
      any = true
      local r, c = rc(p)
      for dr = -2, 2 do
        for dc = -2, 2 do
          local rr, cc = r + dr, c + dc
          if inboard(rr, cc) then marked[idx(rr, cc)] = true end
        end
      end
    end
  end
  if not any then return { idx(7, 7) } end
  local out = {}
  for p = 1, CELLS do
    if marked[p] and board[p] == EMPTY then out[#out + 1] = p end
  end
  if #out == 0 then out[1] = idx(7, 7) end
  return out
end

--- 读取对弈设置（复盘开关、禁手、玩家执棋，AI 固定朴素棋型 3 层搜索，不区分难度）
---@return boolean, boolean, number 复盘开关、禁手开关、玩家执棋方
local function ai_settings()
  local review = setting('review_enabled', 'true') ~= 'false'
  local forbid = setting('forbidden_enabled', 'false') == 'true'
  local player_side = setting('player_side', 'black') == 'white' and WHITE or BLACK
  return review, forbid, player_side
end

--- 统一落子入口，调用 modules/engine.lua 的 localSearch（深度 3、每层 8 候选），不区分难度。
--- 禁手开关透传给搜索的合法着法过滤；若仍选中禁手点，退而求其次挑一个非禁手点。
---@param board table 棋盘
---@param side number 行棋方
---@return number|nil 落点下标
local function ai_move(board, side)
  local result = engine.localSearch(board, side, { forbidden = FORBIDDEN_ON })
  local pos = result and result.pos
  if FORBIDDEN_ON and side == BLACK and pos then
    if forbidden.is_forbidden(board, pos, BLACK) then
      for _, p in ipairs(nearby_cells(board)) do
        if not forbidden.is_forbidden(board, p, BLACK) then pos = p break end
      end
    end
  end
  return pos
end

-- ---------- 状态存取 ----------

--- 从缓存加载对局状态
---@return table 对局状态
local function load_state()
  local raw = type(host_chat_get) == 'function' and host_chat_get(STATE_KEY) or ''
  if raw == '' then return nil end
  local ok, st = pcall(json.decode, raw)
  if not ok or type(st) ~= 'table' or type(st.board) ~= 'table' or #st.board ~= CELLS then return nil end
  FORBIDDEN_ON = st.forbidden == true
  return st
end

--- 把对局状态写入缓存
---@param st table 对局状态
---@return table|any 处理结果
local function save_state(st)
  if type(host_chat_set) == 'function' then
    host_chat_set(STATE_KEY, json.encode(st))
  end
end

-- ---------- 本会话累计战绩 ----------
-- 为什么单独存 host_chat_*：一局棋的 gomoku.state 在 stop 时清空，累计胜负要跨局保留，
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

--- 记一局五子棋结果到累计战绩（每局只记一次）
---@param st table 对局状态
---@param winner number|nil 0 和棋、1 黑胜、2 白胜、nil 未结束
---@return nil 无返回值
local function count_result(st, winner)
  if winner == nil or st.counted then return end
  st.counted = true
  if winner == 0 then bump_tally('draw')
  elseif winner == st.player_side then bump_tally('user')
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

--- 判断是否记录了上一手
---@param st table 对局状态
---@return boolean 判断结果
-- 最后一手用数字格号，0、nil、非数字都表示还没落子（json.null 解码成哨兵 table 也属于此类）
local function has_last(st)
  return type(st.last) == 'number' and st.last >= 1
end

--- 返回上一手的标记文本
---@param st table 对局状态
---@return any 处理结果
-- ---- 复盘材料（长文案读 string.lua） ----
-- 为什么迁移：复盘要求与结果句很长，且与工具规格一样需要逐字稳定，统一由 string.lua 维护；
-- 边界：strings.get 的 key 缺失时返回空串，因此只在本插件 string.lua 已随包发布时调用。

--- 把对局记录格式化为文本
---@param st table 对局状态
---@param winner string|nil 获胜方
---@return any 处理结果
-- 完整棋谱文本：对局结束后回传宿主，让 AI 能评价全局（而不只是最后一手）。
-- 五子棋按落子顺序逐手列第 N 手 黑/白 列行，长连获胜时附上结果。
local function record_text(st, winner)
  local moves = st.moves
  if type(moves) ~= 'table' or #moves == 0 then return '' end
  local parts = {}
  -- record_move 模板按 {0}=手数、{1}=棋子色、{2}=列字母、{3}=行号格式化，输出与迁移前一致。
  for i, p in ipairs(moves) do
    if type(p) == 'number' then
      local r, c = rc(p)
      local color = (i % 2 == 1) and st.player_side or st.ai_side
      parts[#parts+1] = strings.get('record_move', i, stone_name(color), col_letter(c), (r + 1))
    end
  end
  -- 这段是注入给 AI 自己读的 prompt，一律用绝对角色 AI、玩家写清楚谁执什么、谁赢了。
  -- 绝不能用你和我，AI 会把材料里的你当成自己，导致把胜负说反。
  -- record_head 用 {1} 取 AI 执棋、{0} 取玩家执棋。
  local ai_color = (st.ai_side == BLACK) and '黑' or '白'
  local player_color = (st.player_side == BLACK) and '黑' or '白'
  local head = strings.get('record_head', player_color, ai_color)
  local result
  if winner == 0 then result = strings.get('result_draw')
  elseif winner then
    local who = (winner == st.ai_side) and 'AI（你自己）' or '玩家'
    result = strings.get('result_win', who, stone_name(winner))
  else result = strings.get('result_unfinished') end
  -- review_guide 与棋谱一起回传宿主，禁止 AI 在点评里报坐标。
  return head .. table.concat(parts, '；') .. result .. strings.get('review_guide')
end

--- 按对局结果生成回复
---@param st table 对局状态
---@param winner string|nil 获胜方
---@param extra string|table 附加内容
---@return any 处理结果
-- 把一次调用的结果打包：结构化棋盘状态交给 HTML 画布渲染，text 说清棋况
local function reply(st, winner, extra)
  local text
  if winner == 0 then text = '和棋，棋盘满了。再来一局说新开一盘五子棋。'
  elseif winner then text = stone_name(winner) .. '五子连珠，赢了！' .. (extra or '')
  else text = (extra or '') .. '轮到你落子。' end
  local content
  if winner == 0 then content = '五子棋和棋。'
  elseif winner then content = '五子棋' .. stone_name(winner) .. '获胜。'
  else content = '五子棋进行中。' end
  -- 盘面双方棋子数：从棋盘直接统计，悔棋后也能自动同步
  local black_count, white_count = 0, 0
  for i = 1, CELLS do
    local v = st.board[i]
    if v == BLACK then black_count = black_count + 1
    elseif v == WHITE then white_count = white_count + 1 end
  end
  -- board_state 是 HTML 画布的单一状态源（不回传 AI）：HTML 按 board 画子并把点击行列回传 tap。
  return json.encode({
    ok = true,
    content = content,
    direct_reply = { text = text },
    winner = winner or '',
    last = has_last(st) and st.last or 0,
    panel = {
      text = text,
      done = winner ~= nil,
      -- 对弈棋盘和战况不进会话记录，画布页只在 record=true 时落库，
      -- 聊天里也靠这个标记跳过 direct_reply 落库（见宿主 ToolDirectReply）。
      record = false,
    },
    board_state = {
      game = 'gomoku',
      board = st.board,
      size = N,
      player_side = st.player_side,
      winner = winner or '',
      over = winner ~= nil,
      last = has_last(st) and st.last or 0,
      -- 对局指标：画布棋盘上方直接展示，口径与棋局状态一致
      move_count = #(st.moves or {}),
      turn = winner ~= nil and 0 or (st.turn or st.player_side),
      forbidden = st.forbidden == true,
      black_count = black_count,
      white_count = white_count,
    },
  })
end

-- ---------- 入口（无 prompt/outbound 钩子，普通聊天不自动唤醒）----------

--- 声明工具规格（无 prompt/outbound 钩子，普通聊天不会被本插件自动唤醒；
--- 对话里只开放 review 做棋谱总结，对局从聊天加号面板的专有画布页进行，画布直连不受此枚举限制）
---@return string 工具规格 JSON
function spec()
  return json.encode({
    name = 'gomoku',
    brief = '五子棋棋谱总结，只读取完整棋谱供复盘点评',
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
      content = st and '五子棋已结束。' or '当前没有进行中的五子棋对局，已保持未开局状态。',
      direct_reply = { text = '这盘五子棋结束啦，想再来随时说。' },
    })
  end

  if action == 'new' then
    local review, forbid, player_side = ai_settings()
    -- 玩家执棋方以设置页为准；历史 launch 的 side 参数仅在设置未声明时兜底。
    if args.side == 'white' and setting('player_side', '') == '' then player_side = WHITE end
    if args.side == 'black' and setting('player_side', '') == '' then player_side = BLACK end
    FORBIDDEN_ON = forbid
    st = {
      board = empty_board(),
      moves = {},
      player_side = player_side,
      ai_side = opposite(player_side),
      review_enabled = review,
      forbidden = forbid,
      last = 0,
      last_color = EMPTY,
      turn = player_side,
    }
    -- 玩家执白时 AI（黑）先手
    if player_side == WHITE then
      local p = idx(7, 7)
      st.board[p] = st.ai_side
      st.moves[#st.moves+1] = p
      st.last = p; st.last_color = st.ai_side; st.turn = player_side
    end
    save_state(st)
    return reply(st, nil, '新开一盘，你执' .. (player_side == BLACK and '黑' or '白') .. '。')
  end

  if not st then
    return json.encode({ ok = false, error = '还没有棋局。对局只能在聊天加号面板打开五子棋画布页进行，对话里本工具只用 review 总结棋谱。' })
  end

  -- HTML 画布点击落子，row、col 是 0-based 行列号，走 tap_to_pos 换算格点。
  -- 本地直接驱动（不经模型），但复用同一套落子和 AI 应手逻辑，和 move 完全等价。
  if action == 'tap' then
    local p = tap_to_pos(tonumber(args.row), tonumber(args.col))
    if not p then
      return json.encode({ ok = false, error = '落子位置无效，请点棋盘交叉点。' })
    end
    local row, col = rc(p)
    return handle_tool('gomoku', json.encode({ action = 'move', row = row + 1, col = col_letter(col) }))
  end

  -- 画布页结束前取棋谱：返回完整对局文本供 AI 评价，不改棋局状态。
  -- 复盘可选：设置 review_enabled=false 时只回空串，宿主不会注入任何点评材料。
  if action == 'review' then
    local review = st.review_enabled ~= false
    return json.encode(review_payload(review and record_text(st, game_over(st.board, has_last(st) and st.last or 0, st.last_color)) or ''))
  end

  if action == 'undo' then
    local n = #st.moves
    if n == 0 then return reply(st, nil, '还没有落子可悔。') end
    -- 退掉玩家最后一手 + AI 应手（最多 2 手）
    local undo = math.min(2, n)
    for _ = 1, undo do
      local p = table.remove(st.moves)
      if p then st.board[p] = EMPTY end
    end
    st.last = 0; st.last_color = EMPTY; st.turn = st.player_side
    -- 恢复最后一手标记
    if #st.moves > 0 then
      st.last = st.moves[#st.moves]
      st.last_color = st.board[st.last]
    end
    save_state(st)
    return reply(st, nil, '已悔棋。')
  end

  if action == 'status' then
    local w = game_over(st.board, has_last(st) and st.last or 0, st.last_color)
    return reply(st, w, '')
  end

  if action == 'move' then
    local w0 = game_over(st.board, has_last(st) and st.last or 0, st.last_color)
    if w0 ~= nil then
      return reply(st, w0, '这盘已经结束了，想再来就说新开一盘。')
    end
    local row = tonumber(args.row)
    local col_raw = tostring(args.col or '')
    local col
    if col_raw:match('^%d+$') then
      col = tonumber(col_raw) - 1
    elseif col_raw:len() == 1 then
      col = string.byte(col_raw:upper()) - string.byte('A')
    end
    if not row or not col or row < 1 or row > 15 or col < 0 or col > 14 then
      return json.encode({ ok = false, error = '落子位置无效：行用 1~15，列用 A~O。' })
    end
    local p = idx(row - 1, col)
    if st.board[p] ~= EMPTY then
      return json.encode({ ok = false, error = '这里已经有子了，换个位置。' })
    end
    -- 禁手，启用时黑方不能落在三三、四四、长连点（白方不受限）
    if FORBIDDEN_ON and st.player_side == BLACK then
      local kind = forbidden.kind(st.board, p, BLACK)
      if kind then
        return json.encode({ ok = false, error = '这里是黑方' .. forbidden.label(kind) .. '，禁手不能落。换个位置。' })
      end
    end

    -- 玩家落子
    st.board[p] = st.player_side
    st.moves[#st.moves+1] = p
    st.last = p; st.last_color = st.player_side; st.turn = st.ai_side
    local w = game_over(st.board, has_last(st) and st.last or 0, st.last_color)
    if w ~= nil then
      count_result(st, w)
      save_state(st)
      return reply(st, w, '')
    end

    -- AI 应手（本地固定档位确定性选点）
    local ai_pos = ai_move(st.board, st.ai_side)
    if ai_pos then
      st.board[ai_pos] = st.ai_side
      st.moves[#st.moves+1] = ai_pos
      st.last = ai_pos; st.last_color = st.ai_side; st.turn = st.player_side
    end
    local w2 = game_over(st.board, has_last(st) and st.last or 0, st.last_color)
    if w2 ~= nil then count_result(st, w2) end
    save_state(st)
    return reply(st, w2, '')
  end

  return json.encode({ ok = false, error = '未知操作：' .. action })
end

--- 处理工具调用
---@param args_json string 参数 JSON 字符串
---@return string 结果 JSON
-- 老协议兼容
function handle(args_json) return handle_tool('gomoku', args_json) end
