// Проверка локального интерфейса в Chromium с управляемыми ответами Native.
'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require('playwright');

function mockBridge() {
  window.calls = [];
  window.Native = {
    getIcon: () => '',
    deviceInfo: () => JSON.stringify({model:'Samsung Galaxy S24+', android:'14', soc:'Exynos'}),
    setInterval: ms => calls.push(['interval', ms]),
    setPaused: value => calls.push(['pause', value]),
    forceStop: (id, pkg) => calls.push(['stop', id, pkg]),
    details: (id, pid) => calls.push(['details', id, pid]),
    requestPermission: () => calls.push(['permission'])
  };
}

function snapshot(i = 0, state = 'ready') {
  const mb = 1024 * 1024;
  const sys = {
    cpu:{total:22 + 15 * Math.sin(i), cores:Array.from({length:10}, () => ({online:true, freq:2120000, load:21}))},
    gpu:{load:10 + i % 8, mhz:990}, zones:[['G3D', 44.5]]
  };
  const apps = {};
  if (state === 'ready') {
    sys.procs = [];
    function app(id, label, name, load, rss, flags) {
      const pkg = 'dev.test.' + name;
      apps[(10000 + id) + '|' + pkg] = {pkg, label, ...flags};
      sys.procs.push([id, 10000 + id, 1, pkg, 'S', load, rss * mb, 8]);
    }
    app(101, 'Браузер', 'browser', 8, 390 + i);
    sys.procs.push([345, 10101, 101, 'dev.test.browser:renderer', 'R', 9, 50 * mb, 2]);
    app(102, 'Музыка', 'music', 0, 620);
    app(103, 'Галерея', 'photos', 2, 180);
    app(104, 'Карты', 'maps', 4, 201);
    app(105, 'Сообщения', 'chat', 0, 97);
    app(106, 'Часы', 'clock', null, 65);
    app(107, 'Интерфейс системы', 'systemui', 2, 167, {system:true, critical:true});
    for (let j = 0; j < 91; j++) sys.procs.push([500 + j, 0, 2, '[kworker/' + j + ']', 'I', 0, 0, 1]);
    sys.thermal = {status:0, temps:[['AP', 0, 42.5, 0]]};
  }
  return {state, apps, sys, app:{ramTotal:12288 * mb, ramAvailable:(4450 + i) * mb, batteryTemp:32.5,
    batteryLevel:82, batteryMv:4040, batteryMa:-420, charging:false, thermalStatus:0,
    diskTotal:256000 * mb, diskFree:102400 * mb, time:2000 * i, uptime:200000, awake:120000,
    rx:730000 * i, tx:45670 * i}};
}

async function run(page) {
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  page.setDefaultTimeout(4500);
  await page.addInitScript(mockBridge);
  await page.goto(pathToFileURL(path.resolve(__dirname, '../assets/index.html')).href);
  const send = async (i, state) => page.evaluate(s => window.onSnapshot(s), snapshot(i, state));
  const click = selector => page.locator(selector).first().click();
  const shown = selector => page.locator(selector).first().isVisible();
  const text = selector => page.locator(selector).first().textContent();
  const back = () => page.evaluate(() => window.onBack());
  const last = () => page.evaluate(() => calls[calls.length - 1]);
  const filter = value => page.fill('#search', value);
  const browser = '[data-key="dev.test.browser"]';
  const music = '[data-key="dev.test.music"]';
  assert.deepEqual(errors, []);
  await send(0, 'absent');
  assert(await shown('#local'));
  assert(!(await shown('#monitor')));
  await click('.localRow');
  assert(await shown('#perf-mem'));
  await back();
  await click('#banner button');
  assert(await shown('#tab-info'));
  await back();
  await send(1, 'permission');
  await click('#banner button');
  assert.deepEqual(await last(), ['permission']);
  await send(2);
  assert.equal(await text('.name span'), 'Браузер');
  assert.equal(await text(browser + ' .val'), '17%');
  await click('[data-jump=temp]');
  assert.equal(await text('#tStatus'), 'Нормально');
  assert(!(await shown('#legendSkin')));
  await back();
  await click('[data-sort=mem]');
  assert.equal(await text('.name span'), 'Музыка');
  await click('[data-sort=mem]');
  assert.equal(await text('.name span'), 'Часы');
  await click('[data-sort=cpu]');
  await click('#active');
  assert(!(await shown(music)));
  await click('.sec.apps');
  assert(!(await shown(browser)));
  await click('.sec.apps');
  assert(await shown(browser));
  await filter('не найдено');
  assert(await shown('#reset'));
  await click('#reset');
  await filter('590');
  await click('.row');
  assert.match(await text('.p1'), /kworker\/90/);
  await click('.more');
  assert.equal(await page.locator('.proc').count(), 80);
  await filter('RENDERER');
  assert.equal(await text('.name small'), 'PID 345');
  await filter('345');
  assert.equal(await page.locator('.row').count(), 1);
  await click('.row');
  await click('.proc button');
  const first = await last();
  assert.equal(first[2], 345);
  await back();
  await click('.proc button');
  const next = await last();
  await page.evaluate(id => onAction(id, 'Поздний ответ'), first[1]);
  assert.doesNotMatch(await text('#mText'), /Поздний/);
  await page.evaluate(id => onAction(id, '  TOTAL PSS: 12288  TOTAL RSS: 25000'), next[1]);
  assert.equal(await text('#mSummary'), 'PSS · 12 МБ');
  await back();
  await back();
  await back();
  assert.equal(await page.inputValue('#search'), '');
  await click(music + ' .row');
  await click('.actions button');
  assert.equal(await text('.name span'), 'Музыка');
  assert.equal(await page.locator(music).count(), 1);
  await click('[data-tab=perf]');
  await send(3);
  await click('[data-tab=temp]');
  await send(4);
  await back();
  assert.equal(await page.evaluate(() => groups.get('dev.test.music').history.cpu.length), 3);
  await click('#pause');
  await send(5);
  assert.equal(await page.evaluate(() => snap.app.time), 8000);
  await click('#pause');
  await send(6);
  assert.equal(await page.evaluate(() => now.rx), null);
  await page.reload();
  await send(7);
  assert.equal(await text('.name span'), 'Музыка');
  await click(music + ' .row');
  await click('.actions button');
  assert(!(await shown('.sec.pinned')));
  assert.equal(await page.locator(music).count(), 1);
  await click('[data-key="dev.test.systemui"] .row');
  assert(await page.isDisabled('.actions .danger'));
  await click(browser + ' .row');
  await click('.actions .danger');
  await click('#mBtns button');
  assert.equal(await page.evaluate(() => calls.filter(c => c[0] === 'stop').length), 0);
  await click('.actions .danger');
  await click('#mBtns .danger');
  const stop = await last();
  assert.deepEqual(stop.slice(2), ['dev.test.browser']);
  await page.evaluate(id => onAction(id, 'Нет связи'), stop[1]);
  assert.equal(await text('#toast'), 'Нет связи');
  await click('.proc button');
  const interrupted = await last();
  await send(8, 'failed');
  assert.equal(await page.locator('.row').count(), 0);
  await page.evaluate(id => onAction(id, 'Поздний ответ'), interrupted[1]);
  assert.match(await text('#mText'), /прервана/);
  await back();
  await send(9);
  assert.equal(await page.evaluate(() => groups.get('dev.test.browser').history.cpu.length), 1);
  await page.evaluate(s => { for (let i = 0; i < 65; i++) onSnapshot(s); }, snapshot(10));
  assert.equal(await page.evaluate(() => groups.get('dev.test.browser').history.cpu.length), 60);
  await page.evaluate(s => {
    s.apps['10101|dev.test.browser'].label = '<img onerror=alert()>'.repeat(12);
    s.app.rx = -1;
    onSnapshot(s);
  }, snapshot(11));
  assert.equal(await page.locator('.name img').count(), 0);
  assert.equal(await page.evaluate(() => now.rx), null);
  await send(12);
  assert.equal(await page.evaluate(() => now.rx), null);
  await send(13);
  assert.equal(await page.evaluate(() => now.rx), 365000);
  await page.selectOption('#interval', '5000');
  assert.deepEqual(await last(), ['interval', 5000]);
  await page.reload();
  await send(14);
  assert.equal(await page.inputValue('#interval'), '5000');
  await click(browser + ' .row');
  for (const [width, height] of [[320, 640], [412, 892], [820, 390]]) {
    await page.setViewportSize({width, height});
    for (const tab of ['perf', 'temp', 'info', 'procs']) {
      await click('[data-tab=' + tab + ']');
      assert(await page.evaluate(() => ['main', 'header', 'nav'].every(selector => {
        const node = document.querySelector(selector);
        return node.scrollWidth <= node.clientWidth;
      })), 'Выход за край экрана: ' + tab + ' ' + width);
    }
  }
  assert.deepEqual(errors, []);
}

(async () => {
  const browser = await chromium.launch({executablePath:process.env.CHROMIUM || undefined});
  try {
    const page = await browser.newPage({viewport:{width:384, height:800}, isMobile:true, hasTouch:true});
    await run(page);
    console.log('UI OK');
  } finally { await browser.close(); }
})().catch(err => { console.error(err); process.exitCode = 1; });
