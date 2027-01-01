// 围棋画布：在 19 路棋盘上渲染棋子与提子标记，并通过 CompanionCanvas 桥上报点按与操作。

/** 宿主窗口上注入的 CompanionCanvas 桥接口。 */
interface Window {
  onState?: (next: unknown) => void;
  CompanionCanvas: {
    send(args: Record<string, unknown>): void;
    close(): void;
    onState(fn: (next: unknown) => void): void;
  };
}

/** 棋盘状态：落子序列、最后一手、死子、数子结果与对局指标。 */
interface BoardState {
  board?: number[];
  last?: number;
  dead?: Record<string, boolean>;
  result?: { black: number; white: number } | null;
  over?: boolean;
  /** 玩家执棋方：1 黑、2 白。 */
  player_side?: number;
  /** 已走着法总数（含虚着）。 */
  move_count?: number;
  /** 当前行棋方：1 黑、2 白；终局时为 0。 */
  turn?: number;
  /** 提子数：black 为黑棋提掉的白子数，white 为白棋提掉的黑子数。 */
  captures?: { black?: number; white?: number };
  /** 白方贴目。 */
  komi?: number;
  /** 连续虚着次数。 */
  passes?: number;
  /** 已标记的死子数。 */
  dead_count?: number;
  /** 终局胜方：1 黑、2 白、0 或 draw 和棋、空串未终局。 */
  winner?: number | string;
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

const N = 19;
const MARGIN = 30;
const CELL = 20;
const LOGICAL_W = MARGIN * 2 + CELL * (N - 1);
const LOGICAL_H = LOGICAL_W;
const TAU = Math.PI * 2;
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

/** 画布 backing store 按设备像素比放大，避免 CSS 拉伸导致整张棋面发糊。 */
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

/** 按当前状态重绘棋盘、棋子、数子结果与底部按钮。 */
function draw(): void {
  ctx.setTransform(scale, 0, 0, scale, 0, 0);
  ctx.clearRect(0, 0, LOGICAL_W, LOGICAL_H);
  if (!state || !state.board_state) return;
  const bs = state.board_state;
  const board = bs.board || [];
  const last = Number(bs.last) || 0;
  const dead = bs.dead || {};
  ctx.fillStyle = '#F2D9A6'; ctx.fillRect(0, 0, LOGICAL_W, LOGICAL_H);
  ctx.strokeStyle = '#9B7B4A'; ctx.lineWidth = deviceLine / scale;
  for (let i = 0; i < N; i++) {
    const p = crisp(MARGIN + i * CELL);
    ctx.beginPath(); ctx.moveTo(crisp(MARGIN), p); ctx.lineTo(crisp(LOGICAL_W - MARGIN), p); ctx.stroke();
    ctx.beginPath(); ctx.moveTo(p, crisp(MARGIN)); ctx.lineTo(p, crisp(LOGICAL_H - MARGIN)); ctx.stroke();
  }
  ctx.fillStyle = '#7A5A2A'; ctx.font = '9px sans-serif'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
  [3, 9, 15].forEach((sr) => {
    [3, 9, 15].forEach((sc) => {
      ctx.beginPath(); ctx.arc(MARGIN + sc * CELL, MARGIN + sr * CELL, 2.2, 0, TAU); ctx.fill();
    });
  });
  for (let pos = 1; pos <= board.length; pos++) {
    const v = board[pos - 1];
    if (v !== 1 && v !== 2) continue;
    const r = Math.floor((pos - 1) / N);
    const c = (pos - 1) % N;
    const x = MARGIN + c * CELL;
    const y = MARGIN + r * CELL;
    const rad = CELL * 0.46;
    ctx.beginPath(); ctx.arc(x, y, rad, 0, TAU);
    ctx.fillStyle = v === 1 ? '#1A1A1A' : '#FFFFFF'; ctx.fill();
    ctx.strokeStyle = v === 1 ? '#000000' : '#888888'; ctx.lineWidth = 0.7; ctx.stroke();
    if (pos === last) {
      ctx.beginPath(); ctx.arc(x, y, CELL * 0.3, 0, TAU);
      ctx.strokeStyle = '#E23B3B'; ctx.lineWidth = 1.8; ctx.stroke();
    }
    if (dead[String(pos)]) {
      const d = CELL * 0.28;
      ctx.beginPath();
      ctx.moveTo(x - d, y - d); ctx.lineTo(x + d, y + d);
      ctx.moveTo(x - d, y + d); ctx.lineTo(x + d, y - d);
      ctx.strokeStyle = '#E23B3B'; ctx.lineWidth = 1.6; ctx.stroke();
    }
  }
  if (bs.result) {
    ctx.fillStyle = '#6B4A21'; ctx.font = '11px sans-serif';
    ctx.fillText('数子：黑 ' + bs.result.black + ' 目 / 白 ' + bs.result.white + ' 目（含贴目 6.5）',
      LOGICAL_W / 2, LOGICAL_H - 8);
  }
  if (tapFlash) {
    ctx.beginPath();
    ctx.arc(MARGIN + tapFlash.col * CELL, MARGIN + tapFlash.row * CELL, CELL * 0.55, 0, TAU);
    ctx.strokeStyle = 'rgba(226,59,59,.65)'; ctx.lineWidth = 2; ctx.stroke();
  }
  renderMetrics(bs);
  ['pass', 'undo'].forEach((id) => {
    el(id).style.display = bs.over ? 'none' : '';
  });
}

/** 棋色短名：1 黑、2 白。 */
function stoneName(side: number): string {
  return side === 1 ? '黑' : side === 2 ? '白' : '-';
}

/** 把棋盘状态里的对局指标写到棋盘上方的小格里；终局时显示胜负结果。 */
function renderMetrics(bs: BoardState): void {
  const caps = bs.captures || {};
  const over = bs.over === true;
  el('m-moves').textContent = String(bs.move_count || 0);
  if (over) {
    el('m-turn').textContent = '已终局';
  } else {
    const turn = Number(bs.turn) || 0;
    const who = turn !== 0 && turn === Number(bs.player_side) ? '你' : '对手';
    el('m-turn').textContent = turn === 0 ? '-' : who + '·' + stoneName(turn);
  }
  el('m-cap-black').textContent = String(caps.black || 0);
  el('m-cap-white').textContent = String(caps.white || 0);
  el('m-komi').textContent = String(bs.komi === undefined ? 6.5 : bs.komi);
  el('m-passes').textContent = String(bs.passes || 0);
  el('m-dead').textContent = String(bs.dead_count || 0);
  let result = '进行中';
  if (over) {
    const winner = bs.winner;
    if (winner === 0 || winner === '0' || winner === 'draw') result = '和棋';
    else if (winner === 1 || winner === '1') result = '黑胜';
    else if (winner === 2 || winner === '2') result = '白胜';
    else result = '已终局';
  }
  el('m-result').textContent = result;
}

/** 点按命中：吸附到最近交叉点，容差放宽到 0.8 格，边缘落子也能稳定识别。 */
function hitPoint(e: PointerEvent): { row: number; col: number } | null {
  const rect = cv.getBoundingClientRect();
  if (rect.width <= 0 || rect.height <= 0) return null;
  const x = (e.clientX - rect.left) * LOGICAL_W / rect.width;
  const y = (e.clientY - rect.top) * LOGICAL_H / rect.height;
  const col = Math.min(N - 1, Math.max(0, Math.round((x - MARGIN) / CELL)));
  const row = Math.min(N - 1, Math.max(0, Math.round((y - MARGIN) / CELL)));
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

['pass', 'undo'].forEach((id) => {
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
