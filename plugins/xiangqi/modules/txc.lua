-- 象棋应手引擎的 Lua 5.4 实现，与 Chess/chess/src/txc.ts、chess/rust/src/txc.rs 等价。
-- 参考来源：https://github.com/rabbitc999/Chess
--   源文件：Chess/chess/src/txc.ts、Chess/chess/src/txcTables.ts（数值表）、
--           Chess/chess/src/board.ts（toFen 口径）、Chess/chess/src/moves.ts（legalMoves）。
-- 致谢：数值表与思路来自 eric-wen-dev-it/txc-chess-engine（MIT 许可）；
-- 档位 2/3/4 对应小孩/大人/老头。
-- 数值表放在 data/txc-tables.json（由 txcTables.ts 程序化解析生成，经 host_read_asset 读取）。
-- 修正原版汇编的三处遗留缺陷：$A23C 未先置进位的 SBC、$B1BC/$B544 误用格号作为
-- 排序层索引、memset 清零使 NO_MOVE 与合法格 0 混淆；因此不再与原版逐节点等价。
-- 所有 FC 下标表均显式按 0 起始填充，以便与 TS 逐行对齐；Lua 5.4 位运算：^ 为异或。

local M = {}

local FC_RED, FC_BLACK = 16, 32
local DIFFICULTY_DEPTH = { child = 2, adult = 3, oldman = 4 }

local KING, ROOK, CANNON, HORSE, ADVISOR, ELEPHANT = 0, 1, 2, 3, 4, 5
local QUIET_MOVE, NORMAL_MOVE, CAPTURE_MOVE, PRINCIPAL_VARIATION_MOVE = 0, 1, 2, 3
local ZERO_SCORE_OFFSET = 32768
local SIDE_FLIP = 0x30
local MAX_LEGAL_MOVES = 80
local MAX_SEARCH_PLY = 12
local MAX_PRINCIPAL_VARIATION_PLY = 8

--- 空着法：起止格均不可达，用于区分无着法与合法起点格 0
local function no_move() return { from = 255, to = 255 } end
local NO_MOVE = no_move()

local T

--- 懒加载 0-based 数值表：JSON 数组在 Lua 中是 1-based，转换后所有下标与 TS 完全一致
local function tables()
  if T then return T end
  assert(type(host_read_asset) == 'function', 'txc: host_read_asset unavailable')
  assert(type(json) == 'table', 'txc: json unavailable')
  local raw = host_read_asset('data/txc-tables.json')
  assert(type(raw) == 'string', 'txc: data/txc-tables.json missing')
  local src = json.decode(raw)
  --- 把 1-based 的 JSON 数组转成 0-based 的表
  local function to0(arr)
    local out = {}
    for i = 1, #arr do out[i - 1] = arr[i] end
    return out
  end
  --- 把二维 JSON 数组转成 0-based 的表
  local function to0_2(arr2)
    local out = {}
    for i = 1, #arr2 do out[i - 1] = to0(arr2[i]) end
    return out
  end
  T = {
    square_mask      = to0(src.square_mask),
    piece_mask       = to0(src.piece_mask),
    destination_mask = to0(src.destination_mask),
    delta_mask       = to0(src.delta_mask),
    step_table       = to0(src.step_table),
    direction_index  = to0(src.direction_index),
    directions       = to0(src.directions),
    piece_square     = to0_2(src.piece_square),
  }
  return T
end

--- 截取 16 位无符号值，对应原版分数掩码
local function mask16(v) return v & 0xffff end
--- 判断格号是否落在 9x10 棋盘的有效交叉点上
local function isValidSquare(s) return s >= 0 and s < 108 and s % 12 < 10 end
--- 判断两步着法的起止格是否一致
local function isSameMove(a, b) return a.from == b.from and a.to == b.to end
--- 把 0~255 的字节按有符号 8 位解释，用于取得原版步进方向
local function toSignedByte(v)
  if (v & 0x80) ~= 0 then return v - 256 end
  return v
end
--- 原版以 $8000 为零点、红方求大黑方求小，故按行棋方比较 16 位分值
local function isBetterForSide(sideToMove, candidate, current)
  if sideToMove == FC_RED then return candidate > current end
  return candidate < current
end
--- 按行棋方判断候选分是否达到阈值（红方求大、黑方求小）
local function meetsThresholdForSide(sideToMove, candidate, threshold)
  if sideToMove == FC_RED then return candidate >= threshold end
  return candidate <= threshold
end

--- 棋子 ID 低 4 位对应的类别：0 将、1~2 车、3~4 炮、5~6 马、7~8 士、9~10 象、11~15 兵
local function pieceKind(pieceId)
  local lowBits = pieceId & 15
  if lowBits == KING then return KING end
  if lowBits <= 2 then return ROOK end
  if lowBits <= 4 then return CANNON end
  if lowBits <= 6 then return HORSE end
  if lowBits <= 8 then return ADVISOR end
  if lowBits <= 10 then return ELEPHANT end
  return 6 -- 兵
end

--- $8886：按 32 个原始棋子 ID 累加位置评分表，红方加、黑方减
local function txcEvaluate(position)
  local t = tables()
  local totalScore = 0
  for pieceId = 16, 47 do
    local square = position.squareOfPiece[pieceId]
    if isValidSquare(square) then
      totalScore = totalScore + ((pieceId < 32) and 1 or -1) * t.piece_square[pieceId - 16][square]
    end
  end
  return totalScore
end

--- $8049-$80FE：原版表格驱动的伪合法走法判定，含蹩马腿、塞象眼、炮架与九宫限制
local function txcPseudo(position, fromSquare, toSquare)
  if not isValidSquare(fromSquare) or not isValidSquare(toSquare) then return 0 end
  local t = tables()
  local movingPiece = position.board[fromSquare]
  local capturedPiece = position.board[toSquare]
  if movingPiece < 16 or movingPiece >= 48 or (movingPiece & capturedPiece & SIDE_FLIP) ~= 0 then return 0 end
  local squareDelta = (toSquare - fromSquare) & 0xff
  if (t.piece_mask[movingPiece - 16] & t.delta_mask[squareDelta]) ~= 0 then return 0 end
  local stepDelta = toSignedByte(t.step_table[squareDelta])
  local kind = pieceKind(movingPiece)
  if kind == KING then
    if capturedPiece ~= (movingPiece ~ SIDE_FLIP) then
      if (t.square_mask[toSquare] & ((movingPiece < 32) and 1 or 16)) == 0 then return 1 end
      return 0
    end
    -- 两将照面时可直吃对方将帅（继续按车路判定）
    local cursor = toSquare - stepDelta
    while cursor ~= fromSquare do
      if not isValidSquare(cursor) or position.board[cursor] ~= 0 then return 0 end
      cursor = cursor - stepDelta
    end
    return 1
  elseif kind == ROOK then
    local cursor = toSquare - stepDelta
    while cursor ~= fromSquare do
      if not isValidSquare(cursor) or position.board[cursor] ~= 0 then return 0 end
      cursor = cursor - stepDelta
    end
    return 1
  elseif kind == CANNON then
    local screenCount = 0
    local cursor = toSquare - stepDelta
    while cursor ~= fromSquare do
      if not isValidSquare(cursor) then return 0 end
      if position.board[cursor] ~= 0 then screenCount = screenCount + 1 end
      cursor = cursor - stepDelta
    end
    if screenCount == (((capturedPiece ~= 0) and 1) or 0) then return 1 end
    return 0
  elseif kind == HORSE then
    if position.board[(fromSquare + stepDelta) & 0xff] ~= 0 then return 0 end
    return 1
  elseif kind == ADVISOR then
    if (t.destination_mask[toSquare] & 16) == 0 then return 1 end
    return 0
  elseif kind == ELEPHANT then
    if (t.destination_mask[toSquare] & 32) == 0 and position.board[(fromSquare + stepDelta) & 0xff] == 0 then return 1 end
    return 0
  else
    if (t.destination_mask[toSquare] & ((movingPiece < 32) and 64 or 128)) == 0 then return 1 end
    return 0
  end
end

--- $8555：检查己方将帅是否被对方任一棋子攻击（含飞将）
local function txcInCheck(position, sideToMove)
  local kingSquare = position.squareOfPiece[sideToMove]
  if not isValidSquare(kingSquare) then return true end
  local opponentSide = sideToMove ~ SIDE_FLIP
  for pieceId = opponentSide, opponentSide + 15 do
    local fromSquare = position.squareOfPiece[pieceId]
    if isValidSquare(fromSquare) and txcPseudo(position, fromSquare, kingSquare) ~= 0 then return true end
  end
  return false
end

--- $B89C/$B97E：增量维护位置分、吃子与撤销，保留原版按行棋方选符号的行为
local function txcMake(position, move)
  local t = tables()
  local movingPiece = position.board[move.from]
  local capturedPiece = position.board[move.to]
  local scoreSign = (position.sideToMove == FC_RED) and 1 or -1
  local undo = {
    move = { from = move.from, to = move.to },
    movedPiece = movingPiece,
    capturedPiece = capturedPiece,
    score = position.score,
    recentMoves = {
      [0] = { move = { from = position.recentMoves[0].move.from, to = position.recentMoves[0].move.to },
              capturedPiece = position.recentMoves[0].capturedPiece },
      [1] = { move = { from = position.recentMoves[1].move.from, to = position.recentMoves[1].move.to },
              capturedPiece = position.recentMoves[1].capturedPiece },
    },
  }
  position.recentMoves[0] = position.recentMoves[1]
  position.recentMoves[1] = { move = { from = move.from, to = move.to }, capturedPiece = capturedPiece }
  if movingPiece ~= 0 then
    position.score = position.score + scoreSign * (
      t.piece_square[movingPiece - 16][move.to] - t.piece_square[movingPiece - 16][move.from]
    )
  end
  if capturedPiece ~= 0 then
    position.score = position.score + scoreSign * t.piece_square[capturedPiece - 16][move.to]
    position.squareOfPiece[capturedPiece] = 255
  end
  position.board[move.to] = movingPiece
  position.board[move.from] = 0
  if movingPiece ~= 0 then position.squareOfPiece[movingPiece] = move.to end
  position.sideToMove = position.sideToMove ~ SIDE_FLIP
  return undo
end

--- 撤销 txcMake 记录的走法，恢复棋盘、分数与最近着法
local function txcUnmake(position, undo)
  position.sideToMove = position.sideToMove ~ SIDE_FLIP
  position.score = undo.score
  position.recentMoves[0] = undo.recentMoves[0]
  position.recentMoves[1] = undo.recentMoves[1]
  position.board[undo.move.from] = undo.movedPiece
  position.board[undo.move.to] = undo.capturedPiece
  if undo.movedPiece ~= 0 then position.squareOfPiece[undo.movedPiece] = undo.move.from end
  if undo.capturedPiece ~= 0 then position.squareOfPiece[undo.capturedPiece] = undo.move.to end
end

--- $8701：按原版棋子与方向顺序生成合法着法，含直接吃将捷径与 80 着上限
local function txcGenerate(position)
  local legalMovesList = {}
  local sideToMove = position.sideToMove
  local opponentSide = sideToMove ~ SIDE_FLIP
  if not isValidSquare(position.squareOfPiece[sideToMove]) then return legalMovesList end
  -- 可直接吃将时立即返回该着法
  for pieceId = sideToMove, sideToMove + 15 do
    local fromSquare = position.squareOfPiece[pieceId]
    local kingSquare = position.squareOfPiece[opponentSide]
    if txcPseudo(position, fromSquare, kingSquare) ~= 0 then
      return { { from = fromSquare, to = kingSquare } }
    end
  end
  local t = tables()
  for pieceId = sideToMove, sideToMove + 15 do
    local fromSquare = position.squareOfPiece[pieceId]
    if isValidSquare(fromSquare) then
      local i = t.direction_index[pieceId - 16]
      while t.directions[i] ~= 0 do
        local stepDelta = toSignedByte(t.directions[i])
        local toSquare = fromSquare
        repeat
          toSquare = toSquare + stepDelta
          if not isValidSquare(toSquare) then break end
          if txcPseudo(position, fromSquare, toSquare) ~= 0 then
            local move = { from = fromSquare, to = toSquare }
            local undo = txcMake(position, move)
            local isLegal = not txcInCheck(position, sideToMove)
            txcUnmake(position, undo)
            if isLegal then
              legalMovesList[#legalMovesList + 1] = move
              if #legalMovesList == MAX_LEGAL_MOVES then return legalMovesList end
            end
          end
        until not (pieceKind(pieceId) == ROOK or pieceKind(pieceId) == CANNON)
        i = i + 1
      end
    end
  end
  return legalMovesList
end

--- 解析 FEN 到原版 108 格棋盘；同类棋子按从右往左分配原始 ID（$E1FD）
local function txcFromFen(fen)
  local position = {
    board = {}, squareOfPiece = {},
    sideToMove = FC_RED, score = 0,
    -- 修正 memset 清零缺陷：初始着法置为 NO_MOVE，避免格 0 被当作有效着法参与回退判定
    recentMoves = {
      [0] = { move = no_move(), capturedPiece = 0 },
      [1] = { move = no_move(), capturedPiece = 0 },
    },
  }
  for i = 0, 255 do position.board[i] = 255 end
  for i = 0, 47 do position.squareOfPiece[i] = 255 end
  for file = 0, 8 do for rank = 0, 9 do position.board[file * 12 + rank] = 0 end end

  local pieceCounts = { [0] = {}, [1] = {} }
  for team = 0, 1 do for kind = 0, 6 do pieceCounts[team][kind] = 0 end end
  local kindBaseIds = { [0] = 0, 1, 3, 5, 7, 9, 11 }
  local kindLimits  = { [0] = 1, 2, 2, 2, 2, 2, 5 }
  local letterToKind = { k = 0, r = 1, c = 2, n = 3, h = 3, a = 4, b = 5, e = 5, p = 6 }

  local parts = {}
  local trimmed = tostring(fen):match('^%s*(.-)%s*$')
  for tok in trimmed:gmatch('%S+') do parts[#parts + 1] = tok end
  local rows = {}
  local rest = parts[1] or ''
  while true do
    local a, b = rest:find('/', 1, true)
    if not a then rows[#rows + 1] = rest; break end
    rows[#rows + 1] = rest:sub(1, a - 1)
    rest = rest:sub(b + 1)
  end
  assert(#rows == 10, 'FEN 应有 10 行')

  local row = 0
  for _, text in ipairs(rows) do
    local file = 0
    for i = 1, #text do
      local ch = text:sub(i, i)
      assert(ch ~= '/', 'FEN 格式错误')
      if ch >= '1' and ch <= '9' then
        file = file + tonumber(ch)
        assert(file <= 9, 'FEN 行过长')
      else
        local lowercase = ch:lower()
        local kind = letterToKind[lowercase]
        assert(kind ~= nil, '非法 FEN 字符 ' .. ch)
        local teamIndex = (ch == lowercase) and 1 or 0
        assert(file < 9 and pieceCounts[teamIndex][kind] < kindLimits[kind], 'FEN 棋子数量非法')
        local pieceId = 16 + teamIndex * 16 + kindBaseIds[kind] + pieceCounts[teamIndex][kind]
        pieceCounts[teamIndex][kind] = pieceCounts[teamIndex][kind] + 1
        local square = file * 12 + (9 - row)
        position.board[square] = pieceId
        position.squareOfPiece[pieceId] = square
        file = file + 1
      end
    end
    assert(file == 9, 'FEN 行长度错误')
    row = row + 1
  end
  position.sideToMove = (parts[2] == 'b') and FC_BLACK or FC_RED

  -- 同类棋子原始 ID 从右往左编号，使棋子 ID 与走法生成顺序一致
  local initialSquares = {}
  for i = 0, 47 do initialSquares[i] = position.squareOfPiece[i] end
  for teamIndex = 0, 1 do
    for kind = 0, 6 do
      local count = pieceCounts[teamIndex][kind]
      for n = 0, count - 1 do
        local pieceId = 16 + teamIndex * 16 + kindBaseIds[kind] + n
        local originalId = 16 + teamIndex * 16 + kindBaseIds[kind] + count - 1 - n
        position.squareOfPiece[pieceId] = initialSquares[originalId]
        position.board[position.squareOfPiece[pieceId]] = pieceId
      end
    end
  end
  position.score = txcEvaluate(position)
  return position
end

-- ---- 搜索核心 ----

--- 搜索过程的工作状态，索引均为当前搜索层 ply
local function createSearchState(position)
  -- 修正 memset 清零缺陷：pv、triedMoves、killerMoves、moveHistory 全部以 NO_MOVE 初始化
  local state = {
    position = position,
    alphaBounds = {}, bestValues = {}, stage = {},
    principalVariations = {}, triedMoves = {}, killerMoves = {}, moveHistory = {},
    followPrincipalVariation = 0, nodes = 0,
  }
  for i = 0, 13 do state.alphaBounds[i] = 0; state.bestValues[i] = 0; state.stage[i] = 0 end
  for i = 0, MAX_PRINCIPAL_VARIATION_PLY - 1 do
    state.principalVariations[i] = {}
    for j = 0, 8 do state.principalVariations[i][j] = no_move() end
    state.triedMoves[i] = no_move()
    state.killerMoves[i] = { [0] = no_move(), [1] = no_move() }
  end
  for i = 0, 14 do state.moveHistory[i] = { move = no_move(), capturedPiece = 0 } end
  for i = 0, 1 do
    state.moveHistory[i] = {
      move = { from = position.recentMoves[i].move.from, to = position.recentMoves[i].move.to },
      capturedPiece = position.recentMoves[i].capturedPiece,
    }
  end
  return state
end

local searchNode, tryMoveInSearch, tryCapturesOnSquare, searchRoot, checkReversal

--- $B1FB/$B583：两层回退着法筛选，返回是否剪枝与当前搜索层 ply
checkReversal = function(state, sideToMove, ply, move)
  local previousMove = state.moveHistory[ply]
  local lastMove = state.moveHistory[ply + 1]
  local position = state.position
  if move.from ~= previousMove.move.to or move.to ~= previousMove.move.from or
     previousMove.capturedPiece ~= 0 or lastMove.capturedPiece ~= 0 then
    return false, ply
  end
  local lastPiece = position.board[lastMove.move.to]
  if lastPiece < 16 or lastPiece >= 48 then return false, ply end
  local t = tables()
  local mask = t.piece_mask[lastPiece - 16] & 0xc8
  if mask ~= 0 and (mask & 0x80) == 0 then
    if ((lastMove.move.to - lastMove.move.from) & 0xff) == ((sideToMove == FC_RED) and 1 or 255) then
      return false, ply
    end
  elseif (mask & 0x80) ~= 0 then
    local stepDelta = toSignedByte(t.step_table[(lastMove.move.from - lastMove.move.to) & 0xff])
    if position.board[(lastMove.move.to + stepDelta) & 0xff] ~= 0 then return false, ply end
  end
  local winningBound = (sideToMove == FC_RED)
    and (state.alphaBounds[ply + 1] >= 0x8000)
    or ((sideToMove ~= FC_RED) and (state.alphaBounds[ply + 1] < 0x8000))
  if winningBound then return true, ply end
  -- 临时把对方上一手棋子放回原格，测试旧格是否受攻击
  position.board[lastMove.move.from] = lastPiece
  position.board[lastMove.move.to] = 0
  local isAttacked = txcPseudo(position, move.from, lastMove.move.from)
  position.board[lastMove.move.to] = lastPiece
  position.board[lastMove.move.from] = 0
  -- 修正 $B1BC/$B544：排序层索引应为当前搜索层 ply，而非遗留的格号
  return isAttacked ~= 0, ply
end

--- $B27F/$B607：试走一步、按空窗或全窗口递归搜索，并更新 PV 与杀手着法
tryMoveInSearch = function(state, sideToMove, ply, remainingDepth, move, moveCategory)
  if (moveCategory == QUIET_MOVE or moveCategory == CAPTURE_MOVE) and ply < 8 and
     (isSameMove(move, state.killerMoves[ply][0]) or isSameMove(move, state.killerMoves[ply][1])) then
    return false
  end
  local orderingPly = ply
  if moveCategory == QUIET_MOVE or moveCategory == NORMAL_MOVE then
    local shouldReject, checkedPly = checkReversal(state, sideToMove, ply, move)
    orderingPly = checkedPly
    if shouldReject then return false end
  end
  local useScoutWindow = false
  if orderingPly < 7 and isValidSquare(state.triedMoves[orderingPly].from) then
    if isSameMove(move, state.triedMoves[orderingPly]) then return false end
    useScoutWindow = meetsThresholdForSide(
      sideToMove, state.bestValues[orderingPly], state.alphaBounds[orderingPly + 1]
    )
  end
  local position = state.position
  local undo = txcMake(position, move)
  state.moveHistory[ply + 2] = { move = move, capturedPiece = undo.capturedPiece }
  if state.stage[ply] < -16 and state.moveHistory[ply + 1].move.to ~= move.to and
     isValidSquare(position.squareOfPiece[sideToMove ~ SIDE_FLIP]) and
     txcPseudo(position, state.moveHistory[ply + 1].move.to, position.squareOfPiece[sideToMove]) ~= 0 then
    txcUnmake(position, undo)
    return false
  end
  if useScoutWindow then
    state.alphaBounds[orderingPly + 2] = mask16(
      state.alphaBounds[orderingPly + 1] + ((sideToMove == FC_RED) and 1 or -1)
    )
    searchNode(state, sideToMove ~ SIDE_FLIP, ply + 1, remainingDepth)
    if not isBetterForSide(sideToMove, state.bestValues[ply + 1], state.alphaBounds[ply + 1]) then
      txcUnmake(position, undo)
      return false
    end
  end
  state.alphaBounds[ply + 2] = state.alphaBounds[ply]
  searchNode(state, sideToMove ~ SIDE_FLIP, ply + 1, remainingDepth)
  txcUnmake(position, undo)
  if not isBetterForSide(sideToMove, state.bestValues[ply + 1], state.bestValues[ply]) then return false end
  state.bestValues[ply] = state.bestValues[ply + 1]
  if ply < 7 then
    state.principalVariations[ply][0] = move
    local index = 0
    repeat
      state.principalVariations[ply][index + 1] = state.principalVariations[ply + 1][index]
      index = index + 1
    until not (isValidSquare(state.principalVariations[ply + 1][index - 1].from) and index < 7 - ply)
  end
  if not isBetterForSide(sideToMove, state.bestValues[ply], state.alphaBounds[ply + 1]) then return false end
  if not meetsThresholdForSide(sideToMove, state.bestValues[ply], state.alphaBounds[ply]) then
    state.alphaBounds[ply + 1] = state.bestValues[ply]
    return false
  end
  if ply < 8 and state.stage[ply] >= 0 then
    if state.stage[ply] == 0 then state.killerMoves[ply][1] = state.killerMoves[ply][0] end
    if state.stage[ply] == 0 or not isValidSquare(state.killerMoves[ply][0].from) then
      state.killerMoves[ply][0] = move
    else
      state.killerMoves[ply][1] = move
    end
  end
  return true
end

--- $8DC7/$903B：按己方棋子 ID 倒序尝试吃指定目标格
tryCapturesOnSquare = function(state, sideToMove, ply, remainingDepth, toSquare)
  if not isValidSquare(toSquare) then return false end
  local position = state.position
  for pieceId = sideToMove + 15, sideToMove, -1 do
    local fromSquare = position.squareOfPiece[pieceId]
    if txcPseudo(position, fromSquare, toSquare) ~= 0 and
       tryMoveInSearch(state, sideToMove, ply, remainingDepth,
         { from = fromSquare, to = toSquare }, CAPTURE_MOVE) then
      return true
    end
  end
  return false
end

--- $92AF/$A211：红黑两路合并的搜索节点，按 PV、回吃、杀手、吃子、安静着法顺序尝试
searchNode = function(state, sideToMove, ply, remainingDepth)
  local position = state.position
  state.nodes = state.nodes + 1
  --- 当前局面评分加零点偏移并截成 16 位
  local function currentEvaluation() return mask16(position.score + ZERO_SCORE_OFFSET) end
  if ply >= MAX_SEARCH_PLY then
    state.bestValues[ply] = currentEvaluation()
    return
  end
  if ply < 8 then state.principalVariations[ply][0] = no_move() end
  if not isValidSquare(position.squareOfPiece[sideToMove]) then
    -- 修正 $A23C 的 SBC 未先置进位：将帅被吃时给出明确的败局分，
    -- 不再保留上轮遗留的低字节，仍按 ply 区分获胜快慢
    local highByte = (sideToMove == FC_RED) and (ply + 32) or (223 - ply)
    state.bestValues[ply] = mask16((highByte << 8) | (sideToMove == FC_RED and 0 or 0xff))
    return
  end
  state.bestValues[ply] = (sideToMove == FC_RED) and 0x1000 or 0xf000
  local lastDestination = state.moveHistory[ply + 1].move.to
  if txcPseudo(position, lastDestination, position.squareOfPiece[sideToMove]) ~= 0 then
    state.stage[ply] = -32 -- 被将军：选择性延伸，不减少剩余深度
  else
    remainingDepth = remainingDepth - 1
    if remainingDepth < 0 then
      local staticValue = currentEvaluation()
      if isBetterForSide(sideToMove, staticValue, state.alphaBounds[ply + 1]) then
        if meetsThresholdForSide(sideToMove, staticValue, state.alphaBounds[ply]) then
          state.bestValues[ply] = staticValue
          return
        end
        state.alphaBounds[ply + 1] = staticValue
      end
      state.bestValues[ply] = staticValue
    end
    state.stage[ply] = -1
  end
  if ply < 7 then
    state.triedMoves[ply] = no_move()
    if state.followPrincipalVariation ~= 0 then
      local previousPvMove = state.principalVariations[0][ply]
      if not isValidSquare(previousPvMove.from) then
        state.followPrincipalVariation = 0
      else
        if tryMoveInSearch(state, sideToMove, ply, remainingDepth,
          previousPvMove, PRINCIPAL_VARIATION_MOVE) then return end
        state.triedMoves[ply] = previousPvMove
      end
    end
  end
  -- 回吃上一手落子
  for pieceId = sideToMove, sideToMove + 15 do
    local fromSquare = position.squareOfPiece[pieceId]
    if txcPseudo(position, fromSquare, lastDestination) ~= 0 and
       tryMoveInSearch(state, sideToMove, ply, remainingDepth,
         { from = fromSquare, to = lastDestination }, PRINCIPAL_VARIATION_MOVE) then
      return
    end
  end
  -- 双杀手着法
  if ply < 8 and isValidSquare(state.killerMoves[ply][0].from) then
    for killerIndex = 0, 1 do
      local killerMove = state.killerMoves[ply][killerIndex]
      if isValidSquare(killerMove.from) and isValidSquare(killerMove.to) and
         (position.board[killerMove.from] & sideToMove) ~= 0 and killerMove.to ~= lastDestination and
         (position.board[killerMove.to] & sideToMove) == 0 and
         (position.board[killerMove.to] ~= 0 or remainingDepth >= 0) and
         txcPseudo(position, killerMove.from, killerMove.to) ~= 0 then
        if tryMoveInSearch(state, sideToMove, ply, remainingDepth, killerMove, NORMAL_MOVE) then return end
      end
      if killerIndex == 0 then state.stage[ply] = state.stage[ply] + 1 end
    end
  end
  state.stage[ply] = state.stage[ply] + 2
  local opponentSide = sideToMove ~ SIDE_FLIP
  -- 先吃将/车，再吃其余子（按被吃子价值倒序）
  for pieceId = opponentSide, opponentSide + 2 do
    if tryCapturesOnSquare(state, sideToMove, ply, remainingDepth, position.squareOfPiece[pieceId]) then return end
  end
  if remainingDepth < -2 and state.stage[ply] >= 0 then
    local fromSquare = state.moveHistory[ply].move.to
    if fromSquare ~= lastDestination then
      for pieceId = opponentSide + 3, opponentSide + 15 do
        local toSquare = position.squareOfPiece[pieceId]
        if toSquare ~= lastDestination and txcPseudo(position, fromSquare, toSquare) ~= 0 and
           tryMoveInSearch(state, sideToMove, ply, remainingDepth,
             { from = fromSquare, to = toSquare }, CAPTURE_MOVE) then
          return
        end
      end
    end
    return
  end
  for pieceId = opponentSide + 3, opponentSide + 15 do
    if tryCapturesOnSquare(state, sideToMove, ply, remainingDepth, position.squareOfPiece[pieceId]) then return end
  end
  if remainingDepth < 0 and state.stage[ply] >= 0 then return end
  -- 安静着法，保持原版顺序
  local t = tables()
  for pieceId = sideToMove, sideToMove + 15 do
    local fromSquare = position.squareOfPiece[pieceId]
    if isValidSquare(fromSquare) then
      local i = t.direction_index[pieceId - 16]
      while t.directions[i] ~= 0 do
        local stepDelta = toSignedByte(t.directions[i])
        local toSquare = fromSquare
        repeat
          toSquare = toSquare + stepDelta
          if not isValidSquare(toSquare) or position.board[toSquare] ~= 0 then break end
          if txcPseudo(position, fromSquare, toSquare) ~= 0 and
             tryMoveInSearch(state, sideToMove, ply, remainingDepth,
               { from = fromSquare, to = toSquare }, QUIET_MOVE) then
            return
          end
        until not (pieceKind(pieceId) == ROOK or pieceKind(pieceId) == CANNON)
        i = i + 1
      end
    end
  end
end

--- $869C：根节点先试上一轮主变化，再遍历根着法
searchRoot = function(state, rootMoves, remainingDepth)
  local sideToMove = state.position.sideToMove
  state.stage[0] = -1
  state.bestValues[0] = (sideToMove == FC_RED) and 0x1000 or 0xf000
  state.followPrincipalVariation = 0
  state.triedMoves[0] = no_move()
  local previousBest = state.principalVariations[0][0]
  if isValidSquare(previousBest.from) then
    state.followPrincipalVariation = 1
    tryMoveInSearch(state, sideToMove, 0, remainingDepth, previousBest, NORMAL_MOVE)
    state.triedMoves[0] = previousBest
  end
  for _, move in ipairs(rootMoves) do
    tryMoveInSearch(state, sideToMove, 0, remainingDepth, move, NORMAL_MOVE)
  end
end

--- $8597：迭代加深 + 50 单位窄窗口；depth 为原版菜单档位 1~4
local function txcSearch(position, depth)
  local result = { bestMove = no_move(), score = position.score, depth = 0, nodes = 0 }
  if depth < 1 or depth > 4 then return result end
  local state = createSearchState(position)
  local rootMoves = txcGenerate(position)
  if #rootMoves < 2 then
    if #rootMoves == 1 then result.bestMove = rootMoves[1] end
    return result
  end
  --- 重置迭代加深每轮使用的窗口边界
  local function resetBounds()
    state.alphaBounds[1] = (position.sideToMove == FC_RED) and 0x0f00 or 0xf100
    state.alphaBounds[0] = (position.sideToMove == FC_RED) and 0xf100 or 0x0f00
  end
  resetBounds()
  for iteration = 0, depth - 1 do
    local previousBound = state.alphaBounds[1]
    searchRoot(state, rootMoves, iteration)
    if previousBound == state.alphaBounds[1] then
      resetBounds()
      searchRoot(state, rootMoves, iteration)
    end
    result = {
      bestMove = { from = state.principalVariations[0][0].from, to = state.principalVariations[0][0].to },
      score = state.bestValues[0] - ZERO_SCORE_OFFSET,
      depth = iteration + 1,
      nodes = state.nodes,
    }
    state.alphaBounds[1] = mask16(
      state.bestValues[0] + ((position.sideToMove == FC_RED) and -50 or 50)
    )
  end
  return result
end

--- FC 坐标 file*12+rank（红方底线 rank=0）转本项目坐标 row*9+col（row 0 为黑方底线，1-based）
local function fcSquareToSquare(square)
  return (9 - (square % 12)) * 9 + math.floor(square / 12) + 1
end

--- 本项目 1-based 格号转 FC 坐标
local function squareToFcSquare(square)
  local zero = square - 1
  return (zero % 9) * 12 + (9 - math.floor(zero / 9))
end

M.FC_RED, M.FC_BLACK = FC_RED, FC_BLACK
M.DIFFICULTY_DEPTH = DIFFICULTY_DEPTH
M.txcEvaluate = txcEvaluate
M.txcPseudo = txcPseudo
M.txcInCheck = txcInCheck
M.txcMake = txcMake
M.txcUnmake = txcUnmake
M.txcGenerate = txcGenerate
M.txcFromFen = txcFromFen
M.txcSearch = txcSearch
M.fcSquareToSquare = fcSquareToSquare
M.squareToFcSquare = squareToFcSquare

return M
