import { addProduct, connect, lookup, savePrice, shopPattern } from './api.js';
import { readTab } from './reader.js';

const view = document.getElementById('view');
const esc = s => String(s ?? '').replace(/[&<>"']/g, c => `&#${c.charCodeAt(0)};`);
const money = (n, currency) => new Intl.NumberFormat('en-GB', { style: 'currency', currency }).format(n);
const DAY = 86400;

/** "£1,299.00", "49,99" and "80" as a plain number; null if it isn't clearly one price. */
function typedPrice(text) {
  const s = text.trim().replace(/^[^\d]+|[^\d]+$/g, '');
  const plain = /^\d{1,3}(,\d{3})+(\.\d{1,2})?$/.test(s) ? s.replaceAll(',', '') : s.replace(/^(\d+),(\d{1,2})$/, '$1.$2');
  return /^\d+(\.\d{1,2})?$/.test(plain) && Number(plain) > 0 ? plain : null;
}

let tab;
let page;

/** Run a form's action once at a time, and show what went wrong next to its button. */
function onSubmit(action) {
  const form = view.querySelector('form');
  form.addEventListener('submit', async e => {
    e.preventDefault();
    const button = form.querySelector('[type=submit]');
    const error = form.querySelector('.error');
    button.disabled = true;
    error.textContent = '';
    try {
      await action(new FormData(form), form);
    } catch (err) {
      if (err.kind === 'closed' || err.kind === 'unconnected') showProblem(err);
      else error.textContent = err.message;
    } finally {
      button.disabled = false;
    }
  });
}

function showProblem(err) {
  if (err.kind === 'unconnected') return showConnect();
  view.innerHTML = `<h2>${err.kind === 'closed' ? 'Open Price Watch' : 'Something went wrong'}</h2>
    <p class="soft">${esc(err.message)}${err.kind === 'closed' ? ' Start it, then try again.' : ''}</p>
    <button type="button">Try again</button>`;
  view.querySelector('button').addEventListener('click', start);
}

function showConnect() {
  view.innerHTML = `<form><h2>Connect this browser</h2>
    <p class="soft">In Price Watch, open the setup guide’s “Browser extension” step, get a code and type it here.</p>
    <label>Code<input class="code" name="code" inputmode="numeric" autocomplete="off" maxlength="8" placeholder="000 0000" required autofocus></label>
    <p class="error" role="alert"></p><button type="submit">Connect</button></form>`;
  view.querySelector('input').focus();
  onSubmit(async data => {
    await connect(data.get('code'));
    await start();
  });
}

function priceFields(price, currency, fixed) {
  const options = [...new Set([currency ?? 'GBP', 'GBP', 'EUR', 'USD'])];
  return `<div class="pair"><label>Price on the page<input name="price" inputmode="decimal" autocomplete="off" required value="${esc(price)}"></label>
    <label>Currency<select name="currency" ${fixed ? 'disabled' : ''}>${options.map(c => `<option>${esc(c)}</option>`).join('')}</select></label></div>`;
}

function requirePrice(form, name, label) {
  const value = typedPrice(form.elements[name].value);
  if (value) return value;
  form.elements[name].focus();
  throw new Error(`${label} should be a number, such as 49.99.`);
}

function showAdd() {
  const suggested = page.price ? (page.price * 0.9).toFixed(2) : '';
  view.innerHTML = `<form><label>Name<input name="name" maxlength="120" required value="${esc(page.name)}"></label>
    ${priceFields(page.price, page.currency)}
    <label>Alert me at or below<input name="threshold" inputmode="decimal" autocomplete="off" required value="${suggested}"></label>
    <p class="soft">${page.price ? 'Check the price matches the page.' : 'This page doesn’t say its price in a way the extension can read. Type what you see.'}
      If this shop allows automatic checks, add the link in Price Watch instead.</p>
    <p class="error" role="alert"></p><button type="submit">Start watching</button></form>`;
  onSubmit(async (data, form) => {
    const price = requirePrice(form, 'price', 'The price');
    const threshold = requirePrice(form, 'threshold', 'The alert price');
    await showProduct(await addProduct({
      url: tab.url, name: data.get('name'), price, threshold, currency: data.get('currency'),
      imageUrl: page.image, intervalSeconds: DAY,
    }), 'Added to your watchlist.');
  });
}

async function showProduct(p, note) {
  const origins = [shopPattern(tab.url)];
  const allowed = await chrome.permissions.contains({ origins });
  const shop = esc(new URL(tab.url).hostname.replace(/^www\./, ''));
  view.innerHTML = `<h2>${esc(p.name ?? page.name)}</h2>
    <div class="now ${p.atYourPrice ? 'hit' : ''}"><span class="soft">${p.atYourPrice ? 'At your price' : 'Last price'}</span>
      <span class="amount">${p.price == null ? 'None yet' : money(p.price, p.currency)}</span>
      <span class="soft">Your price ${money(p.threshold, p.currency)}</span></div>
    ${note ? `<p>${esc(note)}</p>` : ''}
    ${!p.manual ? '<p class="soft">Price Watch checks this one by itself.</p>' : `
      <form>${priceFields(page.price ?? '', p.currency, true)}
        <p class="error" role="alert"></p><button type="submit">Save price</button></form>
      ${allowed ? `<p class="soft">Opening this page on ${shop} also updates the price.</p>`
        : `<button class="quiet" type="button" id="allow">Update when I visit ${shop}</button>
           <p class="soft">Lets the extension read ${shop} pages you open, to save prices you’re watching.</p>`}`}`;
  if (!p.manual) return;

  let confirmed = null; // the price the person has been asked about
  onSubmit(async (data, form) => {
    const price = requirePrice(form, 'price', 'The price');
    if (page.currency && page.currency !== p.currency && price === page.price) {
      throw new Error(`The page shows ${page.currency}, but you’re watching this in ${p.currency}.`);
    }
    try {
      const r = await savePrice(tab.url, price, p.currency, confirmed === price);
      await showProduct(r.product, r.saved ? 'Price saved.' : 'Already up to date.');
    } catch (err) {
      if (!err.data?.confirm) throw err;
      confirmed = price;
      form.querySelector('[type=submit]').textContent = `Yes, save ${money(price, p.currency)}`;
      throw err;
    }
  });
  // Asked for straight from the click: the browser only shows its question then.
  view.querySelector('#allow')?.addEventListener('click', async () => {
    if (await chrome.permissions.request({ origins })) showProduct(p, 'Done. Opening this page now updates the price.');
  });
}

async function start() {
  view.innerHTML = '<p class="soft">Reading this page…</p>';
  try {
    [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    const { key } = await chrome.storage.local.get('key');
    if (!key) return showConnect();
    page = /^https?:/.test(tab?.url ?? '') ? await readTab(tab.id) : null;
    if (!page) {
      view.innerHTML = '<h2>Open a product page</h2><p class="soft">Go to the product in a shop, then click Price Watch again.</p>';
      return;
    }
    const product = await lookup(tab.url);
    if (product) await showProduct(product);
    else showAdd();
  } catch (err) {
    showProblem(err);
  }
}

start();
