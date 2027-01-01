// 出行服务画布：路线、地铁、站点与天气四个 Tab 卡片；地铁站名与线路名支持输入时自动补全。
// 通过 CompanionCanvas 桥直连分发 run / suggest 动作，结果经 window.onState 回填 travel_state。

/** 支持地铁数据的城市列表。 */
var CITIES = [
  '北京', '上海', '广州', '深圳', '东莞', '佛山', '南京', '合肥', '天津',
  '徐州', '成都', '苏州', '郑州', '重庆', '杭州', '武汉', '西安', '哈尔滨',
];

/** 站名与线路补全字段配置。 */
interface SuggestField {
  input: string;
  box: string;
  city: string;
  kind: string;
}

var SUGGEST_FIELDS: Record<string, SuggestField> = {
  'metro-from': { input: 'metro-from', box: 'sugs-metro-from', city: 'metro-city', kind: 'station' },
  'metro-to': { input: 'metro-to', box: 'sugs-metro-to', city: 'metro-city', kind: 'station' },
  'info-query': { input: 'info-query', box: 'sugs-info-query', city: 'info-city', kind: 'info' },
};

/** 画布状态里的配置回显。 */
interface TravelConfig {
  default_mode?: string;
  default_city?: string;
  city?: string;
  prefer?: string;
  depart_time?: string;
  has_amap_key?: boolean;
}

/** 画布状态里的上次结果。 */
interface LastResult {
  tool: string;
  ok: boolean;
  error?: string;
  data?: Record<string, any>;
}

/** 画布状态里的补全响应。 */
interface SuggestResult {
  field: string;
  request_id: string;
  city?: string;
  error?: string;
  items?: string[];
}

/** 宿主回传的画布状态。 */
interface TravelState {
  config?: TravelConfig;
  last?: LastResult;
  suggest?: SuggestResult;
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

/** 取输入框或下拉框的文本并去掉首尾空白。 */
function inputValue(id: string): string {
  var node = document.getElementById(id) as HTMLInputElement | HTMLSelectElement | null;
  return node ? String(node.value || '').trim() : '';
}

/** 切换顶部 Tab，同步选中态与面板显隐。 */
function switchTab(next: string): void {
  (document.querySelectorAll('.tab') as NodeListOf<HTMLButtonElement>).forEach(function (btn) {
    var on = btn.getAttribute('data-tab') === next;
    btn.classList.toggle('active', on);
    btn.setAttribute('aria-selected', on ? 'true' : 'false');
  });
  (document.querySelectorAll('.panel') as NodeListOf<HTMLElement>).forEach(function (panel) {
    var key = (panel.id || '').replace('panel-', '');
    panel.hidden = key !== next;
  });
}

/** 给城市下拉框填充可选项：首项留空表示自动。 */
function fillCitySelect(id: string): void {
  var sel = document.getElementById(id) as HTMLSelectElement | null;
  if (!sel) return;
  var html = '<option value="">自动（跟随设置或定位）</option>';
  CITIES.forEach(function (city) {
    html += '<option value="' + esc(city) + '">' + esc(city) + '</option>';
  });
  sel.innerHTML = html;
}

// ---- 站名自动补全 ----

/** 每个补全字段最近一次请求的编号，用来丢弃过期响应。 */
var pendingSuggest: Record<string, string> = {};
/** 补全输入框最近一次聚焦时是否跳过请求（选中建议后避免立刻重新弹出）。 */
var suppressUntil: Record<string, number> = {};
/** 各字段的防抖定时器。 */
var suggestTimers: Record<string, number> = {};
/** 请求序号。 */
var requestSeq = 0;
/** 当前聚焦的补全输入字段，失焦后的迟到响应不再弹出列表。 */
var focusedField = '';

/** 隐藏某个字段的补全列表。 */
function hideSuggest(field: string): void {
  var cfg = SUGGEST_FIELDS[field];
  if (!cfg) return;
  var box = document.getElementById(cfg.box);
  if (box) box.hidden = true;
}

/** 隐藏全部补全列表。 */
function hideAllSuggest(): void {
  Object.keys(SUGGEST_FIELDS).forEach(hideSuggest);
}

/** 取补全字段对应的查询类型。 */
function suggestKindOf(field: string): string {
  var cfg = SUGGEST_FIELDS[field];
  if (!cfg) return 'station';
  if (cfg.kind !== 'info') return cfg.kind;
  var kind = inputValue('info-kind');
  if (kind === 'line') return 'line';
  if (kind === 'station') return 'station';
  return 'auto';
}

/** 向宿主请求某个字段的补全候选。 */
function requestSuggest(field: string): void {
  var cfg = SUGGEST_FIELDS[field];
  if (!cfg) return;
  if (Date.now() < (suppressUntil[field] || 0)) return;
  if (field === 'info-query' && inputValue('info-kind') === 'network') {
    hideSuggest(field);
    return;
  }
  var input = document.getElementById(cfg.input) as HTMLInputElement | null;
  var citySel = document.getElementById(cfg.city) as HTMLSelectElement | null;
  if (!input) return;
  requestSeq += 1;
  var rid = field + '-' + requestSeq;
  pendingSuggest[field] = rid;
  var payload: Record<string, unknown> = {
    action: 'suggest',
    field: field,
    request_id: rid,
    query: input.value,
    kind: suggestKindOf(field),
  };
  var city = citySel ? String(citySel.value || '') : '';
  if (city) payload.city = city;
  bridge.send(payload);
}

/** 防抖后发起补全请求。 */
function scheduleSuggest(field: string, immediate: boolean): void {
  var cfg = SUGGEST_FIELDS[field];
  if (!cfg) return;
  var timer = suggestTimers[field];
  if (timer) window.clearTimeout(timer);
  if (immediate) {
    requestSuggest(field);
    return;
  }
  suggestTimers[field] = window.setTimeout(function () {
    requestSuggest(field);
  }, 180);
}

/** 渲染补全响应；过期响应直接丢弃。 */
function onSuggest(sug: SuggestResult | undefined): void {
  if (!sug || !sug.field) return;
  var field = sug.field;
  if (pendingSuggest[field] !== sug.request_id) return;
  if (focusedField !== field) return;
  var cfg = SUGGEST_FIELDS[field];
  if (!cfg) return;
  var box = document.getElementById(cfg.box);
  if (!box) return;
  if (sug.error) {
    box.innerHTML = '<div class="sugs-error">' + esc(sug.error) + '</div>';
    box.hidden = false;
    return;
  }
  var items = Array.isArray(sug.items) ? sug.items : [];
  if (!items.length) {
    box.innerHTML = '';
    box.hidden = true;
    return;
  }
  box.innerHTML = items.map(function (name) {
    return '<button type="button" class="sug" data-field="' + esc(field) +
      '" data-value="' + esc(name) + '">' + esc(name) + '</button>';
  }).join('');
  box.hidden = false;
}

// ---- 结果渲染 ----

/** 生成一个指标块。 */
function metric(value: string, label: string): string {
  return '<div class="metric"><b>' + esc(value) + '</b><span>' + esc(label) + '</span></div>';
}

/** 生成一行键值对，空值返回空串。 */
function kvRow(label: string, value: unknown): string {
  if (value == null || value === '') return '';
  return '<dt>' + esc(label) + '</dt><dd>' + esc(value) + '</dd>';
}

/** 渲染高德路线结果。 */
function renderAmapRoute(box: HTMLElement, data: Record<string, any>): void {
  var modeNames: Record<string, string> = {
    driving: '驾车', walking: '步行', bicycling: '骑行', transit: '公交',
  };
  var html = '<div class="result-head">高德路线 · 结果</div>';
  html += '<div class="route-line">' + esc(data.origin) + ' → ' + esc(data.destination) +
    '（' + esc(modeNames[data.mode] || data.mode || '') + '）</div>';
  html += '<div class="metrics">' + metric(String(data.distance_km ?? '-'), '公里') +
    metric(String(data.duration_min ?? '-'), '分钟') + '</div>';
  var steps = Array.isArray(data.steps) ? data.steps : [];
  if (steps.length) {
    html += '<ul class="steps">' + steps.map(function (s: unknown, i: number) {
      return '<li class="step"><span class="step-badge">步骤 ' + (i + 1) + '</span>' +
        '<span class="step-main">' + esc(s) + '</span></li>';
    }).join('') + '</ul>';
  }
  box.innerHTML = html;
}

/** 渲染地铁规划结果。 */
function renderMetroRoute(box: HTMLElement, data: Record<string, any>): void {
  var html = '<div class="result-head">地铁规划 · 结果</div>';
  html += '<div class="route-line">' + (data.city ? esc(data.city) + ' · ' : '') +
    esc(data.from) + ' → ' + esc(data.to) + '</div>';
  html += '<div class="metrics">' + metric(String(data.minutes ?? '-'), '分钟') +
    metric('换乘 ' + String(data.transfers ?? 0), '次') +
    metric(String(data.distance_km ?? '-'), '公里') + '</div>';
  if (data.guide) html += '<div class="route-text">' + esc(data.guide) + '</div>';
  var steps = Array.isArray(data.steps) ? data.steps : [];
  if (steps.length) {
    html += '<ul class="steps">' + steps.map(function (s: Record<string, any>) {
      if (s.kind === 'walk') {
        return '<li class="step"><span class="step-badge walk">步行</span>' +
          '<span class="step-main">' + esc(s.from) + ' → ' + esc(s.to) + '，约 ' +
          esc(s.minutes) + ' 分钟' + (s.note ? '（' + esc(s.note) + '）' : '') + '</span></li>';
      }
      return '<li class="step"><span class="step-badge">' + esc(s.line || '地铁') + '</span>' +
        '<span class="step-main">' + esc(s.from) + ' → ' + esc(s.to) +
        (s.direction ? '（往 ' + esc(s.direction) + ' 方向）' : '') +
        '，' + esc(s.stops) + ' 站，约 ' + esc(s.minutes) + ' 分钟</span></li>';
    }).join('') + '</ul>';
  }
  var tb = data.time_breakdown;
  if (tb && typeof tb === 'object') {
    var kv = kvRow('乘车', tb.train_min != null ? tb.train_min + ' 分钟' : '') +
      kvRow('换乘步行', tb.transfer_walk_min != null ? tb.transfer_walk_min + ' 分钟' : '') +
      kvRow('候车', tb.wait_min != null ? tb.wait_min + ' 分钟' : '') +
      kvRow('停站', tb.dwell_min != null ? tb.dwell_min + ' 分钟' : '') +
      kvRow('进出站', tb.entry_min != null ? tb.entry_min + ' 分钟' : '');
    if (kv) html += '<dl class="kv">' + kv + '</dl>';
  }
  box.innerHTML = html;
}

/** 渲染地铁站点与线路信息结果。 */
function renderMetroInfo(box: HTMLElement, data: Record<string, any>): void {
  var kind = data.kind || '';
  var title = kind === 'station' ? '站点信息' : (kind === 'line' ? '线路信息' : '线网概览');
  var html = '<div class="result-head">' + esc(title) + (data.city ? ' · ' + esc(data.city) : '') + '</div>';
  if (data.text) html += '<div class="route-text">' + esc(data.text) + '</div>';
  if (kind === 'line') {
    var open = Array.isArray(data.open) ? data.open.join(' - ') : '';
    var terminals = Array.isArray(data.terminals) ? data.terminals.join('；') : '';
    var kv = kvRow('编组', data.formation) +
      kvRow('最高时速', data.speed ? data.speed + ' km/h' : '') +
      kvRow('开通年份', data.year) +
      kvRow('运营时间', open) +
      kvRow('站数', data.station_count) +
      kvRow('交路', terminals) +
      kvRow('运营方', data.operator);
    if (kv) html += '<dl class="kv">' + kv + '</dl>';
  }
  if (kind === 'network') {
    var lines = Array.isArray(data.lines) ? data.lines : [];
    if (lines.length) {
      html += '<div class="chips">' + lines.map(function (name: unknown) {
        return '<span class="chip">' + esc(name) + '</span>';
      }).join('') + '</div>';
    }
  }
  box.innerHTML = html;
}

/** 渲染城市天气结果。 */
function renderCityWeather(box: HTMLElement, data: Record<string, any>): void {
  var html = '<div class="result-head">城市天气 · 结果</div>';
  html += '<div class="route-line">' + esc(data.location || data.city || '') + '</div>';
  var cur = data.current;
  if (cur && typeof cur === 'object') {
    html += '<div class="current-weather"><span class="current-temp">' +
      esc(cur.temperature_c) + '°C</span><span class="current-desc">' + esc(cur.weather) +
      ' · 体感 ' + esc(cur.apparent_c) + '°C</span></div>';
    html += '<dl class="kv">' + kvRow('湿度', cur.humidity != null ? cur.humidity + '%' : '') +
      kvRow('风速', cur.wind_kmh != null ? cur.wind_kmh + ' km/h' : '') +
      kvRow('降水', cur.precipitation_mm != null ? cur.precipitation_mm + ' mm' : '') +
      kvRow('数据时间', String(cur.time || '').replace('T', ' ')) + '</dl>';
  }
  var daily = Array.isArray(data.daily) ? data.daily : [];
  if (daily.length) {
    html += '<div class="day-list">' + daily.map(function (d: Record<string, any>) {
      var date = String(d.date || '');
      var rain = d.precipitation_probability != null
        ? ' · 降水 ' + esc(d.precipitation_probability) + '%' : '';
      return '<div class="day"><span class="day-date">' + esc(date.slice(5)) + '</span>' +
        '<span class="day-weather">' + esc(d.weather) + '</span>' +
        '<span class="day-temp">' + esc(d.low_c) + '~' + esc(d.high_c) + '°C' + rain + '</span></div>';
    }).join('') + '</div>';
  } else if (data.content) {
    html += '<div class="route-text">' + esc(data.content) + '</div>';
  }
  box.innerHTML = html;
}

/** 渲染一次查询结果到对应工具的结果卡片。 */
function renderLast(last: LastResult): void {
  var box = document.getElementById('result-' + last.tool);
  if (!box) return;
  box.hidden = false;
  if (!last.ok) {
    box.innerHTML = '<div class="result-head bad">查询失败</div>' +
      '<div class="result-error">' + esc(last.error || '请稍后再试') + '</div>';
    return;
  }
  var data = last.data || {};
  if (last.tool === 'amap_route') renderAmapRoute(box, data);
  else if (last.tool === 'metro_route') renderMetroRoute(box, data);
  else if (last.tool === 'metro_info') renderMetroInfo(box, data);
  else if (last.tool === 'city_weather') renderCityWeather(box, data);
  else {
    box.innerHTML = '<div class="result-head">结果</div><div class="route-text">' +
      esc(JSON.stringify(data)) + '</div>';
  }
}

// ---- 配置回显 ----

/** 是否已把插件设置回显到表单，避免后续状态覆盖用户输入。 */
var configApplied = false;

/** 把插件设置回显到默认选项与提示。 */
function applyConfig(config: TravelConfig | undefined): void {
  if (!config) return;
  var hintNode = el('route-key-hint');
  hintNode.hidden = config.has_amap_key !== false;
  if (configApplied) return;
  configApplied = true;
  var modeSel = document.getElementById('route-mode') as HTMLSelectElement | null;
  if (modeSel && config.default_mode) modeSel.value = config.default_mode;
  var preferSel = document.getElementById('metro-prefer') as HTMLSelectElement | null;
  if (preferSel && config.prefer) preferSel.value = config.prefer;
  if (config.depart_time) {
    var departInput = document.getElementById('metro-depart') as HTMLInputElement | null;
    if (departInput && !departInput.value) departInput.value = config.depart_time;
  }
  if (config.default_city) {
    var cityInput = document.getElementById('route-city') as HTMLInputElement | null;
    if (cityInput && !cityInput.value) cityInput.value = config.default_city;
  }
  // 设置里的地铁城市不是自动时，预选到两个城市下拉框。
  var presetCity = config.city && config.city !== '自动' ? config.city : '';
  if (presetCity && CITIES.indexOf(presetCity) >= 0) {
    ['metro-city', 'info-city'].forEach(function (id) {
      var sel = document.getElementById(id) as HTMLSelectElement | null;
      if (sel) sel.value = presetCity;
    });
  }
  syncRouteCityField();
}

/** 公交出行时才显示城市输入框。 */
function syncRouteCityField(): void {
  var field = el('route-city-field');
  field.hidden = inputValue('route-mode') !== 'transit';
}

/** 接收宿主推送的画布状态。 */
function render(next: unknown): void {
  var obj = next as { travel_state?: TravelState } | null;
  var state = obj && obj.travel_state;
  if (!state) return;
  applyConfig(state.config);
  if (state.last) renderLast(state.last);
  if (state.suggest) onSuggest(state.suggest);
}

// ---- 提交动作 ----

(document.getElementById('form-route') as HTMLFormElement).addEventListener('submit', function (e) {
  e.preventDefault();
  var origin = inputValue('route-origin');
  var destination = inputValue('route-dest');
  if (!origin || !destination) { alert('请填写起点和终点。'); return; }
  var mode = inputValue('route-mode');
  var params: Record<string, unknown> = { origin: origin, destination: destination, mode: mode };
  if (mode === 'transit') {
    var city = inputValue('route-city');
    if (city) params.city = city;
  }
  bridge.send({ action: 'run', tool: 'amap_route', params: params });
});

(document.getElementById('form-metro') as HTMLFormElement).addEventListener('submit', function (e) {
  e.preventDefault();
  var from = inputValue('metro-from');
  var to = inputValue('metro-to');
  if (!from || !to) { alert('请填写起点站和终点站。'); return; }
  var params: Record<string, unknown> = {
    from: from,
    to: to,
    prefer: inputValue('metro-prefer') || '时间最短',
    detail: true,
  };
  var city = inputValue('metro-city');
  if (city) params.city = city;
  var depart = inputValue('metro-depart');
  if (depart) params.depart_time = depart;
  hideAllSuggest();
  bridge.send({ action: 'run', tool: 'metro_route', params: params });
});

(document.getElementById('form-info') as HTMLFormElement).addEventListener('submit', function (e) {
  e.preventDefault();
  var kind = inputValue('info-kind');
  var query = inputValue('info-query');
  if (kind === 'station' && !query) { alert('请填写要查询的站名。'); return; }
  var params: Record<string, unknown> = { kind: kind };
  var city = inputValue('info-city');
  if (city) params.city = city;
  if (query) params.query = query;
  hideAllSuggest();
  bridge.send({ action: 'run', tool: 'metro_info', params: params });
});

(document.getElementById('form-weather') as HTMLFormElement).addEventListener('submit', function (e) {
  e.preventDefault();
  var city = inputValue('weather-city');
  if (!city) { alert('请填写要查询的城市。'); return; }
  var days = Number(inputValue('weather-days')) || 3;
  bridge.send({ action: 'run', tool: 'city_weather', params: { city: city, days: days } });
});

// ---- 交互绑定 ----

(document.querySelectorAll('.tab') as NodeListOf<HTMLButtonElement>).forEach(function (btn) {
  btn.addEventListener('click', function () {
    switchTab(btn.getAttribute('data-tab') || 'route');
  });
});

(document.getElementById('route-mode') as HTMLSelectElement).addEventListener('change', syncRouteCityField);

// 查询类型切到线网时隐藏输入框并收起补全列表。
(document.getElementById('info-kind') as HTMLSelectElement).addEventListener('change', function () {
  var kind = inputValue('info-kind');
  el('info-query-field').hidden = kind === 'network';
  hideSuggest('info-query');
});

// 城市切换后旧城市的站名候选作废。
['metro-city', 'info-city'].forEach(function (id) {
  var sel = document.getElementById(id);
  if (sel) sel.addEventListener('change', function () { hideAllSuggest(); });
});

// 补全输入框：聚焦即列出候选，输入防抖刷新，失焦延迟收起。
Object.keys(SUGGEST_FIELDS).forEach(function (field) {
  var cfg = SUGGEST_FIELDS[field];
  var input = document.getElementById(cfg.input) as HTMLInputElement | null;
  if (!input) return;
  input.addEventListener('focus', function () {
    focusedField = field;
    scheduleSuggest(field, true);
  });
  input.addEventListener('input', function () {
    // 输入变化后旧候选立即作废，等防抖结束再发新请求。
    pendingSuggest[field] = '';
    scheduleSuggest(field, false);
  });
  input.addEventListener('blur', function () {
    window.setTimeout(function () {
      // 点选候选会立刻把焦点还给输入框，此时不收列表也不清聚焦标记。
      if (document.activeElement === input) return;
      if (focusedField === field) focusedField = '';
      hideSuggest(field);
    }, 180);
  });
});

// 点选候选项：填回输入框并收起列表，短时间内不重复弹出。
document.addEventListener('click', function (e) {
  var btn = (e.target as HTMLElement).closest('.sug') as HTMLButtonElement | null;
  if (!btn) return;
  var field = btn.getAttribute('data-field') || '';
  var value = btn.getAttribute('data-value') || '';
  var cfg = SUGGEST_FIELDS[field];
  if (!cfg) return;
  var input = document.getElementById(cfg.input) as HTMLInputElement | null;
  if (!input) return;
  input.value = value;
  suppressUntil[field] = Date.now() + 500;
  pendingSuggest[field] = '';
  hideSuggest(field);
  input.focus();
});

el('exit').addEventListener('click', function () {
  bridge.close();
});

// ---- 启动 ----
fillCitySelect('metro-city');
fillCitySelect('info-city');
syncRouteCityField();
bridge.onState(render);
