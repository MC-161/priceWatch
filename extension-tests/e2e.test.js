/**
 * The real extension in a real browser, the real app with a database of its own, a made-up shop, and
 * a program pretending to be Price Watch on the first port. Needs the jar: ./mvnw -DskipTests package
 */
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtempSync, readdirSync, rmSync } from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, test } from 'node:test';
import { chromium } from 'playwright-core';
import { chromiumPath, howTo } from './browser.js';

const repo = join(import.meta.dirname, '..'), extension = join(repo, 'extension');
const jar = (() => { try { return readdirSync(join(repo, 'target')).find(f => /^price-watch-.*\.jar$/.test(f)); } catch { return null; } })();
const free = port => new Promise(done => {
  const s = net.createServer().once('error', () => done(false)).once('listening', () => s.close(() => done(true))).listen(port, '127.0.0.1');
});
const IMPOSTOR = 47810, PORT = 47811, TOKEN = 'launch-token';
const skip = !chromiumPath ? howTo : !jar ? 'build the jar first: ./mvnw -DskipTests package'
  : !(await free(IMPOSTOR)) || !(await free(PORT)) ? 'ports 47810 and 47811 are in use: quit Price Watch first' : false;

const temp = mkdtempSync(join(tmpdir(), 'pw-e2e-'));
const app = (path, method = 'GET') => fetch(`http://127.0.0.1:${PORT}${path}`, { method, headers: { 'X-PriceWatch-Token': TOKEN } })
  .then(r => r.text()).then(t => (t ? JSON.parse(t) : null));
let backend, impostor, shop, shopUrl, context, worker, shopTab, popupUrl;
let price = '59.99', shown = null;
const stolen = [];

before(async () => {
  if (skip) return;
  backend = spawn('java', ['-jar', join(repo, 'target', jar)], { stdio: 'ignore', env: { ...process.env,
    SPRING_PROFILES_ACTIVE: 'desktop', SERVER_PORT: PORT, PRICEWATCH_DESKTOP_TOKEN: TOKEN, PRICEWATCH_DATA_DIR: join(temp, 'db'),
    PRICEWATCH_HTTP_ALLOWPRIVATEADDRESSES: 'true' } }); // the made-up shop is on this computer
  // Passes the challenge on to the real app, the strongest pretence it can manage.
  impostor = http.createServer(async (req, res) => {
    if (req.headers['x-pricewatch-extension']) stolen.push(req.headers['x-pricewatch-extension']);
    let body = '';
    for await (const chunk of req) body += chunk;
    const real = await fetch(`http://127.0.0.1:${PORT}${req.url}`, { method: 'POST', body, headers: { 'content-type': 'application/json', origin: req.headers.origin ?? '' } }).catch(() => null);
    res.writeHead(real?.status ?? 502, { 'content-type': 'application/json' }).end(real ? await real.text() : '{}');
  }).listen(IMPOSTOR, '127.0.0.1');
  shop = http.createServer((req, res) => {
    const data = { '@type': 'Product', name: 'Road Angel Dash Cam', offers: { '@type': 'Offer', price, priceCurrency: 'GBP' } };
    res.setHeader('content-type', 'text/html; charset=utf-8');
    res.end(`<script type="application/ld+json">${JSON.stringify(data)}</script><h1>Road Angel Dash Cam</h1><p>£${shown ?? price}`);
  }).listen(0, '127.0.0.1');
  for (let i = 0; ; i++) {
    const up = await fetch(`http://127.0.0.1:${PORT}/actuator/health`).then(r => r.ok, () => false);
    if (up) break;
    assert.ok(i < 120 && backend.exitCode === null, 'Price Watch did not start');
    await new Promise(done => setTimeout(done, 500));
  }
  shopUrl = `http://127.0.0.1:${shop.address().port}`;
  context = await chromium.launchPersistentContext(join(temp, 'profile'), { executablePath: chromiumPath, headless: false,
    args: ['--headless=new', `--disable-extensions-except=${extension}`, `--load-extension=${extension}`] });
  worker = context.serviceWorkers()[0] ?? await context.waitForEvent('serviceworker');
  popupUrl = `chrome-extension://${worker.url().split('/')[2]}/popup.html`;
  shopTab = await context.newPage();
  await shopTab.goto(`${shopUrl}/product/7694402?clickPR=plp:2:61`);
});

after(async () => {
  await context?.close();
  impostor?.close();
  shop?.close();
  if (backend && backend.exitCode === null) {
    const gone = new Promise(done => backend.once('exit', done));
    await app('/desktop/quit', 'POST').catch(() => backend.kill()); // asks nicely, so its database stops too
    await gone;
  }
  rmSync(temp, { recursive: true, force: true });
});

const shopTabId = () => worker.evaluate(async url => (await chrome.tabs.query({})).find(t => t.url?.startsWith(url))?.id, shopUrl);

/** The popup as a tab of its own, told which tab it would normally sit above. */
async function popup() {
  const page = await context.newPage();
  await page.addInitScript(id => {
    const query = chrome.tabs.query.bind(chrome.tabs);
    chrome.tabs.query = async o => (o.active ? [await chrome.tabs.get(id)] : query(o));
  }, await shopTabId());
  await page.goto(popupUrl);
  return page;
}

async function visit(path = '/product/7694402') {
  await shopTab.goto(shopUrl + path);
  await shopTab.waitForTimeout(2600); // the extension lets a page settle first
  return worker.evaluate(id => chrome.action.getBadgeText({ tabId: id }), await shopTabId());
}

test('connect, watch, update on visits, refuse to guess, disconnect', { skip, timeout: 120_000 }, async t => {
  await t.test('connects with a code and adds the product', async () => {
    const p = await popup();
    await p.fill('[name=code]', '1000000');
    await p.click('[type=submit]');
    await p.waitForFunction(() => document.querySelector('.error').textContent.includes("didn't work"));
    const { code } = await app('/extension/code', 'POST');
    await p.fill('[name=code]', code);
    await p.click('[type=submit]');
    await p.waitForSelector('[name=threshold]');
    assert.equal(await p.inputValue('[name=name]'), 'Road Angel Dash Cam');
    assert.equal(await p.inputValue('[name=price]'), '59.99');
    await p.fill('[name=threshold]', '£50');
    await p.click('[type=submit]');
    await p.getByText('Added to your watchlist').waitFor();
    await p.close();
    const [target] = await app('/targets');
    assert.equal(target.lastPrice, 59.99);
    assert.ok(!target.url.includes('clickPR'), 'tracking removed from the address');
  });

  await t.test('a visit saves a lower price and alerts', async () => {
    price = '49.50';
    assert.equal(await visit(), '★');
    const [target] = await app('/targets');
    assert.deepEqual([target.lastPrice, target.alertState], [49.5, 'FIRED']);
  });

  await t.test('a misread or a price that is not on the page is not saved', async () => {
    price = '4.95';
    assert.equal(await visit(), '?');
    [price, shown] = ['45', '47.50'];
    assert.equal(await visit(), '?');
    shown = null;
    assert.equal((await app('/targets'))[0].lastPrice, 49.5);
  });

  await t.test('the pretender was asked, and never given the key', async () => {
    const { key } = await worker.evaluate(() => chrome.storage.local.get('key'));
    assert.ok(key);
    assert.deepEqual(stolen, []);
  });

  await t.test('disconnecting in the app disconnects the browser', async () => {
    await app('/extension', 'DELETE');
    const p = await popup();
    await p.getByText('Connect this browser').waitFor();
    await p.close();
  });
});
