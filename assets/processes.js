'use strict';

const sections = [
  ['pinned', 'Закреплённые'], ['apps', 'Приложения'],
  ['system', 'Службы Android'], ['native', 'Системные процессы']
];
const states = {R:'выполняется', S:'спит', D:'ждёт ввода-вывода', Z:'зомби', T:'остановлен', I:'простаивает'};
const collapsed = new Set(['native']), collapsedResults = new Set(), sectionEls = {}, rows = new Map();
const pinned = new Set();
let groups = new Map(), expanded = null, query = '', activeOnly = false;
let sortKey = 'cpu', ascending = false;

function buildGroups(s) {
  const next = new Map();
  for (const [pid, uid, ppid, name, state, cpu, rss, threads] of s.sys.procs || []) {
    const app = s.apps[uid + '|' + name.split(':')[0]];
    let key, title, section;
    if (app) {
      key = app.pkg;
      title = app.label || app.pkg;
      section = !app.system || app.launch ? 'apps' : 'system';
    } else if (name[0] === '[' && (pid === 2 || ppid === 2)) {
      key = '~kernel'; title = 'Потоки ядра Linux'; section = 'native';
    } else {
      title = name[0] === '/' ? name.split('/').pop() : name;
      key = '~' + name; section = 'native';
    }
    let g = next.get(key);
    if (!g) {
      const previous = groups.get(key);
      const history = previous ? previous.history : {cpu:[], mem:[]};
      g = {key, title, section, app, history, cpu:null, rss:0, list:[]};
      next.set(key, g);
    }
    if (cpu != null) g.cpu = (g.cpu || 0) + cpu;
    g.rss += rss;
    g.list.push({pid, uid, name, state, cpu, rss, threads});
  }
  // Записываем ровно один замер на группу, независимо от вкладки и фильтров.
  for (const g of next.values()) {
    push(g.history.cpu, g.cpu);
    push(g.history.mem, g.rss);
  }
  groups = next;
  if (!groups.has(expanded)) expanded = null;
}

function sectionOf(g) {
  return g.app && pinned.has(g.key) ? 'pinned' : g.section;
}

function matchesProcess(p) {
  return String(p.pid) === query || p.name.toLowerCase().includes(query);
}

function matches(g) {
  if (activeOnly && !(g.cpu > 0) && g.key !== expanded) return false;
  return !query || g.title.toLowerCase().includes(query) ||
    g.key.toLowerCase().includes(query) || g.list.some(matchesProcess);
}

function compareGroups(a, b) {
  let diff;
  if (sortKey === 'cpu') {
    // Пока нет второго замера, процесс остаётся в конце при обоих направлениях.
    if ((a.cpu == null) !== (b.cpu == null)) return a.cpu == null ? 1 : -1;
    diff = a.cpu - b.cpu || a.rss - b.rss;
  } else if (sortKey === 'mem') diff = a.rss - b.rss;
  else diff = a.title.localeCompare(b.title, 'ru');
  return diff ? (ascending ? diff : -diff) : a.key.localeCompare(b.key);
}

// PackageManager вызывается только для значков рядом с видимой областью.
const iconCache = new Map(), iconQueue = [];
const iconObserver = typeof IntersectionObserver === 'undefined' ? null :
  new IntersectionObserver(entries => {
    for (const entry of entries) {
      if (!entry.isIntersecting) continue;
      iconObserver.unobserve(entry.target);
      queueIcon(entry.target);
    }
  }, {rootMargin:'120px'});

function queueIcon(pic) {
  iconQueue.push(pic);
  if (iconQueue.length === 1) requestAnimationFrame(loadIcons);
}

function loadIcons() {
  for (let i = 0; i < 2 && iconQueue.length; i++) {
    const pic = iconQueue.shift(), pkg = pic.dataset.pkg;
    if (!pic.isConnected) continue;
    if (!iconCache.has(pkg)) {
      try { iconCache.set(pkg, N ? N.getIcon(pkg) : ''); } catch (e) { continue; }
      if (iconCache.size > 96) iconCache.delete(iconCache.keys().next().value);
    }
    const src = iconCache.get(pkg);
    if (!src) continue;
    const image = el('img');
    image.alt = '';
    image.src = src;
    pic.textContent = '';
    pic.classList.add('loaded');
    pic.append(image);
  }
  if (iconQueue.length) requestAnimationFrame(loadIcons);
}

function makeRow(g) {
  const item = el('div', 'item'), row = el('button', 'row');
  item.dataset.key = g.key;
  const label = el('span', 'label'), pic = el('span', 'pic');
  pic.setAttribute('aria-hidden', 'true');
  if (g.app) {
    pic.textContent = g.title.slice(0, 1).toUpperCase();
    pic.dataset.pkg = g.app.pkg;
    if (iconObserver) iconObserver.observe(pic);
    else queueIcon(pic);
  } else pic.append(icon('chip'));
  const name = el('span', 'name'), title = el('span'), sub = el('small');
  name.append(title, sub);
  label.append(pic, name);
  const cpu = el('span', 'val'), mem = el('span', 'val');
  row.append(label, cpu, mem);
  item.append(row);
  const key = g.key;
  row.onclick = () => {
    expanded = expanded === key ? null : key;
    renderProcs();
  };
  return {item, row, pic, title, sub, cpu, mem, details:null, procRows:new Map(), group:g};
}

function togglePin(r) {
  const g = r.group;
  if (pinned.has(g.key)) pinned.delete(g.key);
  else pinned.add(g.key);
  if (!saveSetting('pinned', JSON.stringify([...pinned]))) {
    toast('Не удалось сохранить закрепления после перезапуска');
  }
  collapsed.delete(sectionOf(g));
  collapsedResults.delete(sectionOf(g));
  renderProcs();
  r.item.scrollIntoView({block:'start'});
}

function makeDetails(r) {
  const d = el('div', 'details'), app = r.group.app;
  if (app) {
    const actions = el('div', 'actions');
    d.pin = el('button');
    d.pin.onclick = () => togglePin(r);
    const info = el('button', 'settings');
    info.append(icon('info'));
    info.setAttribute('aria-label', 'О приложении');
    info.onclick = () => N && N.openAppSettings(app.pkg);
    d.stop = el('button', 'danger', 'Снять задачу');
    d.stop.onclick = () => askStop(r.group);
    actions.append(d.pin, info, d.stop);
    d.warning = el('div', 'note', 'Этот компонент защищён от остановки.');
    d.append(el('div', 'pkg', app.pkg), actions, d.warning);
  }
  const trends = el('div', 'trends');
  for (const field of ['cpu', 'mem']) {
    const box = el('div', 'trend'), label = el('span'), cv = el('canvas');
    box.append(label, cv);
    trends.append(box);
    d[field] = {label, cv};
  }
  d.list = el('div');
  d.limit = 40;
  d.more = el('button', 'more');
  d.more.onclick = () => { d.limit += 40; updateDetails(r); };
  d.append(trends, d.list, d.more);
  return d;
}

function updateDetails(r) {
  const g = r.group, d = r.details, h = g.history;
  if (g.app) {
    const fixed = pinned.has(g.key);
    if (d.pin.getAttribute('aria-pressed') !== String(fixed)) {
      d.pin.textContent = '';
      d.pin.append(icon('pin'), fixed ? 'Открепить' : 'Закрепить');
      d.pin.classList.toggle('on', fixed);
      d.pin.setAttribute('aria-pressed', fixed);
    }
    d.stop.disabled = !!g.app.critical || pendingStop !== null;
    d.warning.hidden = !g.app.critical;
  }
  const cpus = h.cpu.filter(v => v != null), maxMem = Math.max(...h.mem);
  setText(d.cpu.label, 'Пик ЦП · ' + pct(cpus.length ? Math.max(...cpus) : null));
  setText(d.mem.label, 'Пик RSS · ' + bytes(maxMem));
  graph(d.cpu.cv, [{data:h.cpu, color:colors.cpu}], peak(h.cpu, 5));
  graph(d.mem.cv, [{data:h.mem, color:colors.mem}], Math.max(1, maxMem * 1.1));

  const gpu = snap.sys.gpuMem ? snap.sys.gpuMem.procs : {};
  // Даже совпадение среди сотен потоков ядра будет на первой странице.
  const list = [...g.list].sort((a, b) =>
    (query && (Number(matchesProcess(b)) - Number(matchesProcess(a)))) || b.rss - a.rss || a.pid - b.pid
  ).slice(0, d.limit);
  const alive = new Set(list.map(p => p.pid));
  for (const [pid, p] of r.procRows) {
    if (!alive.has(pid)) { p.row.remove(); r.procRows.delete(pid); }
  }
  list.forEach((p, i) => {
    let v = r.procRows.get(p.pid);
    if (!v) {
      const row = el('div', 'proc'), text = el('div'), p1 = el('div', 'p1'), p2 = el('div', 'p2');
      const btn = el('button', '', 'Подробно');
      text.append(p1, p2);
      row.append(text, btn);
      r.procRows.set(p.pid, v = {row, p1, p2, btn});
    }
    v.btn.onclick = () => showDetails(p.pid, p.name);
    setText(v.p1, p.name);
    setText(v.p2, `PID ${p.pid} · ЦП ${pct(p.cpu)} · ${bytes(p.rss)} · потоков ${p.threads} · ${states[p.state] || p.state}` +
      (gpu[p.pid] ? ` · ГП ${bytes(gpu[p.pid])}` : ''));
    if (d.list.children[i] !== v.row) d.list.insertBefore(v.row, d.list.children[i] || null);
  });
  const remaining = g.list.length - list.length;
  d.more.hidden = !remaining;
  setText(d.more, 'Показать ещё ' + Math.min(40, remaining));
}

function sectionEl(id) {
  if (!sectionEls[id]) {
    const head = el('button', 'sec ' + id), title = el('span'), count = el('span', 'count'), body = el('div');
    head.append(icon('right'), title, count);
    head.onclick = () => {
      const hidden = query || activeOnly ? collapsedResults : collapsed;
      if (hidden.has(id)) hidden.delete(id); else hidden.add(id);
      renderProcs();
    };
    $('procs').append(head, body);
    sectionEls[id] = {head, title, count, body};
  }
  return sectionEls[id];
}

function processCount(n) {
  const last = n % 10, teens = n % 100 >= 11 && n % 100 <= 14;
  return n + (teens ? ' процессов' : last === 1 ? ' процесс' : last >= 2 && last <= 4 ? ' процесса' : ' процессов');
}

function updateRow(r, g) {
  r.group = g;
  setText(r.title, g.title);
  const match = query && g.list.find(matchesProcess);
  setText(r.sub, match || g.list.length === 1 ? 'PID ' + (match || g.list[0]).pid : processCount(g.list.length));
  setText(r.cpu, pct(g.cpu));
  setText(r.mem, bytes(g.rss));
  r.cpu.style.setProperty('--heat', Math.min(.38, (g.cpu || 0) / 75));
  r.mem.style.setProperty('--heat', Math.min(.38, 3 * g.rss / now.memTotal));
  r.row.setAttribute('aria-expanded', expanded === g.key);
  r.item.classList.toggle('expanded', expanded === g.key);
  if (expanded === g.key) {
    if (!r.details) { r.details = makeDetails(r); r.item.append(r.details); }
    updateDetails(r);
  } else if (r.details) {
    r.details.remove();
    r.details = null;
    r.procRows.clear();
  }
}

function renderProcs() {
  if (!snap) return;
  const available = now.ready && groups.size > 0;
  $('monitor').hidden = !available;
  $('local').hidden = available;
  if (!available) renderLocal();
  else renderChips();
  const shown = new Set(), lists = {pinned:[], apps:[], system:[], native:[]};
  if (available) {
    for (const g of groups.values()) if (matches(g)) lists[sectionOf(g)].push(g);
  }
  let count = 0;
  for (const [id, label] of sections) {
    const s = sectionEl(id), list = lists[id];
    count += list.length;
    s.head.hidden = !list.length;
    setText(s.title, label);
    setText(s.count, String(list.length));
    const visible = !(query || activeOnly ? collapsedResults : collapsed).has(id);
    s.head.setAttribute('aria-expanded', visible);
    if (!visible || !list.length) continue;
    // Раскрытая карточка и соседние строки не прыгают при каждом замере.
    if (expanded && s.body.children.length) {
      const order = new Map([...s.body.children].map((c, i) => [c.dataset.key, i]));
      const pos = g => order.has(g.key) ? order.get(g.key) : Infinity;
      list.sort((a, b) => pos(a) - pos(b));
    } else list.sort(compareGroups);
    list.forEach((g, i) => {
      let r = rows.get(g.key);
      if (!r) { r = makeRow(g); rows.set(g.key, r); }
      shown.add(g.key);
      if (s.body.children[i] !== r.item) s.body.insertBefore(r.item, s.body.children[i] || null);
      updateRow(r, g);
    });
  }
  for (const [key, r] of rows) {
    if (shown.has(key)) continue;
    if (iconObserver) iconObserver.unobserve(r.pic);
    r.item.remove();
    rows.delete(key);
  }
  if (!shown.has(expanded)) expanded = null;
  $('empty').hidden = count > 0;
}

function updateSort() {
  document.querySelectorAll('[data-sort]').forEach(button => {
    const selected = button.dataset.sort === sortKey;
    button.classList.toggle('on', selected);
    button.classList.toggle('asc', selected && ascending);
    button.setAttribute('aria-pressed', selected);
    button.setAttribute('aria-label', button.textContent + (selected ? (ascending ? ', по возрастанию' : ', по убыванию') : ''));
  });
}

function applyFilters() {
  collapsedResults.clear();
  query = $('search').value.trim().toLowerCase();
  $('active').classList.toggle('on', activeOnly);
  $('active').setAttribute('aria-pressed', activeOnly);
  expanded = null;
  renderProcs();
  $('main').scrollTop = 0;
}

function resetFilters() {
  $('search').value = '';
  activeOnly = false;
  applyFilters();
}

function initProcesses() {
  try {
    const saved = JSON.parse(localStorage.getItem('pinned'));
    if (Array.isArray(saved)) saved.forEach(key => { if (typeof key === 'string') pinned.add(key); });
    const sort = JSON.parse(localStorage.getItem('sort'));
    if (sort && ['name', 'cpu', 'mem'].includes(sort.key)) {
      sortKey = sort.key;
      ascending = !!sort.ascending;
    }
  } catch (e) {}
  updateSort();
  document.querySelectorAll('[data-sort]').forEach(button => button.onclick = () => {
    const key = button.dataset.sort;
    ascending = key === sortKey ? !ascending : key === 'name';
    sortKey = key;
    saveSetting('sort', JSON.stringify({key, ascending}));
    updateSort();
    applyFilters();
  });
  $('search').oninput = applyFilters;
  $('active').onclick = () => { activeOnly = !activeOnly; applyFilters(); };
  $('reset').onclick = resetFilters;
}
