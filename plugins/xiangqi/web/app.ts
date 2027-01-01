// 中国象棋画布：在 9x10 棋盘上渲染棋子、选中框与合法落点，并通过 CompanionCanvas 桥上报点按与操作。

/** 宿主窗口上注入的 CompanionCanvas 桥接口。 */
interface Window {
  onState?: (next: unknown) => void;
  CompanionCanvas: {
    send(args: Record<string, unknown>): void;
    close(): void;
    onState(fn: (next: unknown) => void): void;
  };
}

/** 棋盘状态：棋子排列、选中格、合法落点、最近一步与对局指标。 */
interface BoardState {
  board?: number[];
  selected?: number;
  legal_targets?: number[];
  last_from?: number;
  last_to?: number;
  over?: boolean;
  /** 玩家执棋方：0 红、1 黑（与规则层 RED / BLACK 一致）。 */
  player_side?: number;
  /** 已走着法总数。 */
  move_count?: number;
  /** 当前行棋方：0 红、1 黑。 */
  turn?: number;
  /** 当前行棋方是否被将军（终局时恒为 false）。 */
  in_check?: boolean;
  /** 盘面红方棋子数。 */
  red_count?: number;
  /** 盘面黑方棋子数。 */
  black_count?: number;
  /** 终局胜方：red、black、draw，空串未终局。 */
  winner?: string;
}

/** 面板文案与是否终局。 */
interface Panel {
  text?: string;
  done?: boolean;
}

/** 宿主推送给画布的完整插件状态。 */
interface PluginState {
  board_state?: BoardState;
  panel?: Panel;
}

const ROWS = 10;
const COLS = 9;
const MARGIN = 46;
const CELL = 46;
const LOGICAL_W = MARGIN * 2 + (COLS - 1) * CELL;
const LOGICAL_H = MARGIN * 2 + (ROWS - 1) * CELL;
const TAU = Math.PI * 2;
const NAMES: Record<number, string> = {
  1: '帅', 2: '仕', 3: '相', 4: '马', 5: '车', 6: '炮', 7: '兵',
  9: '将', 10: '士', 11: '象', 12: '马', 13: '车', 14: '炮', 15: '卒',
};
let state: PluginState | null = null;
let scale = 1;
let deviceLine = 1;
/** 点按即时反馈，让用户在宿主状态返回前就知道这一下已经命中。 */
let tapFlash: { row: number; col: number; at: number } | null = null;

/** 按 id 取页面节点，节点不存在时直接抛错。 */
function el<T extends HTMLElement>(id: string): T {
  const node = document.getElementById(id);
  if (!node) throw new Error('missing element: ' + id);
  return node as T;
}

const cv = el<HTMLCanvasElement>('board');
const maybeCtx = cv.getContext('2d');
if (!maybeCtx) throw new Error('2d context unavailable');
const ctx: CanvasRenderingContext2D = maybeCtx;

/** 把逻辑坐标对齐到物理像素中心，网格线不糊、不发虚。 */
function crisp(v: number): number {
  const d = v * scale;
  return (deviceLine % 2 === 1 ? Math.round(d) + 0.5 : Math.round(d)) / scale;
}

/** 画布 backing store 按设备像素比放大；左右留足棋子半径，避免最右列被裁掉。 */
function resizeCanvas(): void {
  const cssW = Math.max(1, cv.getBoundingClientRect().width || cv.clientWidth || LOGICAL_W);
  const dpr = Math.min(3, Math.max(1, window.devicePixelRatio || 1));
  const backW = Math.round(cssW * dpr);
  const backH = Math.round(backW * LOGICAL_H / LOGICAL_W);
  if (cv.width !== backW || cv.height !== backH) {
    cv.width = backW;
    cv.height = backH;
  }
  scale = backW / LOGICAL_W;
  deviceLine = Math.max(1, Math.round(scale));
  draw();
}

/** 动作经构建期内联的 CompanionCanvas 串行回传，避免连续伪导航被 WebView 丢掉。 */
function send(args: Record<string, unknown>): void {
  window.CompanionCanvas.send(args);
}

/** 请求宿主关闭当前画布。 */
function closeCanvas(): void {
  window.CompanionCanvas.close();
}

/** 画圆并按需填充、描边。 */
function circle(x: number, y: number, r: number, fill?: string | null, stroke?: string, lw?: number): void {
  ctx.beginPath(); ctx.arc(x, y, r, 0, TAU);
  if (fill) { ctx.fillStyle = fill; ctx.fill(); }
  if (stroke) { ctx.strokeStyle = stroke; ctx.lineWidth = lw || 1; ctx.stroke(); }
}

/** 把 1-based 格号转成棋盘逻辑坐标。 */
function posXY(sq: number): { x: number; y: number } {
  const i = sq - 1;
  return { x: MARGIN + (i % COLS) * CELL, y: MARGIN + Math.floor(i / COLS) * CELL };
}

/** 按当前状态重绘棋盘网格、棋子、标记与底部按钮。 */
function draw(): void {
  ctx.setTransform(scale, 0, 0, scale, 0, 0);
  ctx.clearRect(0, 0, LOGICAL_W, LOGICAL_H);
  if (!state || !state.board_state) return;
  const bs = state.board_state;
  const board = bs.board || [];
  ctx.fillStyle = '#F2D9A6'; ctx.fillRect(0, 0, LOGICAL_W, LOGICAL_H);
  ctx.strokeStyle = '#9B7B4A'; ctx.lineWidth = deviceLine / scale;
  for (let r = 0; r < ROWS; r++) {
    const y = crisp(MARGIN + r * CELL);
    ctx.beginPath(); ctx.moveTo(crisp(MARGIN), y);
    ctx.lineTo(crisp(MARGIN + (COLS - 1) * CELL), y); ctx.stroke();
  }
  for (let c = 0; c < COLS; c++) {
    const x = crisp(MARGIN + c * CELL);
    ctx.beginPath(); ctx.moveTo(x, crisp(MARGIN));
    ctx.lineTo(x, crisp(MARGIN + (ROWS - 1) * CELL)); ctx.stroke();
  }
  ctx.strokeStyle = '#7A5A2A'; ctx.lineWidth = 2 * deviceLine / scale;
  ctx.strokeRect(MARGIN, MARGIN, CELL * (COLS - 1), CELL * (ROWS - 1));
  [[0, 2], [7, 9]].forEach((p) => {
    ctx.beginPath();
    ctx.moveTo(MARGIN + 3 * CELL, MARGIN + p[0] * CELL);
    ctx.lineTo(MARGIN + 5 * CELL, MARGIN + p[1] * CELL);
    ctx.moveTo(MARGIN + 5 * CELL, MARGIN + p[0] * CELL);
    ctx.lineTo(MARGIN + 3 * CELL, MARGIN + p[1] * CELL);
    ctx.stroke();
  });
  ctx.fillStyle = '#9B7B4A'; ctx.font = '17px sans-serif'; ctx.textAlign = 'center';
  ctx.fillText('楚 河', MARGIN + 2 * CELL, MARGIN + 4.5 * CELL + 6);
  ctx.fillText('漢 界', MARGIN + 6 * CELL, MARGIN + 4.5 * CELL + 6);
  const lastFrom = Number(bs.last_from) || 0;
  const lastTo = Number(bs.last_to) || 0;
  if (lastFrom) {
    const f = posXY(lastFrom);
    circle(f.x, f.y, CELL * 0.12, '#E23B3B');
  }
  (bs.legal_targets || []).forEach((sq) => {
    const t = posXY(sq);
    circle(t.x, t.y, CELL * 0.10, 'rgba(30,136,229,.55)');
  });
  for (let sq = 1; sq <= board.length; sq++) {
    const p = board[sq - 1];
    if (!p) continue;
    const pt = posXY(sq);
    const red = p >= 1 && p <= 7;
    circle(pt.x, pt.y, CELL * 0.42, red ? '#FBE9E7' : '#E8EAF0',
      red ? '#C0392B' : '#2C3E50', 2);
    circle(pt.x, pt.y, CELL * 0.34, null, red ? '#C0392B' : '#2C3E50', 0.8);
    ctx.fillStyle = red ? '#A5281B' : '#1F2A38';
    ctx.font = 'bold 19px sans-serif'; ctx.textBaseline = 'middle';
    ctx.fillText(NAMES[p] || '?', pt.x, pt.y + 1);
    if (sq === lastTo) circle(pt.x, pt.y, CELL * 0.46, null, '#E23B3B', 2);
    if (sq === (Number(bs.selected) || 0) && sq > 0) {
      ctx.strokeStyle = '#1E88E5'; ctx.lineWidth = 2.5;
      ctx.strokeRect(pt.x - CELL * 0.5, pt.y - CELL * 0.5, CELL, CELL);
    }
  }
  if (tapFlash) {
    const f = posXY((tapFlash.row * COLS + tapFlash.col) + 1);
    circle(f.x, f.y, CELL * 0.48, null, 'rgba(226,59,59,.65)', 2);
  }
  renderMetrics(bs);
  ['draw', 'resign'].forEach((id) => {
    el(id).style.display = bs.over ? 'none' : '';
  });
}

/** 棋色短名：0 红、1 黑（与规则层 RED / BLACK 一致）。 */
function sideName(side: number): string {
  return side === 0 ? '红' : side === 1 ? '黑' : '-';
}

/** 把 1-based 格号转成列字母加行号，例如 h7。 */
function sqText(sq: number): string {
  const i = sq - 1;
  return 'abcdefghi'[i % COLS] + String(Math.floor(i / COLS));
}

/** 把棋盘状态里的对局指标写到棋盘上方的小格里；终局时显示胜负结果。 */
function renderMetrics(bs: BoardState): void {
  const over = bs.over === true;
  const playerSide = typeof bs.player_side === 'number' ? bs.player_side : -1;
  el('m-moves').textContent = String(bs.move_count || 0);
  if (over) {
    el('m-turn').textContent = '已终局';
  } else {
    const turn = typeof bs.turn === 'number' ? bs.turn : -1;
    const who = turn >= 0 && turn === playerSide ? '你' : '对手';
    el('m-turn').textContent = turn < 0 ? '-' : who + '·' + sideName(turn);
  }
  el('m-side').textContent = playerSide < 0 ? '-' : sideName(playerSide);
  el('m-check').textContent = over ? '-' : (bs.in_check === true ? '将军' : '无');
  el('m-red').textContent = String(bs.red_count || 0);
  el('m-black').textContent = String(bs.black_count || 0);
  const from = Number(bs.last_from) || 0;
  const to = Number(bs.last_to) || 0;
  el('m-last').textContent = (from >= 1 && to >= 1) ? sqText(from) + '→' + sqText(to) : '-';
  let result = '进行中';
  if (over) {
    if (bs.winner === 'draw') result = '和棋';
    else if (bs.winner === 'red') result = '红胜';
    else if (bs.winner === 'black') result = '黑胜';
    else result = '已终局';
  }
  el('m-result').textContent = result;
}

/** 点按命中：吸附到最近交叉点，容差放宽到 0.8 格，边缘棋子也能稳定选中。 */
function hitPoint(e: PointerEvent): { row: number; col: number } | null {
  const rect = cv.getBoundingClientRect();
  if (rect.width <= 0 || rect.height <= 0) return null;
  const x = (e.clientX - rect.left) * LOGICAL_W / rect.width;
  const y = (e.clientY - rect.top) * LOGICAL_H / rect.height;
  const col = Math.min(COLS - 1, Math.max(0, Math.round((x - MARGIN) / CELL)));
  const row = Math.min(ROWS - 1, Math.max(0, Math.round((y - MARGIN) / CELL)));
  return Math.hypot(x - (MARGIN + col * CELL), y - (MARGIN + row * CELL)) <= CELL * 0.8
    ? { row, col } : null;
}

cv.addEventListener('pointerdown', (e: PointerEvent) => {
  if (e.pointerType === 'mouse' && e.button !== 0) return;
  if (!state || (state.panel && state.panel.done)) return;
  const hit = hitPoint(e);
  if (!hit) return;
  e.preventDefault();
  tapFlash = { row: hit.row, col: hit.col, at: Date.now() };
  draw();
  setTimeout(() => {
    if (tapFlash && Date.now() - tapFlash.at >= 200) { tapFlash = null; draw(); }
  }, 220);
  send({ action: 'tap', row: hit.row, col: hit.col });
});

['draw', 'resign'].forEach((id) => {
  el(id).addEventListener('click', () => send({ action: id }));
});
el('exit').addEventListener('click', closeCanvas);
window.addEventListener('resize', resizeCanvas);
if (typeof ResizeObserver !== 'undefined') new ResizeObserver(resizeCanvas).observe(cv);
resizeCanvas();

window.CompanionCanvas.onState((next: unknown): void => {
  try {
    state = JSON.parse(typeof next === 'string' ? next : JSON.stringify(next)) as PluginState;
  } catch (_) {
    return;
  }
  draw();
});
