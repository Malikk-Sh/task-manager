'use strict';
const N = window.Native || null;
const HIST = 60;
const $ = id => document.getElementById(id);
const hist = {cpu:[], mem:[], gpu:[], rx:[], tx:[], power:[], socT:[], skinT:[], batT:[], cores:[]};
let snap = null, now = null, tab = 'procs', paused = false, netPrev = null;
const coreEls = [];
const colors = {};
const theme = getComputedStyle(document.documentElement);
for (const name of ['cpu', 'mem', 'gpu', 'net', 'bat', 'hot']) {
  colors[name] = theme.getPropertyValue('--' + name).trim();
}

function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  const use = document.createElementNS(svg.namespaceURI, 'use');
  use.setAttribute('href', '#i-' + name);
  svg.setAttribute('aria-hidden', 'true');
  svg.append(use);
  return svg;
}

function saveSetting(key, value) {
  try { localStorage.setItem(key, value); return true; } catch (e) { return false; }
}

/* ---------- форматирование ---------- */
const dec = (v, d = 1) => v.toFixed(d).replace('.', ',');
const pct = v => v == null ? '—' : (v < 10 && !Number.isInteger(v) ? dec(v) : Math.round(v)) + '%';
const deg = v => v == null ? '—' : dec(v) + '°';
function bytes(n) {
  if (n == null) return '—';
  if (n >= 1073741824) return dec(n / 1073741824, n >= 10737418240 ? 1 : 2) + ' ГБ';
  if (n >= 1048576) return Math.round(n / 1048576) + ' МБ';
  return Math.round(n / 1024) + ' КБ';
}
function duration(ms) {
  const m = Math.floor(ms / 60000), d = Math.floor(m / 1440), h = Math.floor(m / 60) % 24;
  return (d ? d + ' д ' : '') + h + ' ч ' + m % 60 + ' мин';
}
function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}
function setText(e, t) { if (e.textContent !== t) e.textContent = t; }
function kv(box, pairs) {
  box.textContent = '';
  for (const [k, v] of pairs) {
    const r = el('div', 'kv');
    r.append(el('span', '', k), el('span', '', v));
    box.append(r);
  }
}

/* ---------- приём данных ---------- */
function push(a, v) { a.push(v); if (a.length > HIST) a.shift(); }

function derive(s) {
  const a = s.app, y = s.sys, d = {};
  d.ready = s.state === 'ready';
  d.cpu = y.cpu.total;
  d.memTotal = y.mem ? y.mem.total : a.ramTotal;
  d.memAvail = y.mem ? y.mem.available : a.ramAvailable;
  d.memUsed = d.memTotal - d.memAvail;
  d.memPct = 100 * d.memUsed / d.memTotal;
  d.gpu = y.gpu.load;
  d.temps = y.thermal ? y.thermal.temps : [];
  const maxOf = type => {
    const v = d.temps.filter(t => t[1] === type).map(t => t[2]);
    return v.length ? Math.max(...v) : null;
  };
  d.socT = maxOf(0);
  d.gpuT = maxOf(1);
  d.skinT = maxOf(3);
  d.batT = a.batteryTemp != null ? a.batteryTemp : maxOf(2);
  d.status = y.thermal && y.thermal.status != null ? y.thermal.status : a.thermalStatus;
  d.watts = a.batteryMa != null && a.batteryMv ? Math.abs(a.batteryMa) * a.batteryMv / 1e6 : null;
  d.rx = d.tx = null;
  if (netPrev && a.rx >= netPrev.rx && a.tx >= netPrev.tx && a.time > netPrev.time &&
      a.time - netPrev.time < 3 * Number($('interval').value) + 3000) {
    const sec = (a.time - netPrev.time) / 1000;
    d.rx = Math.max(0, a.rx - netPrev.rx) / sec;
    d.tx = Math.max(0, a.tx - netPrev.tx) / sec;
  }
  netPrev = a.rx >= 0 && a.tx >= 0 ? {time:a.time, rx:a.rx, tx:a.tx} : null;
  return d;
}

window.onSnapshot = s => {
  if (paused) return;
  snap = s;
  now = derive(s);
  buildGroups(s);
  push(hist.cpu, now.cpu); push(hist.mem, now.memPct); push(hist.gpu, now.gpu);
  push(hist.rx, now.rx); push(hist.tx, now.tx); push(hist.power, now.watts);
  push(hist.socT, now.socT); push(hist.skinT, now.skinT); push(hist.batT, now.batT);
  s.sys.cpu.cores.forEach((c, i) => push(hist.cores[i] || (hist.cores[i] = []), c.load));
  render();
};

/* ---------- графики ---------- */
function graph(cv, series, max, min = 0, compact = false) {
  const w = cv.clientWidth, h = cv.clientHeight, dpr = window.devicePixelRatio || 1;
  if (!w) return;
  if (cv.width !== Math.round(w * dpr) || cv.height !== Math.round(h * dpr)) {
    cv.width = Math.round(w * dpr);
    cv.height = Math.round(h * dpr);
  }
  const g = cv.getContext('2d');
  g.setTransform(dpr, 0, 0, dpr, 0, 0);
  g.clearRect(0, 0, w, h);
  if (!compact) {
    g.strokeStyle = '#27303a';
    g.lineWidth = 1;
    g.beginPath();
    for (let i = 1; i < 4; i++) { g.moveTo(0, h * i / 4); g.lineTo(w, h * i / 4); }
    for (let i = 1; i < 6; i++) { g.moveTo(w * i / 6, 0); g.lineTo(w * i / 6, h); }
    g.stroke();
  }
  for (const {data, color, faint} of series) {
    const step = (w - 4) / (Math.max(12, data.length) - 1);
    let seg = [];
    const flush = () => {
      if (seg.length === 1) {
        g.beginPath();
        g.arc(seg[0][0], seg[0][1], 2, 0, Math.PI * 2);
        g.fillStyle = color;
        g.fill();
      } else if (seg.length > 1) {
        g.beginPath();
        seg.forEach(([x, y], i) => i ? g.lineTo(x, y) : g.moveTo(x, y));
        g.strokeStyle = color;
        g.lineWidth = compact ? 1.5 : 1.8;
        g.globalAlpha = faint ? .45 : 1;
        g.stroke();
        if (!faint && series.length < 3) {
          g.lineTo(seg[seg.length - 1][0], h);
          g.lineTo(seg[0][0], h);
          const fill = g.createLinearGradient(0, 0, 0, h);
          fill.addColorStop(0, color + '55');
          fill.addColorStop(1, color + '07');
          g.fillStyle = fill;
          g.fill();
        }
        g.globalAlpha = 1;
      }
      seg = [];
    };
    data.forEach((v, i) => {
      if (v == null) return flush();
      const y = h - Math.max(0, Math.min(1, (v - min) / (max - min))) * (h - 2) - 1;
      seg.push([w - 2 - (data.length - 1 - i) * step, y]);
    });
    flush();
  }
}
const peak = (arr, floor) => Math.max(floor, ...arr.filter(v => v != null)) * 1.15;

/* ---------- Состояние подключения и показатели без Shizuku ---------- */
function setup() {
  showTab('info');
  $('setup').parentElement.scrollIntoView();
}
function openShizuku() {
  if (!N || !N.openShizuku()) toast('Не удалось открыть Shizuku');
}
const banners = {
  absent: ['Подключите Shizuku', 'Для просмотра процессов и управления приложениями установите и запустите Shizuku.', 'Как настроить', setup],
  stopped: ['Shizuku не запущен', 'Откройте Shizuku и нажмите Start. После перезагрузки телефона службу нужно запускать снова.', 'Открыть Shizuku', openShizuku],
  permission: ['Нужен доступ к Shizuku', 'Разрешите диспетчеру получать список процессов и показатели системы.', 'Разрешить', () => N && N.requestPermission()],
  connecting: ['Подключение к Shizuku…', 'Ожидаем первый замер. Если он не появляется, перезапустите Shizuku.', 'Открыть Shizuku', openShizuku],
  old: ['Обновите Shizuku', 'Для доступа к процессам нужна более новая версия службы.', 'Как настроить', setup],
  failed: ['Нет данных о процессах', 'Проверяем связь с Shizuku. Остальные показатели продолжают обновляться.', 'Открыть Shizuku', openShizuku]
};
let bannerState = null;
function renderStatus() {
  const state = now.ready && !groups.size ? 'failed' : snap.state;
  const connected = state === 'ready';
  $('dot').classList.toggle('ok', connected && !paused);
  setText($('connection'), paused ? 'Обновление на паузе' :
    connected ? 'Shizuku подключён' : state === 'connecting' ? 'Подключение…' : 'Базовый режим');
  if (bannerState === state) return;
  bannerState = state;
  const b = $('banner'), info = banners[state];
  b.hidden = !info;
  b.textContent = '';
  if (info) {
    const btn = el('button', '', info[2]);
    btn.append(icon('right'));
    btn.onclick = info[3];
    b.append(el('h2', '', info[0]), el('p', '', info[1]), btn);
  }
  if (!connected && pendingDetails !== null) {
    pendingDetails = null;
    setText($('mText'), 'Связь с Shizuku прервана.');
  }
}

function jump(name) {
  if (name === 'temp') return showTab('temp');
  showTab('perf');
  $('perf-' + name).scrollIntoView();
}

function renderChips() {
  const soc = now.socT != null;
  setText($('cCpu'), pct(now.cpu));
  setText($('cMem'), pct(now.memPct));
  setText($('cGpu'), pct(now.gpu));
  setText($('cTempName'), soc ? 'Темп. ЦП' : 'Батарея');
  setText($('cTemp'), deg(soc ? now.socT : now.batT));
  const temp = soc ? hist.socT : hist.batT;
  graph($('sCpu'), [{data:hist.cpu, color:colors.cpu}], 100, 0, true);
  graph($('sMem'), [{data:hist.mem, color:colors.mem}], 100, 0, true);
  graph($('sGpu'), [{data:hist.gpu, color:colors.gpu}], 100, 0, true);
  graph($('sTemp'), [{data:temp, color:colors.hot}], peak(temp, 45), 15, true);
}

const localRows = {};
function localMetric(id, label, value, note, percent) {
  let r = localRows[id];
  if (!r) {
    const row = el('button', 'localRow'), head = el('span', 'head'), bar = el('span', 'bar');
    r = localRows[id] = {value:el('b'), note:el('small'), fill:el('i'), bar};
    row.style.setProperty('--accent', colors[id] || colors.cpu);
    row.onclick = () => jump(id);
    head.append(el('span', '', label), r.value, icon('right'));
    bar.append(r.fill);
    row.append(head, bar, r.note);
    $('localMetrics').append(row);
  }
  setText(r.value, value);
  setText(r.note, note);
  r.bar.hidden = percent == null;
  if (percent != null) r.fill.style.width = percent + '%';
}
function renderLocal() {
  const a = snap.app, d = now;
  localMetric('mem', 'Оперативная память', pct(d.memPct),
    `Занято ${bytes(d.memUsed)} из ${bytes(d.memTotal)}`, d.memPct);
  localMetric('bat', 'Батарея', a.batteryLevel != null ? a.batteryLevel + '%' : '—',
    [a.charging == null ? '' : a.charging ? 'Зарядка' : 'Разряд', deg(d.batT),
      d.watts == null ? '' : dec(d.watts, 2) + ' Вт'].filter(Boolean).join(' · '), a.batteryLevel);
  const used = 100 * (1 - a.diskFree / a.diskTotal);
  localMetric('disk', 'Накопитель', pct(used), `Свободно ${bytes(a.diskFree)} из ${bytes(a.diskTotal)}`, used);
  localMetric('net', 'Сеть', d.rx == null ? '—' : '↓ ' + bytes(d.rx) + '/с',
    d.tx == null ? 'Нет данных о скорости' : 'Передача ↑ ' + bytes(d.tx) + '/с');
}
/* ---------- производительность ---------- */
function renderPerf() {
  const a = snap.app, y = snap.sys, d = now;
  while (coreEls.length > y.cpu.cores.length) coreEls.pop().cv.parentElement.remove();
  setText($('pCpu'), pct(d.cpu));
  graph($('gCpu'), [{data: hist.cpu, color: colors.cpu}], 100);
  y.cpu.cores.forEach((c, i) => {
    if (!coreEls[i]) {
      const box = el('div', 'core'), cv = el('canvas'), t = el('small');
      box.append(cv, t);
      $('cores').append(box);
      coreEls[i] = {cv, t};
    }
    graph(coreEls[i].cv, [{data: hist.cores[i], color: colors.cpu}], 100);
    const freq = c.freq ? dec(c.freq / 1e6, 2) + ' ГГц' : '—';
    setText(coreEls[i].t, `${i}: ${c.online ? (c.load == null ? '' : Math.round(c.load) + '% · ') + freq : 'выключено'}`);
  });

  setText($('pMem'), `${bytes(d.memUsed)} / ${bytes(d.memTotal)}`);
  $('pMem').style.fontSize = '17px';
  graph($('gMem'), [{data: hist.mem, color: colors.mem}], 100);
  const m = y.mem, cache = m ? Math.min(m.cached + m.buffers, d.memAvail) : 0;
  $('memBar').innerHTML = `<i style="width:${100 * d.memUsed / d.memTotal}%;background:#b98cff"></i>` +
    `<i style="width:${100 * cache / d.memTotal}%;background:#665090"></i>`;
  const mem = [['Занято', bytes(d.memUsed) + ' (' + pct(d.memPct) + ')'], ['Доступно', bytes(d.memAvail)]];
  if (m) {
    mem.push(['Кэш', bytes(m.cached + m.buffers)], ['Свободно полностью', bytes(m.free)]);
    if (m.swapTotal) mem.push(['Своп (zram, RAM Plus)', `${bytes(m.swapTotal - m.swapFree)} из ${bytes(m.swapTotal)}`]);
  }
  kv($('memInfo'), mem);

  const g = y.gpu;
  setText($('pGpu'), pct(g.load));
  graph($('gGpu'), [{data: hist.gpu, color: colors.gpu}], 100);
  const gpu = [['Модель', g.model || '—'], ['Частота', g.mhz ? `${g.mhz} МГц` + (g.maxMhz ? ` из ${g.maxMhz}` : '') : '—'],
    ['Температура', deg(d.gpuT)], ['Память ГП (все процессы)', y.gpuMem ? bytes(y.gpuMem.total) : '—'],
    ['Источник загрузки', g.source || 'прошивка не отдаёт загрузку ГП']];
  kv($('gpuInfo'), gpu);

  setText($('pNet'), d.rx == null ? '—' : `↓ ${bytes(d.rx)}/с  ↑ ${bytes(d.tx)}/с`);
  const netMax = peak(hist.rx.concat(hist.tx), 102400);
  graph($('gNet'), [{data: hist.rx, color: colors.net}, {data: hist.tx, color: colors.net, faint: true}], netMax);

  setText($('pBat'), d.watts == null ? '—' : dec(d.watts, 2) + ' Вт');
  graph($('gBat'), [{data: hist.power, color: colors.bat}], peak(hist.power, 3));
  kv($('batInfo'), [['Заряд', a.batteryLevel != null ? a.batteryLevel + '%' : '—'],
    ['Режим', a.charging == null ? '—' : a.charging ? 'зарядка' : 'разряд'],
    ['Ток', a.batteryMa != null ? Math.round(Math.abs(a.batteryMa)) + ' мА' : '—'],
    ['Напряжение', a.batteryMv ? dec(a.batteryMv / 1000, 2) + ' В' : '—'],
    ['Температура', deg(d.batT)]]);

  $('diskBar').innerHTML = `<i style="width:${100 * (a.diskTotal - a.diskFree) / a.diskTotal}%;background:#60cdff"></i>`;
  kv($('diskInfo'), [['Память телефона', `занято ${bytes(a.diskTotal - a.diskFree)} из ${bytes(a.diskTotal)}`],
    ['Свободно', bytes(a.diskFree)], ['С момента включения', duration(a.uptime)], ['Из них не спал', duration(a.awake)]]);
}

/* ---------- нагрев ---------- */
const STATUS = ['Нормально', 'Лёгкий нагрев', 'Умеренный нагрев', 'Сильный троттлинг', 'Критический', 'Аварийный', 'Выключение'];
const TYPES = ['Процессор', 'ГП', 'Батарея', 'Корпус', 'USB-порт', 'Усилитель связи', 'BCL напряжение', 'BCL ток', 'BCL заряд', 'NPU', 'TPU', 'Дисплей', 'Модем', 'SoC'];
function renderTemp() {
  const d = now, st = $('tStatus');
  setText(st, d.status == null ? '—' : STATUS[d.status] || String(d.status));
  st.style.color = d.status >= 3 ? 'var(--hot)' : d.status >= 1 ? 'var(--net)' : 'var(--gpu)';
  $('tHead').hidden = snap.app.headroom == null;
  $('legendCpu').hidden = !hist.socT.some(v => v != null);
  $('legendSkin').hidden = !hist.skinT.some(v => v != null);
  $('legendBat').hidden = !hist.batT.some(v => v != null);
  setText($('tHead'), snap.app.headroom != null
    ? `Тепловая нагрузка: ${Math.round(snap.app.headroom * 100)}% от порога сильного троттлинга` : '');
  graph($('gTemp'), [{data: hist.socT, color: colors.hot}, {data: hist.skinT, color: colors.net}, {data: hist.batT, color: colors.bat}],
    peak(hist.socT.concat(hist.skinT, hist.batT), 50), 20);
  const list = d.temps.map(t => [`${t[0]} · ${TYPES[t[1]] || 'датчик'}`, deg(t[2]) + (t[3] ? ' · ' + (STATUS[t[3]] || t[3]) : '')]);
  if (!d.temps.some(t => t[1] === 2)) list.push(['Батарея', deg(d.batT)]);
  kv($('tempList'), list);
  if ($('zonesBox').open) {
    const zones = [...snap.sys.zones].sort((x, y) => y[1] - x[1]);
    kv($('zones'), zones.length ? zones.map(z => [z[0], deg(z[1])]) : [['Датчики недоступны', '']]);
  }
}

/* ---------- сведения ---------- */
let device = null;
function renderInfo() {
  if (!device) { try { device = JSON.parse(N.deviceInfo()); } catch (e) { device = {}; } }
  kv($('device'), [['Модель', device.model || '—'], ['Процессор', device.soc || device.hardware || '—'],
    ['Android', device.android || '—'], ['Ядер ЦП', String(snap.sys.cpu.cores.length)],
    ['Shizuku', now.ready ? 'подключён' : 'не подключён']]);
}

function render() {
  if (!snap) return;
  renderStatus();
  ({procs: renderProcs, perf: renderPerf, temp: renderTemp, info: renderInfo})[tab]();
}

/* ---------- Окна и асинхронные ответы службы ---------- */
let requestId = 0, pendingStop = null, pendingDetails = null, previousFocus;
function closeModal() {
  pendingDetails = null;
  $('modal').hidden = true;
  if (previousFocus && previousFocus.isConnected) previousFocus.focus({preventScroll:true});
}

function modal(title, text, buttons, plain = true) {
  previousFocus = document.activeElement;
  setText($('mTitle'), title);
  $('mSummary').hidden = true;
  $('mText').textContent = text;
  $('mText').className = plain ? 'plain' : '';
  const box = $('mBtns');
  box.textContent = '';
  for (const [label, cls, action] of buttons) {
    const b = el('button', cls, label);
    b.onclick = () => { closeModal(); if (action) action(); };
    box.append(b);
  }
  $('modal').hidden = false;
  $('mText').scrollTop = $('mText').scrollLeft = 0;
  box.firstChild.focus();
}
let toastTimer = 0;
function toast(text) {
  setText($('toast'), text);
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').hidden = true, 3500);
}
function askStop(g) {
  if (g.app.critical || pendingStop) return;
  modal(`Остановить «${g.title}»?`,
    g.app.pkg + '\n\nПриложение закроется. Несохранённые данные могут пропасть. Уведомления и фоновые задачи могут не работать до следующего запуска.',
    [['Отмена', ''], ['Снять задачу', 'danger', () => {
      const current = groups.get(g.key);
      if (!N || !now.ready || !current || !current.app || current.app.critical) {
        return toast('Приложение недоступно для остановки');
      }
      pendingStop = {id:++requestId, title:g.title};
      renderProcs();
      toast('Остановка приложения…');
      try { N.forceStop(pendingStop.id, g.app.pkg); }
      catch (e) { window.onAction(pendingStop.id, 'Не удалось отправить запрос'); }
    }]]);
}
function showDetails(pid, name) {
  modal(`${name} · PID ${pid}`, 'Получаем данные о памяти…', [['Закрыть', '']], false);
  pendingDetails = ++requestId;
  try { N.details(pendingDetails, pid); }
  catch (e) { window.onAction(pendingDetails, 'Не удалось отправить запрос'); }
}
window.onAction = (id, result) => {
  if (pendingStop && pendingStop.id === id) {
    toast(result || `«${pendingStop.title}» остановлено`);
    pendingStop = null;
    if (!result) expanded = null;
    if (tab === 'procs') renderProcs();
  } else if (pendingDetails !== null && pendingDetails === id) {
    pendingDetails = null;
    $('mText').textContent = result || 'Нет данных';
    const pss = /(?:TOTAL PSS:\s*|^\s*TOTAL\s+)(\d+)/m.exec(result);
    if (pss) {
      setText($('mSummary'), 'PSS · ' + bytes(Number(pss[1]) * 1024));
      $('mSummary').hidden = false;
    }
  }
};

/* ---------- Управление ---------- */
const scroll = {};
function showTab(name) {
  scroll[tab] = $('main').scrollTop;
  tab = name;
  document.querySelectorAll('.tab').forEach(t => t.classList.toggle('on', t.id === 'tab-' + name));
  document.querySelectorAll('nav button').forEach(b => {
    b.classList.toggle('on', b.dataset.tab === name);
    if (b.dataset.tab === name) b.setAttribute('aria-current', 'page');
    else b.removeAttribute('aria-current');
  });
  render();
  $('main').scrollTop = scroll[tab] || 0;
}
window.onBack = () => {
  if (!$('modal').hidden) { closeModal(); return true; }
  if (tab !== 'procs') { showTab('procs'); return true; }
  if (expanded) { expanded = null; renderProcs(); return true; }
  if (query || activeOnly) { resetFilters(); return true; }
  return false;
};
document.addEventListener('keydown', e => {
  if (e.key === 'Escape' && window.onBack()) e.preventDefault();
  if (e.key === 'Tab' && !$('modal').hidden) {
    const box = $('mBtns');
    if (document.activeElement === (e.shiftKey ? box.firstChild : box.lastChild)) {
      e.preventDefault();
      (e.shiftKey ? box.lastChild : box.firstChild).focus();
    }
  }
});
document.querySelectorAll('nav button').forEach(b => b.onclick = () => showTab(b.dataset.tab));
document.querySelectorAll('[data-jump]').forEach(b => b.onclick = () => jump(b.dataset.jump));
$('zonesBox').ontoggle = () => snap && tab === 'temp' && renderTemp();
$('pause').onclick = () => {
  paused = !paused;
  netPrev = null;
  const btn = $('pause');
  btn.firstElementChild.toggleAttribute('hidden', paused);
  btn.lastElementChild.toggleAttribute('hidden', !paused);
  btn.setAttribute('aria-pressed', paused);
  btn.setAttribute('aria-label', paused ? 'Продолжить' : 'Пауза');
  btn.classList.toggle('on', paused);
  if (snap) renderStatus();
  else setText($('connection'), paused ? 'Обновление на паузе' : 'Сбор данных…');
  if (N) N.setPaused(paused);
};
$('interval').onchange = e => {
  saveSetting('interval', e.target.value);
  if (N) N.setInterval(+e.target.value);
};
try {
  const saved = localStorage.getItem('interval');
  if (['1000', '2000', '5000'].includes(saved)) {
    $('interval').value = saved;
    if (N) N.setInterval(+saved);
  }
} catch (e) {}
initProcesses();
window.addEventListener('resize', () => requestAnimationFrame(render));
