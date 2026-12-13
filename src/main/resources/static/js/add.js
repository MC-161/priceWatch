import { api, ApiError, money, esc, icon, busy, productImage, typedPrice } from './common.js';

const findForm = document.getElementById('find-form');
const urlInput = document.getElementById('url');
const found = document.getElementById('found');
const alertStep = document.getElementById('step-alert');
const alertForm = document.getElementById('alert-form');
const alertIntro = document.getElementById('alert-intro');

let preview = null;   // the last "Find price" answer
let chosen = null;    // { selector, price }, or { manual: true, price } when the person enters prices

function showError(fieldId, message) {
  const input = document.getElementById(fieldId);
  const slot = document.getElementById(`${fieldId}-error`);
  if (input) input.setAttribute('aria-invalid', message ? 'true' : 'false');
  if (slot) slot.innerHTML = message ? `<p class="error">${icon('alert')}<span>${esc(message)}</span></p>` : '';
}

function validUrl(value) {
  try {
    const u = new URL(value);
    return u.protocol === 'http:' || u.protocol === 'https:';
  } catch {
    return false;
  }
}

urlInput.addEventListener('blur', () => {
  if (urlInput.value && !validUrl(urlInput.value.trim())) {
    showError('url', 'Enter the full address, starting with https://');
  }
});
urlInput.addEventListener('input', () => showError('url', ''));

findForm.addEventListener('submit', async e => {
  e.preventDefault();
  const url = urlInput.value.trim();
  if (!validUrl(url)) {
    showError('url', 'Enter the full address, starting with https://');
    urlInput.focus();
    return;
  }
  showError('url', '');
  resetChoice();
  found.innerHTML = scanning(url);
  await busy(document.getElementById('find-btn'), async () => {
    try {
      preview = await api('/targets/preview', { method: 'POST', body: { url } });
      renderCandidates();
    } catch (err) {
      found.innerHTML = '';
      if (err.data?.manual) return offerByHand(url, err.message);
      showError('url', err.message);
      urlInput.focus();
    }
  });
});

/** One request, so no made-up steps: just the shop being read, and a word if it's slow. */
function scanning(url) {
  return `<div class="scan"><div class="scan-frame" aria-hidden="true"><i></i><i></i><i></i><i></i><i></i></div>
    <div><strong>Reading ${esc(new URL(url).host)}</strong>
    <p class="sub">Looking for prices. Shops that draw prices with scripts can take up to 20 seconds.</p></div></div>`;
}

/**
 * The shop refuses automated visitors (Argos, Currys). Its page is never fetched again: the
 * person enters the price, and history, the target and alerts work as they do for any product.
 */
function offerByHand(url, reason) {
  const host = new URL(url).host;
  preview = { url, title: null, currency: 'GBP', imageUrl: null, candidates: [] };
  found.innerHTML = `<div class="byhand">
    <h3>${esc(host)} can't be checked automatically</h3>
    <p>${esc(reason)} You can still track it here: enter the price yourself, and Price Watch keeps the
      history, reminds you to look again and alerts you at your price.</p>
    ${byHandForm(url)}
    <p class="hint">To skip the typing, <a href="/status#browser">connect the browser extension</a>: it saves the price when you open the page.</p>
    <p class="hint">Is it sold somewhere else too? Paste that shop's page above and the checks may be automatic.</p></div>`;
  wireByHand();
  document.getElementById('now').focus();
}

function byHandForm(url) {
  return `<form id="byhand-form" class="field" novalidate>
    <label for="now">Price on the page now</label>
    <div class="inline-row">
      <input class="num byhand-price" id="now" inputmode="decimal" autocomplete="off" placeholder="49.99" aria-describedby="now-error">
      <button class="btn btn-primary" type="submit">Use this price</button>
      <a class="btn btn-quiet" href="${esc(url)}" target="_blank" rel="noopener noreferrer">${icon('external')}Open the page<span class="visually-hidden"> (opens in a new tab)</span></a>
    </div>
    <div id="now-error" role="alert"></div></form>`;
}

function wireByHand() {
  document.getElementById('byhand-form').addEventListener('submit', e => {
    e.preventDefault();
    const price = typedPrice(document.getElementById('now').value);
    if (!price) {
      showError('now', 'Enter the price you see, such as 49.99');
      document.getElementById('now').focus();
      return;
    }
    showError('now', '');
    found.querySelectorAll('input[name=candidate]').forEach(x => { x.checked = false; });
    choose({ manual: true, price: Number(price) });
  });
}

function candidateItem(c, i) {
  const notes = [];
  const fromData = c.origin === 'data';
  if (fromData) notes.push(`<span>From the page's product data, so a redesign won't break it</span>`);
  if (c.matchesStructuredData) notes.push(`<span>${icon('check')} ${fromData ? 'Also shown on the page' : 'Matches the product data on the page'}</span>`);
  if (c.looksLikeOldPrice) notes.push(`<span>${icon('alert')} Looks like an old or discount price</span>`);
  if (c.looksLikeOtherAmount) notes.push(`<span>${icon('alert')} Looks like an add-on, delivery cost or another product</span>`);
  if (!fromData) notes.push(`<span>Selector <code>${esc(c.selector)}</code></span>`); // a data path says nothing a person can check
  return `<li class="candidate ${c.looksLikeOldPrice ? 'old' : ''} ${c.looksLikeOtherAmount ? 'other' : ''}">
    <label>
      <input type="radio" name="candidate" value="${i}">
      <span class="price">${esc(money(c.price, preview.currency || 'GBP'))}</span>
      <span class="context">${c.context ? esc(c.context) : '<span class="visually-hidden">No other text beside it</span>'}</span>
      <span class="meta">${notes.join('')}</span>
    </label></li>`;
}

function renderCandidates() {
  const list = preview.candidates;
  const title = preview.title || preview.imageUrl
    ? `<div class="found-product"><div class="product-thumb media">${productImage({ imageUrl: preview.imageUrl, name: preview.title, host: new URL(preview.url).host })}</div>
        <div><span class="sub">Found</span><div class="found-name">${esc(preview.title || new URL(preview.url).host)}</div></div></div>` : '';
  const pick = list.length
    ? `<fieldset><legend class="visually-hidden">Which price should be watched?</legend>
         <p>Which is the price you want to watch? The likeliest is first. Check the text beside each one.</p>
         <ul class="candidates">${list.map(candidateItem).join('')}</ul></fieldset>`
    : `<div class="problem warn"><p><strong>Couldn't spot a price on that page.</strong>
         ${preview.canRender
           ? 'Price Watch also opened it in your browser in the background, and still found none.'
           : 'This shop may draw its prices with scripts. Install Chrome or Edge and Price Watch will use it to see them.'}
         You can enter the price yourself instead, or give its CSS selector below.</p></div>
       ${byHandForm(preview.url)}`;
  const rendered = preview.rendered && list.length
    ? `<p class="hint">This shop draws its prices with scripts, so Price Watch reads it in your browser, in the
         background. Its checks take a few seconds longer.</p>` : '';
  const unavailable = preview.unavailable
    ? `<div class="problem warn"><p><strong>This product looks out of stock or discontinued.</strong>
         The prices below are probably for other products the page recommends. You can still watch it if a
         price for this product appears below.</p></div>` : '';
  found.innerHTML = `${title}${unavailable}${rendered}${pick}
    <details class="more" ${list.length ? '' : 'open'}>
      <summary>Use my own CSS selector</summary>
      <form id="selector-form" class="field" novalidate>
        <label for="selector">CSS selector of the price element</label>
        <p class="hint" id="selector-hint">In your browser, right-click the price, choose Inspect, and copy a class such as <code>.price</code>.</p>
        <div class="inline-row">
          <input class="grow code" id="selector" autocomplete="off" spellcheck="false" aria-describedby="selector-hint selector-error">
          <button class="btn" type="submit" id="test-btn">Test it</button>
        </div>
        <div id="selector-error" role="alert"></div>
      </form>
    </details>`;
  found.querySelectorAll('input[name=candidate]').forEach(r => r.addEventListener('change', () => {
    const c = list[Number(r.value)];
    choose({ selector: c.selector, price: Number(c.price) });
  }));
  if (!list.length) wireByHand();
  document.getElementById('selector-form').addEventListener('submit', testSelector);
}

async function testSelector(e) {
  e.preventDefault();
  const selector = document.getElementById('selector').value.trim();
  if (!selector) {
    showError('selector', 'Enter a selector to test, such as .price');
    return;
  }
  await busy(document.getElementById('test-btn'), async () => {
    try {
      const res = await api('/targets/preview', { method: 'POST', body: { url: preview.url, selector, currency: preview.currency } });
      const r = res.selectorResult;
      if (r.price === null) {
        showError('selector', r.message);
        resetChoice();
      } else {
        showError('selector', '');
        found.querySelectorAll('input[name=candidate]').forEach(x => { x.checked = false; });
        document.getElementById('selector-error').innerHTML =
          `<p class="status ok">${icon('check')}Found ${esc(money(r.price, preview.currency || 'GBP'))}. Using this one.</p>`;
        choose({ selector, price: Number(r.price) });
      }
    } catch (err) {
      showError('selector', err.message);
    }
  });
}

function resetChoice() {
  chosen = null;
  alertStep.setAttribute('aria-disabled', 'true');
  alertForm.hidden = true;
  alertIntro.hidden = false;
}

function choose(choice) {
  const first = chosen === null;
  const { price } = choice;
  chosen = choice;
  document.getElementById('remind-field').hidden = !choice.manual;
  document.getElementById('interval-field').hidden = Boolean(choice.manual);
  document.getElementById('form-problem').innerHTML = '';
  alertStep.removeAttribute('aria-disabled');
  alertIntro.hidden = true;
  alertForm.hidden = false;
  const currency = document.getElementById('currency');
  if (preview.currency && [...currency.options].some(o => o.value === preview.currency)) currency.value = preview.currency;
  const name = document.getElementById('name');
  if (first) name.value = preview.title || '';
  const threshold = document.getElementById('threshold');
  const suggested = Math.floor(price * 0.9 * 100) / 100;
  threshold.value = suggested.toFixed(2);
  showError('threshold', '');
  updateThresholdHint();
  if (first) alertStep.scrollIntoView({ behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth', block: 'start' });
}

const threshold = document.getElementById('threshold');
threshold.addEventListener('blur', () => {
  if (threshold.value.trim() && !typedPrice(threshold.value)) showError('threshold', 'Enter a price above zero, such as 49.99');
  else showError('threshold', '');
});

// Said in the hint line above the field, not below it: text appearing below on blur would push the
// Start watching button down just as it's being clicked.
threshold.addEventListener('input', updateThresholdHint);
document.getElementById('currency').addEventListener('change', updateThresholdHint);

function updateThresholdHint() {
  if (!chosen) return;
  const hint = document.getElementById('threshold-hint');
  const currency = document.getElementById('currency').value;
  const v = Number(typedPrice(threshold.value));
  if (v >= chosen.price) {
    hint.innerHTML = `<span class="status warn">${icon('alert')}That's at or above today's ${esc(money(chosen.price, currency))}, so you'll get an alert at the first check.</span>`;
  } else {
    hint.textContent = `It's ${money(chosen.price, currency)} now. We've suggested 10% less; change it to the price you'd pay.`;
  }
}

alertForm.addEventListener('submit', async e => {
  e.preventDefault();
  if (!chosen) return;
  const value = typedPrice(threshold.value);
  if (!value) {
    showError('threshold', 'Enter a price above zero, such as 49.99');
    threshold.focus();
    return;
  }
  const common = {
    name: document.getElementById('name').value.trim() || null,
    url: preview.url,
    threshold: value,
    currency: document.getElementById('currency').value,
  };
  const every = Number(alertForm.querySelector(`input[name=${chosen.manual ? 'remind' : 'interval'}]:checked`).value);
  const body = chosen.manual
    ? { ...common, price: chosen.price, intervalSeconds: every }
    : { ...common, selector: chosen.selector, intervalSeconds: every, imageUrl: preview.imageUrl || null };
  await busy(document.getElementById('save-btn'), async () => {
    try {
      const created = await api(chosen.manual ? '/targets/manual' : '/targets', { method: 'POST', body });
      location.href = `/watch/${created.id}?new=1`;
    } catch (err) {
      const fields = err instanceof ApiError ? err.errors : {};
      const shown = ['name', 'threshold'].filter(f => fields[f]);
      shown.forEach(f => showError(f, fields[f]));
      if (shown.length) {
        document.getElementById(shown[0]).focus();
      } else {
        document.getElementById('form-problem').innerHTML =
          `<div class="problem"><p><strong>Couldn't save it.</strong> ${esc(fields.url || fields.selector || err.message)}</p></div>`;
      }
    }
  });
});

// Arriving with ?url= (from the ⌘K palette): fill it in and look for prices straight away.
const given = new URLSearchParams(location.search).get('url');
if (given && validUrl(given)) {
  urlInput.value = given;
  history.replaceState(null, '', location.pathname); // a reload shouldn't fetch the page again
  findForm.requestSubmit();
}
