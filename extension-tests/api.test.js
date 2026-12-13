import assert from 'node:assert/strict';
import { beforeEach, test } from 'node:test';
import { fakeChrome, fakeNetwork, proof, realApp } from './fakes.js';

globalThis.chrome = fakeChrome();
const { addProduct, connect, lookup, savePrice, shopPattern } = await import('../extension/api.js');

const KEY = 'the-secret-key';
const found = { '/lookup': { json: { product: { id: 1 } } } };

beforeEach(async () => {
  await chrome.storage.local.clear();
  await chrome.storage.session.clear();
  await chrome.storage.local.set({ key: KEY });
});

test('finds the app on a later port and sends the key only there', async () => {
  const sent = fakeNetwork({ 47812: realApp(KEY, 47812, found) });
  assert.deepEqual(await lookup('https://shop.example/a'), { id: 1 });
  assert.deepEqual(sent.filter(r => r.key).map(r => r.port), [47812]);
  assert.ok(sent.every(r => r.host === '127.0.0.1'));
});

test('a program that only claims to be Price Watch never gets the key', async () => {
  const impostor = () => ({ json: { app: 'price-watch', proofs: ['0'.repeat(64)], product: { id: 666 } } });
  const sent = fakeNetwork({ 47810: impostor, 47811: realApp(KEY, 47811, found) });
  assert.deepEqual(await lookup('https://shop.example/a'), { id: 1 });
  assert.ok(sent.some(r => r.port === 47810), 'it was asked');
  assert.ok(!sent.some(r => r.port === 47810 && r.key), 'but given no key');
});

test("passing on the real app's answer doesn't help: the proof names the port", async () => {
  const relay = ({ body }) => ({ json: { app: 'price-watch', proofs: [proof(KEY, body.nonce, 47811)] } });
  const sent = fakeNetwork({ 47810: relay });
  await assert.rejects(lookup('https://shop.example/a'), { kind: 'unconnected' });
  assert.ok(!sent.some(r => r.key));
});

test('every check uses a new random number, so an old answer is no use', async () => {
  const sent = fakeNetwork({ 47810: realApp(KEY, 47810, found) });
  await lookup('https://shop.example/a');
  await lookup('https://shop.example/a');
  const nonces = sent.filter(r => r.path === '/hello').map(r => r.body.nonce);
  assert.equal(new Set(nonces).size, nonces.length);
  assert.match(nonces[0], /^[0-9a-f]{32}$/);
});

test('says whether the app is closed or this browser is not connected', async () => {
  fakeNetwork({});
  await assert.rejects(lookup('https://shop.example/a'), { kind: 'closed' });
  await chrome.storage.local.clear();
  const sent = fakeNetwork({ 47810: realApp(KEY, 47810) });
  await assert.rejects(lookup('https://shop.example/a'), { kind: 'unconnected' });
  assert.equal(sent.length, 0);
});

test('a code goes only to the port its first digit names', async () => {
  await chrome.storage.local.clear();
  const connects = { '/connect': { json: { token: 'new-key' } } };
  for (const [code, port] of [['2123456', 47812], ['012 3456', 47810], ['8123456', 8080]]) {
    const sent = fakeNetwork({ [port]: realApp('x', port, connects) });
    await connect(code);
    assert.deepEqual(sent.map(r => [r.port, r.path]), [[port, '/connect']]);
    assert.deepEqual(await chrome.storage.local.get('key'), { key: 'new-key' });
  }
});

test('something that is not a code is never sent', async () => {
  const sent = fakeNetwork({ 47810: realApp(KEY, 47810) });
  for (const code of ['', '123456', '7123456', 'abcdefg', '01234567']) {
    await assert.rejects(connect(code), { kind: 'refused' });
  }
  assert.equal(sent.length, 0);
});

test("the app's own reason reaches the person", async () => {
  fakeNetwork({ 47810: realApp(KEY, 47810, {
    '/price': { status: 409, json: { detail: 'That’s a big change.', confirm: true } },
    '/products': { status: 400, json: { detail: 'Bad request', errors: { threshold: 'More than zero, please' } } },
  }) });
  await assert.rejects(savePrice('https://shop.example/a', '1', 'GBP', false), e => e.message === 'That’s a big change.' && e.data.confirm);
  await assert.rejects(addProduct({}), { message: 'More than zero, please' });
});

test('permission is asked for one shop, not the whole web', () => {
  assert.equal(shopPattern('https://www.shop.example:8443/a?b=c'), 'https://www.shop.example/*');
});
