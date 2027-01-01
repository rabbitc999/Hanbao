// 纪念日画布：展示纪念日与待办清单，并通过 CompanionCanvas 桥提交增删改操作。

/** 单个纪念日条目。 */
interface Anniversary {
  id: string;
  title: string;
  date: string;
  repeat_yearly: boolean;
  note: string;
  days_left: number;
  years: number;
}

/** 单个待办条目。 */
interface TodoItem {
  id: string;
  title: string;
  due: string;
  anniversary_id: string;
  note: string;
  done: boolean;
  days_left: number | null;
}

/** 画布所需的纪念日状态快照。 */
interface AnniversaryState {
  today: string;
  remind_days: number;
  anniversaries: Anniversary[];
  todos: TodoItem[];
  summary: string;
  pending_todos: number;
  notice?: string;
}

/** 宿主注入的 CompanionCanvas 串行桥。 */
interface Bridge {
  send(args: Record<string, unknown>): void;
  close(): void;
  onState(fn: (next: unknown) => void): void;
}

var bridge = (window as unknown as { CompanionCanvas: Bridge }).CompanionCanvas;

/** 按 id 取页面节点。 */
function el(id: string): HTMLElement {
  return document.getElementById(id) as HTMLElement;
}

/** 转义文本中的 HTML 特殊字符，供拼接 innerHTML 前使用。 */
function esc(s: unknown): string {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

/** 非数组输入回退为空数组。 */
function arr<T>(v: unknown): T[] {
  return Array.isArray(v) ? (v as T[]) : [];
}

/** 把剩余天数转成可读文案。 */
function daysText(left: number): string {
  if (left === 0) return '就是今天';
  if (left > 0) return '还有 ' + left + ' 天';
  return '已过去 ' + (-left) + ' 天';
}

/** 校验 YYYY-MM-DD 或 YYYY/MM/DD 日期是否真实存在。 */
function validDate(s: string): boolean {
  var m = /^(\d{4})[-/](\d{2})[-/](\d{2})$/.exec(s);
  if (!m) return false;
  var y = Number(m[1]), mo = Number(m[2]), d = Number(m[3]);
  if (y < 1900 || y > 2199 || mo < 1 || mo > 12 || d < 1) return false;
  var days = [31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
  if (mo === 2 && ((y % 4 === 0 && y % 100 !== 0) || y % 400 === 0)) days[1] = 29;
  return d <= days[mo - 1];
}

/** 把斜杠日期规范成连字符格式。 */
function isoDate(s: string): string {
  return s.replace(/\//g, '-');
}

/** 渲染纪念日列表，并同步待办表单里的关联下拉框。 */
function renderAnniversaries(items: Anniversary[]): void {
  el('ann-count').textContent = items.length ? '(' + items.length + ')' : '';
  el('tab-ann-count').textContent = items.length ? '(' + items.length + ')' : '';
  var box = el('ann-list');
  if (!items.length) {
    box.innerHTML = '<div class="empty">还没有纪念日，在上面添一个吧。</div>';
  } else {
    box.innerHTML = items.map(function (a) {
      var pill = a.days_left >= 0 && a.days_left <= 30
        ? '<span class="pill">' + esc(daysText(a.days_left)) + '</span>'
        : '<span class="pill soft">' + esc(daysText(a.days_left)) + '</span>';
      var meta = pill + esc(a.date) + (a.repeat_yearly ? ' · 每年' : ' · 仅一次') +
        (a.years > 0 && a.days_left >= 0 ? ' · 第 ' + a.years + ' 年' : '') +
        (a.note ? ' · ' + esc(a.note) : '');
      return '<div class="item"><div class="item-main"><div class="item-title">' + esc(a.title) +
        '</div><div class="item-meta">' + meta + '</div></div><div class="item-ops">' +
        '<button type="button" class="op del" data-kind="ann-del" data-id="' + esc(a.id) + '">删除</button>' +
        '</div></div>';
    }).join('');
  }
  var sel = document.getElementById('todo-link') as HTMLSelectElement;
  var current = sel.value;
  sel.innerHTML = '<option value="">不关联纪念日</option>' + items.map(function (a) {
    return '<option value="' + esc(a.id) + '">' + esc(a.title) + '</option>';
  }).join('');
  sel.value = current;
  if (sel.value !== current) sel.value = '';
}

/** 渲染待办列表及未完成计数。 */
function renderTodos(items: TodoItem[]): void {
  var undone = items.filter(function (t) { return !t.done; }).length;
  el('todo-count').textContent = items.length ? '(' + undone + ' 项待完成)' : '';
  el('tab-todo-count').textContent = items.length ? '(' + undone + ')' : '';
  var box = el('todo-list');
  if (!items.length) {
    box.innerHTML = '<div class="empty">还没有待办，可以写点要准备的事。</div>';
    return;
  }
  box.innerHTML = items.map(function (t) {
    var when = t.due ? (t.days_left != null ? daysText(t.days_left) : esc(t.due)) : '不限日期';
    var meta = esc(when) + (t.note ? ' · ' + esc(t.note) : '');
    return '<div class="item' + (t.done ? ' done' : '') + '"><div class="item-main">' +
      '<div class="item-title">' + esc(t.title) + '</div><div class="item-meta">' + meta + '</div></div>' +
      '<div class="item-ops">' +
      '<button type="button" class="op" data-kind="todo-toggle" data-id="' + esc(t.id) +
      '" data-done="' + (t.done ? 'false' : 'true') + '">' + (t.done ? '恢复' : '完成') + '</button>' +
      '<button type="button" class="op del" data-kind="todo-del" data-id="' + esc(t.id) + '">删除</button>' +
      '</div></div>';
  }).join('');
}

/** 切换顶部 Tab：同步按钮选中态与两个面板的显隐。 */
function switchTab(next: 'ann' | 'todo'): void {
  (document.querySelectorAll('.tab') as NodeListOf<HTMLButtonElement>).forEach(function (btn) {
    var on = btn.getAttribute('data-tab') === next;
    btn.classList.toggle('active', on);
    btn.setAttribute('aria-selected', on ? 'true' : 'false');
  });
  el('panel-ann').hidden = next !== 'ann';
  el('panel-todo').hidden = next !== 'todo';
}

(document.querySelectorAll('.tab') as NodeListOf<HTMLButtonElement>).forEach(function (btn) {
  btn.addEventListener('click', function () {
    switchTab(btn.getAttribute('data-tab') === 'todo' ? 'todo' : 'ann');
  });
});

/** 接收宿主推送的状态并重绘页面，无状态时保持原样。 */
function render(next: unknown): void {
  var obj = next as { anniversary_state?: AnniversaryState; panel?: { text?: string } } | null;
  var state = obj && obj.anniversary_state;
  if (!state) return;
  el('summary').textContent = state.summary || (obj && obj.panel && obj.panel.text) || '';
  if (state.notice) alert(state.notice);
  renderAnniversaries(arr<Anniversary>(state.anniversaries));
  renderTodos(arr<TodoItem>(state.todos));
}

(document.getElementById('ann-form') as HTMLFormElement).addEventListener('submit', function (e) {
  e.preventDefault();
  var title = (document.getElementById('ann-title') as HTMLInputElement).value.trim();
  var date = (document.getElementById('ann-date') as HTMLInputElement).value;
  var repeat = (document.getElementById('ann-repeat') as HTMLInputElement).checked;
  var note = (document.getElementById('ann-note') as HTMLInputElement).value.trim();
  if (!title) { alert('请填写纪念日名称。'); return; }
  if (!validDate(date)) { alert('日期请按 2025/12/18 或 2026-05-20 这样的格式填写。'); return; }
  bridge.send({ action: 'anniversary_add', title: title, date: isoDate(date), repeat_yearly: repeat, note: note });
  (document.getElementById('ann-title') as HTMLInputElement).value = '';
  (document.getElementById('ann-date') as HTMLInputElement).value = '';
  (document.getElementById('ann-note') as HTMLInputElement).value = '';
});

(document.getElementById('todo-form') as HTMLFormElement).addEventListener('submit', function (e) {
  e.preventDefault();
  var title = (document.getElementById('todo-title') as HTMLInputElement).value.trim();
  var due = (document.getElementById('todo-due') as HTMLInputElement).value.trim();
  var link = (document.getElementById('todo-link') as HTMLSelectElement).value;
  var note = (document.getElementById('todo-note') as HTMLInputElement).value.trim();
  if (!title) { alert('请填写待办内容。'); return; }
  if (due && !validDate(due)) { alert('截止日期请按 2025/12/18 或 2026-05-20 这样的格式填写，或留空。'); return; }
  bridge.send({ action: 'todo_add', title: title, due: due ? isoDate(due) : '', anniversary_id: link, note: note });
  (document.getElementById('todo-title') as HTMLInputElement).value = '';
  (document.getElementById('todo-due') as HTMLInputElement).value = '';
  (document.getElementById('todo-note') as HTMLInputElement).value = '';
});

document.body.addEventListener('click', function (e) {
  var target = e.target as HTMLElement;
  var btn = target.closest('button[data-kind]') as HTMLButtonElement | null;
  if (!btn) return;
  var kind = btn.getAttribute('data-kind');
  var id = btn.getAttribute('data-id') || '';
  if (kind === 'ann-del') bridge.send({ action: 'anniversary_delete', id: id });
  else if (kind === 'todo-del') bridge.send({ action: 'todo_delete', id: id });
  else if (kind === 'todo-toggle') bridge.send({ action: 'todo_done', id: id, done: btn.getAttribute('data-done') === 'true' });
});

el('notify-now').addEventListener('click', function () {
  bridge.send({ action: 'notify_now' });
});
el('exit').addEventListener('click', function () {
  bridge.close();
});

bridge.onState(render);
