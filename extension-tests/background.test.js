import assert from 'node:assert/strict';
import { beforeEach, test } from 'node:test';
import { fakeChrome, fakeNetwork, realApp } from './fakes.js';

globalThis.chrome = fakeChrome();
await import('../extension/background.js');

const KEY = 'k', URL_ = 'https://shop.example/kettle';
const good = { url: URL_, price: '20.00', currency: 'GBP', sure: true };
let saved;

/** Open a page and wait until the extension has finished with it (it lets the page settle for 1.5s). */
async function open(url = URL_, { page = good, manual = true, price = () => ({ json: { saved: true, product: { atYourPrice: false } } }) } = {}) {
  saved = [];
  chrome.badge = null;
  chrome.reads = 0;
  chrome.page = page;
  const sent = fakeNetwork({ 47810: realApp(KEY, 47810, {
    '/lookup': { json: { product: { id: 1, manual } } },
    '/price': body => { saved.push(body); return price(body); },
  }) });
  chrome.visit(7, { status: 'complete' }, { url });
  await new Promise(done => setTimeout(done, 1900));
  return sent;
}

beforeEach(async () => {
  await chrome.storage.local.set({ key: KEY });
  chrome.allowed = ['https://shop.example/*'];
});

test('saves the price on a shop you allowed', async () => {
  await open();
  assert.deepEqual(saved, [{ url: URL_, price: '20.00', currency: 'GBP', confirmed: false }]);
  assert.equal(chrome.badge, '✓');
});

test('says when it is at your price', async () => {
  await open(URL_, { price: () => ({ json: { saved: true, product: { atYourPrice: true } } }) });
  assert.equal(chrome.badge, '★');
});

test('a shop you did not allow is not read, and Price Watch is not told of the visit', async () => {
  const sent = await open('https://other.example/a');
  assert.equal(chrome.reads, 0);
  assert.equal(sent.length, 0);
  assert.equal(chrome.badge, null);
});

test('an unsure price or an unknown currency is never saved', async () => {
  for (const page of [{ ...good, sure: false }, { ...good, currency: null }]) {
    await open(URL_, { page });
    assert.deepEqual(saved, []);
    assert.equal(chrome.badge, '?');
  }
});

test('a page you have since left is not saved as this one', async () => {
  await open(URL_, { page: { ...good, url: 'https://shop.example/toaster' } });
  assert.deepEqual(saved, []);
  assert.equal(chrome.badge, null);
});

test('a product Price Watch checks itself is left alone', async () => {
  await open(URL_, { manual: false });
  assert.equal(chrome.reads, 0);
});

test('a big change waits for you', async () => {
  await open(URL_, { price: () => ({ status: 409, json: { detail: 'Big change', confirm: true } }) });
  assert.equal(saved[0].confirmed, false);
  assert.equal(chrome.badge, '?');
});
