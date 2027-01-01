-- 围棋手工规则与棋形模式匹配引擎（本地离线确定性选点）。
-- 移植自 Chess/go/src/heuristic.ts，规则层依赖 modules/rules.lua。
-- 棋盘索引保持插件口径 1..361；行棋方 EMPTY=0 / BLACK=1 / WHITE=2，PASS=0。
-- 只按显式编写的战术手顺、棋形模板与布局常识打分，不含神经网络、权重文件或深搜索，
-- 目标是下出像初学者的自然着手，让有基本围棋知识的人类能够战胜。

local R = require('modules.rules')

local M = {}

local N = R.N
local CELLS = R.CELLS
local EMPTY, BLACK, PASS = R.EMPTY, R.BLACK, R.PASS

-- ---- 棋形与布局常量 ----

--- 星位与天元（1-based 格号），开局按手工布局常识优先占据
local STAR_POINTS = {
  [R.idx(3, 3)] = true,
  [R.idx(3, 15)] = true,
  [R.idx(15, 3)] = true,
  [R.idx(15, 15)] = true,
  [R.idx(9, 9)] = true,
}

--- 小目（1-based 格号），角部常见的第二选择
local KOMOKU = {
  [R.idx(2, 3)] = true, [R.idx(3, 2)] = true,
  [R.idx(2, 15)] = true, [R.idx(3, 16)] = true,
  [R.idx(15, 2)] = true, [R.idx(16, 3)] = true,
  [R.idx(15, 16)] = true, [R.idx(16, 15)] = true,
}

--- 沿一条轴看落点两侧的棋子状态，两端字符按字典序排列后查表。
--- F 表示己方子、E 表示对方子、. 表示空、X 表示棋盘外。
--- 例如粘对应 FF，尖 / 跳的基础是 F.，被夹是 EE。
local AXIS_PATTERN_SCORE = {
  FF = 14,
  ['F.'] = 5,
  ['..'] = 1,
  FE = 2,
  ['E.'] = -3,
  EE = -6,
}

--- 正交四方向：上下、左右
local ORTHOGONAL = { { -1, 0 }, { 1, 0 }, { 0, -1 }, { 0, 1 } }
--- 斜向四方向
local DIAGONAL = { { -1, -1 }, { -1, 1 }, { 1, -1 }, { 1, 1 } }
--- 马步八方向，用于识别飞
local KNIGHT = {
  { -1, -2 }, { -1, 2 }, { 1, -2 }, { 1, 2 },
  { -2, -1 }, { -2, 1 }, { 2, -1 }, { 2, 1 },
}
--- 四条棋形轴：纵、横、两条斜线
local AXES = {
  { { -1, 0 }, { 1, 0 } },
  { { 0, -1 }, { 0, 1 } },
  { { -1, -1 }, { 1, 1 } },
  { { -1, 1 }, { 1, -1 } },
}

-- ---- 基础几何与评分 ----

--- 取棋盘上某点的颜色，越界返回 -1
---@param board table 棋盘
---@param row number 行（0-based）
---@param col number 列（0-based）
---@return number 棋子颜色或 -1
local function stone_at(board, row, col)
  if not R.inboard(row, col) then return -1 end
  return board[R.idx(row, col)]
end

--- 计算当前行棋方在 8 邻域内与棋子的间距分，避免贴成一团又鼓励合理开拆
---@param board table 棋盘
---@param row number 行（0-based）
---@param col number 列（0-based）
---@param side number 行棋方
---@return number 间距分
local function spacing_score(board, row, col, side)
  local adjacent, nearby, enemy_adjacent = 0, 0, 0
  local opp = R.opposite(side)
  for dr = -1, 1 do
    for dc = -1, 1 do
      if dr ~= 0 or dc ~= 0 then
        local stone = stone_at(board, row + dr, col + dc)
        if stone == side then adjacent = adjacent + 1
        elseif stone == opp then enemy_adjacent = enemy_adjacent + 1 end
      end
    end
  end
  for dr = -3, 3 do
    for dc = -3, 3 do
      if not (math.abs(dr) < 2 and math.abs(dc) < 2) then
        if stone_at(board, row + dr, col + dc) == side then nearby = nearby + 1 end
      end
    end
  end
  return adjacent * -3 + enemy_adjacent * -4 + math.min(nearby, 4) * 3
end

--- 按四条轴匹配手工棋形模式，并识别尖、跳、飞、拆等常见形
---@param board table 棋盘
---@param row number 行（0-based）
---@param col number 列（0-based）
---@param side number 行棋方
---@return number 棋形分
local function shape_score(board, row, col, side)
  local score = 0
  local opp = R.opposite(side)
  --- 将一条轴上的邻点编码为 F / E / . / X
  ---@param dr number 行偏移
  ---@param dc number 列偏移
  ---@return string 编码字符
  local function encode(dr, dc)
    local stone = stone_at(board, row + dr, col + dc)
    if stone < 0 then return 'X' end
    if stone == EMPTY then return '.' end
    return stone == side and 'F' or 'E'
  end
  for _, axis in ipairs(AXES) do
    local a, b = encode(axis[1][1], axis[1][2]), encode(axis[2][1], axis[2][2])
    if a > b then a, b = b, a end
    score = score + (AXIS_PATTERN_SCORE[a .. b] or 0)
  end
  for _, dir in ipairs(ORTHOGONAL) do
    local dr, dc = dir[1], dir[2]
    -- 隔一格有己方子且中间为空：跳或拆
    if stone_at(board, row + dr, col + dc) == EMPTY
      and stone_at(board, row + dr * 2, col + dc * 2) == side then
      score = score + 8
    end
    -- 隔两格有己方子且中间两格为空：拆二 / 拆三
    if stone_at(board, row + dr, col + dc) == EMPTY
      and stone_at(board, row + dr * 2, col + dc * 2) == EMPTY
      and stone_at(board, row + dr * 3, col + dc * 3) == side then
      score = score + 4
    end
  end
  local has_diagonal_friend = false
  for _, dir in ipairs(DIAGONAL) do
    if stone_at(board, row + dir[1], col + dir[2]) == side then
      has_diagonal_friend = true
      break
    end
  end
  -- 尖：斜一格有己方子，且四个正交邻点没有敌子贴身
  if has_diagonal_friend then
    local safe = true
    for _, dir in ipairs(ORTHOGONAL) do
      if stone_at(board, row + dir[1], col + dir[2]) == opp then
        safe = false
        break
      end
    end
    if safe then score = score + 6 end
  end
  for _, dir in ipairs(KNIGHT) do
    if stone_at(board, row + dir[1], col + dir[2]) == side then
      score = score + 4
      break
    end
  end
  return score
end

--- 手工布局位置分：一线二线不利、三四线优先，星位与小目额外加分
---@param pos number 落点（1-based）
---@return number 位置分
local function position_score(pos)
  local row, col = R.rc(pos)
  local edge = math.min(row, col, N - 1 - row, N - 1 - col)
  local score
  if edge == 0 then score = -14
  elseif edge == 1 then score = -5
  elseif edge == 2 then score = 9
  elseif edge == 3 then score = 7
  else score = 2 end
  local in_corner_band = (row <= 4 or row >= 14) and (col <= 4 or col >= 14)
  if in_corner_band then score = score + 5 end
  if STAR_POINTS[pos] then score = score + 10 end
  if KOMOKU[pos] then score = score + 7 end
  return score
end

--- 战术手顺：提子、打吃、救己方被打吃块、自身气数，全部只看当前一手
---@param board table 落子前棋盘
---@param pos number 落点（1-based）
---@param side number 行棋方
---@param result table play_move 的结算结果
---@return number 战术分
local function tactical_score(board, pos, side, result)
  local opp = R.opposite(side)
  local score = 0
  local captured = #result.captured
  if captured > 0 then score = score + 110 + (captured - 1) * 35 end
  local around = R.neighbors(pos)
  local atari_enemy, saved_friend = 0, 0
  local checked = {}
  for _, q in ipairs(around) do
    if not checked[q] then
      local before = R.group_and_liberties(board, q)
      for _, s in ipairs(before.stones) do checked[s] = true end
      if board[q] == opp then
        local after = R.group_and_liberties(result.board, q)
        if #after.liberties == 1 then atari_enemy = atari_enemy + 1 end
      elseif board[q] == side and #before.liberties == 1 then
        local after = R.group_and_liberties(result.board, q)
        if #after.liberties >= 2 then saved_friend = saved_friend + 1 end
      end
    end
  end
  score = score + math.min(atari_enemy, 3) * 40 + math.min(saved_friend, 3) * 55
  local own = R.group_and_liberties(result.board, pos)
  score = score + math.min(#own.liberties, 8) * 3
  if #own.liberties == 1 and captured == 0 then score = score - 40 end
  return score
end

--- 对棋盘与行棋方做确定性 32 位哈希，用于温和失误而不引入随机性。
--- 1-based 格号恰好等于 TS 0-based 口径的 p+1，因此哈希值与上游逐位一致。
---@param board table 棋盘
---@param side number 行棋方
---@return number 无符号 32 位哈希
local function board_hash(board, side)
  local hash = (side == BLACK) and 2166136261 or 2166136262
  for p = 1, CELLS do
    if board[p] ~= EMPTY then
      hash = ((hash ~ p) * 31 + board[p]) & 0xFFFFFFFF
    end
  end
  return hash
end

--- 生成候选点：开局允许全盘占角，棋子变多后集中到局部接触处
---@param board table 棋盘
---@param forbidden number|nil 劫争禁止点
---@return table 候选点列表
local function candidate_points(board, forbidden)
  local stones = 0
  for p = 1, CELLS do
    if board[p] ~= EMPTY then stones = stones + 1 end
  end
  local points = {}
  if stones < 6 then
    for p = 1, CELLS do
      if board[p] == EMPTY then points[#points + 1] = p end
    end
  else
    points = R.candidates(board)
  end
  if not forbidden or forbidden == PASS then return points end
  local filtered = {}
  for _, p in ipairs(points) do
    if p ~= forbidden then filtered[#filtered + 1] = p end
  end
  return filtered
end

--- 按分数降序、同分按格号升序排序，与 TS 稳定排序一致
---@param scored table 待排序列表
---@return nil 原地排序
local function sort_scored(scored)
  table.sort(scored, function(x, y)
    if x.score == y.score then return x.pos < y.pos end
    return x.score > y.score
  end)
end

--- 用手工规则与棋形模式为当前局面选点。
--- 候选按总分降序排列；在分差不超过 10 的非战术局面中按哈希偶尔退让到次优着，
--- 让电脑下得更像人类初学者，同时保持相同局面结果完全确定。
---@param board table 当前棋盘（不会被修改）
---@param side number 行棋方
---@param forbidden number|nil 劫争禁止点（0 / nil 表示无劫）
---@return number 落点（PASS 表示虚着）, number 评分, number 候选数
function M.choose_heuristic(board, side, forbidden)
  local points = candidate_points(board, forbidden)
  local scored = {}
  for _, pos in ipairs(points) do
    local result = R.play_move(board, pos, side)
    if result then
      local row, col = R.rc(pos)
      local total = tactical_score(board, pos, side, result)
        + shape_score(board, row, col, side)
        + position_score(pos)
        + spacing_score(board, row, col, side)
      scored[#scored + 1] = { pos = pos, score = total }
    end
  end
  if #scored == 0 then return PASS, 0, 0 end
  sort_scored(scored)
  local top_score = scored[1].score
  local mild = {}
  for _, item in ipairs(scored) do
    if top_score - item.score <= 10 then
      mild[#mild + 1] = item
      if #mild >= 3 then break end
    end
  end
  local choice = scored[1]
  local hash = board_hash(board, side)
  if #mild > 1 and hash % 5 == 0 then
    choice = mild[(hash >> 4) % #mild + 1]
  end
  return choice.pos, choice.score, #scored
end

--- 选点入口：返回格号（1..361），无合法点返回 rules.PASS(0) 表示虚着。
--- 兼容旧调用签名，忽略难度与种子参数；forbidden 用于避开劫争禁止点。
---@param board table 1-based 棋盘
---@param side number 行棋方
---@param difficulty number|string|nil 兼容旧接口的占位参数，忽略
---@param seed number|nil 兼容旧接口的占位种子，忽略
---@param forbidden number|nil 本手禁止落点（劫争点，0 / nil 表示无）
---@return number 落点或 PASS
function M.choose(board, side, difficulty, seed, forbidden)
  local pos = M.choose_heuristic(board, side, forbidden)
  return pos
end

return M
