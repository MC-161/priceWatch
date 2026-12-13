/** readPage in a real browser, because what it checks (is the price visible?) needs real layout. */
import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { chromium } from 'playwright-core';
import { readPage } from '../extension/reader.js';
import { anyBrowser, howTo } from './browser.js';

const ADDRESS = 'https://shop.example/kettle';
const skip = anyBrowser ? false : howTo;
let browser, tab, html;

before(async () => {
  if (skip) return;
  browser = await chromium.launch({ executablePath: anyBrowser, headless: true });
  tab = await browser.newPage();
  await tab.route('**/*', route => route.fulfill({ contentType: 'text/html; charset=utf-8', body: html })); // nothing leaves this computer
});
after(() => browser?.close());

async function read(page, address = ADDRESS) {
  html = page;
  await tab.goto(address);
  return tab.evaluate(readPage);
}

const data = product => `<script type="application/ld+json">${JSON.stringify({ '@type': 'Product', name: 'Kettle', ...product })}</script>`;
const offer = (price, more = {}) => ({ offers: { '@type': 'Offer', price, priceCurrency: 'GBP', ...more } });
const it = (name, fn) => test(name, { skip }, fn);

it('reads the product data when the page shows the same price', async () => {
  const p = await read(`<title>Shop</title>${data({ name: 'Driver&apos;s  kit', image: '/k.jpg', ...offer('1299.00') })}<h1>x</h1>£1,299.00`);
  assert.deepEqual(p, { url: ADDRESS, name: "Driver's kit", image: 'https://shop.example/k.jpg', price: '1299.00', currency: 'GBP', sure: true });
});

it('has no picture when the page gives none', async () => {
  assert.equal((await read(`${data(offer('20'))}<p>£20.00`)).image, null);
  assert.equal((await read(`${data({ image: '', ...offer('20') })}<p>£20.00`)).image, null);
});

it('is not sure when the page shows another price, or hides this one', async () => {
  assert.equal((await read(`${data(offer('20'))}<p>£25.00`)).sure, false);
  assert.equal((await read(`${data(offer('20'))}<p style="display:none">£20.00</p>`)).sure, false);
  assert.equal((await read(`${data(offer('9.99'))}<p>£59.99`)).sure, false, '9.99 is only part of 59.99');
});

it('is not sure when the data is about another product', async () => {
  const p = await read(`${data({ url: 'https://shop.example/toaster', ...offer('20') })}<p>£20.00`);
  assert.equal(p.price, '20');
  assert.equal(p.sure, false);
  assert.equal((await read(`${data({ url: `${ADDRESS}/`, ...offer('20') })}<p>£20.00`)).sure, true, 'a trailing slash is the same page');
});

it('is not sure when options have different prices', async () => {
  const offers = [offer('30').offers, offer('20').offers];
  const p = await read(`${data({ offers })}<p>£20.00 £30.00`);
  assert.equal(p.price, '20');
  assert.equal(p.sure, false);
  assert.equal((await read(`${data({ offers: { lowPrice: '20', highPrice: '30', priceCurrency: 'GBP' } })}<p>£20.00`)).sure, false);
});

it('skips an old price and reads microdata and meta tags', async () => {
  const priceSpecification = [{ priceType: 'https://schema.org/StrikethroughPrice', price: 50, priceCurrency: 'GBP' }, { price: 40, priceCurrency: 'GBP' }];
  assert.equal((await read(`${data({ offers: { priceSpecification } })}<p>£40`)).price, '40');
  const micro = await read('<div itemscope><meta itemprop="priceCurrency" content="EUR"><b itemprop="price" content="12,50">12,50 €</b></div>');
  assert.deepEqual([micro.price, micro.currency, micro.sure], ['12.50', 'EUR', true]);
  const meta = await read('<meta property="product:price:amount" content="7.00"><meta property="product:price:currency" content="GBP"><p>£7');
  assert.deepEqual([meta.price, meta.currency, meta.sure], ['7.00', 'GBP', true]);
});

it('never guesses from the text, and survives broken data', async () => {
  const p = await read('<title>T</title><script type="application/ld+json">{oops</script><h1>Teapot &amp; cup</h1><p>Only £20 today');
  assert.deepEqual([p.name, p.price, p.sure], ['Teapot & cup', null, false]);
  assert.equal((await read(`${data(offer('0'))}<p>£0`)).price, null);
  assert.equal((await read(`${data({ image: 'javascript:alert(1)', ...offer('20') })}<p>£20`)).image, null);
});
