-- 五子棋应手引擎（本地离线确定性选点）。
-- 参考来源：https://github.com/rabbitc999/Chess
--   源文件：Chess/gomoku/src/engine.ts（交叉核对 Chess/gomoku/rust/src/{eval,moves,search}.rs）
--   禁手判定：Chess/gomoku/src/forbidden.ts → 本插件 modules/forbidden.lua
-- 索引口径：Lua 为 1-based，棋盘线性下标 1..225，idx(r,c) = r*15 + c + 1（r,c ∈ [0,14]），
--   对应 TS 的 0..224；localSearch(board, side, opts) 的返回 pos 同样为 1..225。
-- 纯计算，不依赖 host_*，桌面 Lua 可直接单测。

local forbidden = require('modules.forbidden')

local M = {}

local N = 15
local CELLS = N * N
local EMPTY, BLACK, WHITE = 0, 1, 2
local DIRS = { {0,1}, {1,0}, {1,1}, {1,-1} }

-- 5 格窗口内单一颜色棋子数的朴素分档（人工设定，无训练权重）；Lua 下标 = 棋子数 + 1
local WINDOW_SCORE = { 0, 1, 20, 300, 5000, 100000 }
local MATE = 1000000               -- 成五的终止分数
local INF = 1000000000000          -- alpha-beta 窗口边界（有限值）
local SEARCH_DEPTH = 3             -- 极大极小搜索深度
local BEAM_WIDTH = 8               -- 每层保留的候选落点数

M.WINDOW_SCORE = WINDOW_SCORE
M.MATE = MATE
M.INF = INF
M.SEARCH_DEPTH = SEARCH_DEPTH
M.BEAM_WIDTH = BEAM_WIDTH

--- 把行列转换为线性索引（1..225）
---@param r number 行（0..14）
---@param c number 列（0..14）
---@return number 线性下标
local function idx(r, c) return r * N + c + 1 end
--- 把位置拆成行列（0-based）
---@param p number 线性下标（1..225）
---@return number, number 行、列
local function rc(p) local i = p - 1; return math.floor(i / N), i % N end
--- 返回相反颜色
---@param c number 颜色
---@return number 相反颜色
local function opposite(c) return c == BLACK and WHITE or BLACK end
--- 判断坐标是否在棋盘内
---@param r number 行
---@param c number 列
---@return boolean 是否在棋盘内
local function inboard(r, c) return r >= 0 and r < N and c >= 0 and c < N end

--- 创建空棋盘
---@return table 长度 225、全为 0 的一维数组
function M.empty_board()
  local b = {}
  for i = 1, CELLS do b[i] = EMPTY end
  return b
end

--- 从 (r,c) 沿方向 (dr,dc) 数连续同色棋子数（不含起点）
---@param board table 棋盘
---@param r number 起点行
---@param c number 起点列
---@param color number 目标颜色
---@param dr number 方向行增量
---@param dc number 方向列增量
---@return number 连续同色子数
local function stone_count(board, r, c, color, dr, dc)
  local n, rr, cc = 0, r + dr, c + dc
  while inboard(rr, cc) and board[idx(rr, cc)] == color do
    n = n + 1; rr = rr + dr; cc = cc + dc
  end
  return n
end

--- 在空点 pos 落子后是否立即形成五连（长连同样算赢）
---@param board table 棋盘
---@param pos number 待落子下标（1..225）
---@param color number 落子颜色
---@return boolean 是否成五
function M.is_winning_move(board, pos, color)
  if board[pos] ~= EMPTY then return false end
  local r, c = rc(pos)
  for _, d in ipairs(DIRS) do
    local dr, dc = d[1], d[2]
    local n = 1 + stone_count(board, r, c, color, dr, dc)
            + stone_count(board, r, c, color, -dr, -dc)
    if n >= 5 then return true end
  end
  return false
end

--- 生成候选邻域：所有与任意已有棋子相距 ≤2 格的空点；空棋盘返回天元
---@param board table 棋盘
---@return table 候选空点下标数组（升序）
function M.nearby_cells(board)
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
  return out
end

-- 所有 15 条行、15 条列、29 条正斜线与 29 条反斜线的格子下标，仅初始化一次
local LINES = (function()
  local out = {}
  for r = 0, N - 1 do
    local line = {}
    for c = 0, N - 1 do line[#line + 1] = idx(r, c) end
    out[#out + 1] = line
  end
  for c = 0, N - 1 do
    local line = {}
    for r = 0, N - 1 do line[#line + 1] = idx(r, c) end
    out[#out + 1] = line
  end
  for s = 0, 2 * N - 2 do
    local line = {}
    for r = 0, N - 1 do
      local c = s - r
      if c >= 0 and c < N then line[#line + 1] = idx(r, c) end
    end
    out[#out + 1] = line
  end
  for d = 0, 2 * N - 2 do
    local line = {}
    for r = 0, N - 1 do
      local c = r + d - (N - 1)
      if c >= 0 and c < N then line[#line + 1] = idx(r, c) end
    end
    out[#out + 1] = line
  end
  return out
end)()

--- 局面静态评估：滑动 5 格窗口，窗口内只有一方棋子时按棋子数加分，双方混杂不计分
---@param board table 棋盘
---@param side number 观察方颜色
---@return number side 视角的评估分
function M.evaluate(board, side)
  local opp = opposite(side)
  local score = 0
  for _, line in ipairs(LINES) do
    for i = 1, #line - 4 do
      local mine, theirs = 0, 0
      for k = 0, 4 do
        local v = board[line[i + k]]
        if v == side then mine = mine + 1
        elseif v == opp then theirs = theirs + 1 end
      end
      if mine > 0 and theirs == 0 then score = score + WINDOW_SCORE[mine + 1]
      elseif theirs > 0 and mine == 0 then score = score - WINDOW_SCORE[theirs + 1] end
    end
  end
  return score
end

--- 落点价值：模拟 color 落在 pos，四个方向上统计所有包含该点的 5 格窗口分，加中心位置分
--- 越界视作对方棋子阻挡
---@param board table 棋盘
---@param pos number 待落子空点（1..225）
---@param color number 落子颜色
---@return number 该点价值
function M.point_score(board, pos, color)
  if board[pos] ~= EMPTY then return 0 end
  local r, c = rc(pos)
  local opp = opposite(color)
  local score = 14 - math.abs(r - 7) - math.abs(c - 7)
  for _, d in ipairs(DIRS) do
    local dr, dc = d[1], d[2]
    local line = {}
    for k = 1, 9 do line[k] = opp end
    for dd = -4, 4 do
      local rr, cc = r + dr * dd, c + dc * dd
      if inboard(rr, cc) then line[dd + 5] = board[idx(rr, cc)] end
    end
    line[5] = color
    for start = 1, 5 do
      local mine, blocked = 0, false
      for k = 0, 4 do
        local v = line[start + k]
        if v == opp then blocked = true; break end
        if v == color then mine = mine + 1 end
      end
      if not blocked then score = score + WINDOW_SCORE[mine + 1] end
    end
  end
  return score
end

--- 候选点排序用的局部启发式：进攻价值略高于防守价值（10:9）
---@param board table 棋盘
---@param pos number 待落子空点
---@param color number 待落子颜色
---@return number 排序分数
function M.local_score(board, pos, color)
  local opp = opposite(color)
  return M.point_score(board, pos, color) * 10 + M.point_score(board, pos, opp) * 9
end

--- 某点是否允许 color 落子：启用禁手且为黑方时排除禁手点
---@param board table 棋盘
---@param pos number 落点下标
---@param color number 落子颜色
---@param forbid_enabled boolean 是否启用禁手
---@return boolean 是否合法
local function legal_move(board, pos, color, forbid_enabled)
  return not (forbid_enabled and color == BLACK and forbidden.is_forbidden(board, pos, color))
end

--- 生成排序后的候选落点：己方成五 > 封堵对方成五 > 局部棋型分
--- 只在邻域内筛选，取分数最高的 limit 个；同分按下标降序保证确定性
---@param board table 棋盘
---@param color number 待落子颜色
---@param limit number 最多返回多少个候选点
---@param forbid_enabled boolean 是否启用黑方禁手
---@return table 按优先级降序排列的落点下标数组
function M.candidates(board, color, limit, forbid_enabled)
  local opp = opposite(color)
  local scored = {}
  for _, p in ipairs(M.nearby_cells(board)) do
    if legal_move(board, p, color, forbid_enabled) then
      local s
      if M.is_winning_move(board, p, color) then s = 1000000000
      elseif M.is_winning_move(board, p, opp) and legal_move(board, p, opp, forbid_enabled) then
        s = 900000000
      else
        s = M.local_score(board, p, color)
      end
      scored[#scored + 1] = { s, p }
    end
  end
  table.sort(scored, function(a, b)
    if a[1] ~= b[1] then return a[1] > b[1] end
    return a[2] > b[2]
  end)
  local out = {}
  for i = 1, math.min(limit, #scored) do out[i] = scored[i][2] end
  return out
end

--- 朴素搜索：胜负快速路径 + negamax + alpha-beta 剪枝（无强化学习权重）
---@param board table 当前棋盘（1..225，不会被修改）
---@param side number 待落子颜色
---@param opts table|nil 可选项 { depth, width, forbidden }
---@return table { pos=1..225, score, nodes, depth, ms, engine='lua' }
function M.localSearch(board, side, opts)
  opts = opts or {}
  local depth = opts.depth or SEARCH_DEPTH
  local width = opts.width or BEAM_WIDTH
  local forbid_enabled = opts.forbidden == true
  local opp = opposite(side)
  local work = {}
  for i = 1, CELLS do work[i] = board[i] end
  local nodes = 0
  -- 沙箱没有 os 库；计时仅用于统计耗时，选点不依赖它。优先用宿主毫秒时钟，桌面环境回落到 os.clock。
  local clock = (type(os) == 'table' and type(os.clock) == 'function')
    and os.clock
    or (type(host_millis) == 'function'
      and function() return (tonumber(host_millis()) or 0) / 1000.0 end
      or function() return 0 end)

  -- negamax 递归：双方统一以当前落子方视角评分，子节点取负切换视角
  local function negamax(player, d, alpha0, beta, ply)
    nodes = nodes + 1
    if d <= 0 then return M.evaluate(work, player) end
    local alpha = alpha0
    local moves = M.candidates(work, player, width, forbid_enabled)
    if #moves == 0 then return M.evaluate(work, player) end
    local best = -INF
    for _, p in ipairs(moves) do
      if M.is_winning_move(work, p, player) then best = MATE - ply; break end
      work[p] = player
      local score = -negamax(opposite(player), d - 1, -beta, -alpha, ply + 1)
      work[p] = EMPTY
      if score > best then best = score end
      if score > alpha then alpha = score end
      if alpha >= beta then break end
    end
    return best
  end

  local start = clock()
  local near = M.nearby_cells(work)
  -- 立即成五直接走；对方立即成五则必须封堵，无需进入搜索
  for _, p in ipairs(near) do
    if legal_move(work, p, side, forbid_enabled) and M.is_winning_move(work, p, side) then
      return { pos = p, score = MATE, nodes = 0, depth = 0,
               ms = math.floor((clock() - start) * 1000 + 0.5), engine = 'lua' }
    end
  end
  for _, p in ipairs(near) do
    if legal_move(work, p, opp, forbid_enabled) and M.is_winning_move(work, p, opp) then
      return { pos = p, score = MATE - 1, nodes = 0, depth = 0,
               ms = math.floor((clock() - start) * 1000 + 0.5), engine = 'lua' }
    end
  end

  local moves = M.candidates(work, side, width, forbid_enabled)
  local best_pos = moves[1] or idx(7, 7)
  local best_score = -INF
  for _, p in ipairs(moves) do
    work[p] = side
    local score = -negamax(opp, depth - 1, -INF, INF, 1)
    work[p] = EMPTY
    if score > best_score then best_score = score; best_pos = p end
  end
  return {
    pos = best_pos,
    score = best_score == -INF and M.evaluate(work, side) or best_score,
    nodes = nodes,
    depth = depth,
    ms = math.floor((clock() - start) * 1000 + 0.5),
    engine = 'lua',
  }
end

return M
