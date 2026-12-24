import { api, ApiError, money, ago, dateTime, every, esc, label, icon, statusBadge, toast, busy, refreshEvery, productImage, segmented, typedPrice, dial } from './common.js';
import './surface.js';
import { drawChart } from './chart.js';

const id = Number(location.pathname.split('/').pop());
const content = document.getElementById('content');
const isNew = new URLSearchParams(location.search).has('new');
let days = 30;
let showTable = false;
let target = null;
let polls = [];
let alerts = [];
let setRate;
let drawn = 0;   // the period whose line has already been drawn in, so a refresh doesn't replay it

const reached = t => t.lastPrice !== null && Number(t.lastPrice) <= Number(t.threshold);

function checkSummary(t) {
  if (t.manual) return `Updated <span class="sub">${esc(ago(t.lastPriceAt))}</span>`;
  if (t.polling) return statusBadge('quiet', 'Checking now');
  if (!t.lastPolledAt) return statusBadge('quiet', 'First check soon');
  const when = ` <span class="sub">${esc(ago(t.lastPolledAt))}</span>`;
  if (t.lastStatus === 'OK') return statusBadge('ok', 'Found the price') + when;
  if (t.lastStatus === 'PARSE_ERROR') return statusBadge('warn', 'Price not found') + when;
  return statusBadge('bad', "Couldn't load page") + when;
}

/** "Sent" only when it went somewhere a person would see it. */
function sentBadge(to) {
  if (to === 'log') return statusBadge('warn', 'Only logged');
  return statusBadge('ok', to === 'computer' ? 'Passed to your computer' : 'Sent');
}

function firedText() {
  const last = alerts[0];
  const next = 'The next one comes only after the price rises again and drops back.';
  if (last?.status === 'FAILED') return `The alert couldn't be sent. ${next}`;
  if (last?.status === 'PENDING') return `The alert is on its way. ${next}`;
  if (last?.sentTo === 'log') return `The price was reached, but nobody was told: alerts aren't set up. ${next}`;
  return `Alert sent. ${next}`;
}

function alertRow(a) {
  const status = a.status === 'SENT' ? sentBadge(a.sentTo)
    : a.status === 'FAILED' ? statusBadge('bad', "Couldn't send")
    : statusBadge('quiet', a.attempts > 0 ? 'Retrying' : 'Sending');
  const retry = a.status === 'FAILED'
    ? `<button class="btn" type="button" data-retry="${esc(a.id)}">${icon('refresh')}Send again</button>` : status;
  return `<li><span><span class="price num">${esc(money(a.price, target.currency))}</span></span>${retry}
    <span class="when">${esc(dateTime(a.createdAt))}${a.status === 'FAILED' ? ` (gave up after ${a.attempts} attempts)` : ''}</span>
    ${a.status !== 'SENT' && a.lastError ? `<span class="why">${esc(a.lastError)}</span>` : ''}</li>`;
}

function problemRow(p) {
  const what = p.status === 'PARSE_ERROR' ? 'Price not found' : p.httpStatus ? `Site answered ${p.httpStatus}` : "Couldn't load page";
  return `<li><span>${statusBadge(p.status === 'PARSE_ERROR' ? 'warn' : 'bad', what)}</span><span class="when">${esc(ago(p.polledAt))}</span>
    ${p.error ? `<span class="why">${esc(p.error)}</span>` : ''}</li>`;
}

function historyTable() {
  const rows = [...polls].reverse().slice(0, 200).map(p => `<tr><td>${esc(dateTime(p.polledAt))}</td>
    <td class="num">${p.price === null ? '–' : esc(money(p.price, target.currency))}</td>
    <td>${p.status === 'OK' ? 'OK' : p.status === 'PARSE_ERROR' ? 'Price not found' : "Couldn't load page"}</td></tr>`).join('');
  return `<table class="list"><caption class="visually-hidden">Checks, newest first</caption>
    <thead><tr><th scope="col">When</th><th scope="col">Price</th><th scope="col">Result</th></tr></thead><tbody>${rows}</tbody></table>`;
}

// A soft ridge of light with the moving dots over it.
const WAVE = `<svg class="wave" viewBox="0 0 400 220" preserveAspectRatio="none" aria-hidden="true">
  <defs><linearGradient id="wave-a" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#2a1030"/><stop offset="1" stop-color="#6b2f74"/></linearGradient></defs>
  <path d="M0 110 C 90 70, 150 180, 250 150 S 380 60, 400 50 L400 220 L0 220 Z" fill="url(#wave-a)" opacity=".75"/>
</svg><dot-wave></dot-wave>`;

function closeness(t) {
  return t.lastPrice === null ? null : Math.min(100, (Number(t.threshold) / Number(t.lastPrice)) * 100);
}

function headline() {
  const ok = polls.filter(p => p.status === 'OK' && p.price !== null).map(p => Number(p.price));
  if (ok.length === 0) return '';
  const low = Math.min(...ok);
  const change = ((ok[ok.length - 1] - ok[0]) / ok[0]) * 100;
  const dir = change < -0.05 ? 'down' : change > 0.05 ? 'up' : '';
  const words = dir === 'down' ? 'down' : dir === 'up' ? 'up' : 'no change';
  return `<div class="chart-headline">
    <div><span class="sub">Lowest in ${days} days</span><div class="price low">${esc(money(low, target.currency))}</div></div>
    <div class="change ${dir}">${dir ? `${change > 0 ? '+' : '−'}${Math.abs(change).toFixed(1)}%` : '0%'}<div class="sub">${words} over ${days} days</div></div>
  </div>`;
}

function render() {
  const t = target;
  const at = reached(t);
  document.documentElement.classList.toggle('has-reached', at);
  const close = closeness(t);
  document.title = `${label(t)} – Price Watch`;
  const problems = polls.filter(p => p.status !== 'OK').reverse().slice(0, 8);
  const newBanner = isNew && !t.lastPolledAt
    ? `<div class="problem warn" role="status"><p><strong>Added.</strong> The first check is queued; this page updates when it's done.</p></div>` : '';
  const until = iso => iso ? ` until ${new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}` : '';
  const explain = a => a.includes('paused') ? a.replace('for a while', until(t.sourceOpenUntil) || 'for a while')
    : a.includes('slowed down') ? a.replace('for a while', until(t.sourceNextAllowedAt) || 'for a while') : a;
  const attention = t.attention.length
    ? `<div class="problem warn"><p><strong>Needs a look</strong></p>${t.attention.map(a => `<p>${esc(explain(a))}</p>`).join('')}</div>` : '';

  content.innerHTML = `
    <div class="page-head">
      <div class="product-thumb media">${productImage(t)}</div>
      <div class="title">
        <h1>${esc(label(t))}</h1>
        <a class="host-link" href="${esc(t.url)}" target="_blank" rel="noopener noreferrer">${esc(t.host)}${icon('external')}<span class="visually-hidden"> (opens in a new tab)</span></a>
      </div>
      <div class="head-actions">
        ${t.manual ? `<button class="btn btn-dark" type="button" data-action="price">${icon('tag')}Update price</button>`
          : `<button class="btn" type="button" data-action="poll">${icon('refresh')}Check now</button>`}
        <button class="btn btn-dark btn-round" type="button" data-action="edit" aria-label="Edit">${icon('pencil')}</button>
        <button class="btn btn-dark btn-round" type="button" data-action="delete" aria-label="Stop watching">${icon('trash')}</button>
      </div>
    </div>
    ${newBanner}${attention}
    <div class="detail-grid">
      <section class="chart-panel" aria-labelledby="chart-title">
        <div class="chart-tools">
          <h2 id="chart-title">Price history</h2>
          <div class="chips" role="group" aria-label="Period" data-seg="period">
            ${[7, 30, 90].map(d => `<button type="button" class="chip" data-days="${d}" aria-pressed="${d === days}">${d} days</button>`).join('')}
          </div>
          <button type="button" class="chip" data-action="table" aria-pressed="${showTable}">Table</button>
        </div>
        ${headline()}
        <div class="chart-wrap" id="chart"></div>
      </section>
      <aside class="facts" aria-label="Summary">
        <div class="hero" style="min-height:240px">${WAVE}
          <p class="kicker" style="margin:0">Price now</p>
          ${at ? '<span class="flag" style="position:static;align-self:flex-start;margin-top:12px;background:var(--hero-ink);color:var(--hero)">At your price</span>' : ''}
          <div class="figure"><span class="price" style="font-size:48px">${esc(money(t.lastPrice, t.currency))}</span></div>
          <p class="foot">${t.lastPrice === null ? 'Waiting for the first check'
            : at ? `${esc(money(Number(t.threshold) - Number(t.lastPrice), t.currency))} below your ${esc(money(t.threshold, t.currency))}`
            : `${esc(money(Number(t.lastPrice) - Number(t.threshold), t.currency))} above your ${esc(money(t.threshold, t.currency))}`}</p>
        </div>
        <div class="fact fact-dial">${dial(close, at)}
          <div><span class="label">Your price</span><span class="price">${esc(money(t.threshold, t.currency))}</span>
          <p class="sub">${t.alertState === 'FIRED'
            ? firedText()
            : at ? 'At your price. The alert goes out with the next check.'
            : 'You get one alert when the price gets there.'}</p></div>
        </div>
        <div class="fact"><span class="label">${t.manual ? `You enter this price. Reminder: ${esc(every(t.intervalSeconds).toLowerCase())}` : esc(every(t.intervalSeconds))}</span><span class="value">${checkSummary(t)}</span></div>
      </aside>
    </div>
    <div class="cols">
      <section class="panel" aria-labelledby="alerts-title">
        <div class="section-head"><h2 id="alerts-title">Alerts</h2><span class="count-pill">${alerts.length}</span></div>
        ${alerts.length ? `<ul class="rows">${alerts.map(alertRow).join('')}</ul>`
          : `<p class="sub">None yet. You'll get one when the price is ${esc(money(t.threshold, t.currency))} or less.</p>`}
      </section>
      <section class="panel" aria-labelledby="problems-title">
        <div class="section-head"><h2 id="problems-title">Recent problems</h2><span class="count-pill">${problems.length}</span></div>
        ${problems.length ? `<ul class="rows">${problems.map(problemRow).join('')}</ul>`
          : `<p class="sub">No failed checks in the last ${days} days.</p>`}
      </section>
    </div>
    ${editDialog(t)}${deleteDialog(t)}${t.manual ? priceDialog(t) : ''}`;

  segmented(document.querySelector('[data-seg="period"]'));
  const chart = document.getElementById('chart');
  if (showTable) chart.innerHTML = historyTable();
  else drawChart(chart, { polls, threshold: t.threshold, alerts, currency: t.currency, animate: drawn !== days });
  drawn = days;
}

function editDialog(t) {
  const options = t.manual ? [[86400, 'Daily'], [259200, 'Every 3 days'], [604800, 'Every 7 days']]
    : [[900, 'Every 15 minutes'], [3600, 'Hourly'], [21600, 'Every 6 hours'], [86400, 'Daily']];
  if (!options.some(([s]) => s === t.intervalSeconds)) options.push([t.intervalSeconds, every(t.intervalSeconds)]);
  return `<dialog id="edit" aria-labelledby="edit-title">
    <form id="edit-form" method="dialog" novalidate>
      <h2 id="edit-title">Edit ${esc(label(t))}</h2>
      <div id="edit-problem" role="alert"></div>
      <div class="field"><label for="e-name">Name</label>
        <input id="e-name" value="${esc(t.name || '')}" placeholder="${esc(t.host)}" maxlength="120" aria-describedby="e-name-error"><div id="e-name-error"></div></div>
      <div class="field"><label for="e-threshold">Alert me at or below (${esc(t.currency)})</label>
        <p class="hint" id="e-threshold-hint">Changing it re-arms the alert.</p>
        <input id="e-threshold" class="num" inputmode="decimal" value="${esc(Number(t.threshold).toFixed(2))}" aria-describedby="e-threshold-hint e-threshold-error"><div id="e-threshold-error"></div></div>
      <div class="field"><label for="e-interval">${t.manual ? 'Remind me to look the price up' : 'Check the price'}</label>
        <select id="e-interval">${options.map(([s, l]) => `<option value="${s}" ${s === t.intervalSeconds ? 'selected' : ''}>${esc(l)}</option>`).join('')}</select></div>
      <div class="buttons"><button class="btn" type="button" data-action="close">Cancel</button>
        <button class="btn btn-dark" type="submit" id="edit-save">Save changes</button></div>
    </form></dialog>`;
}

function priceDialog(t) {
  return `<dialog id="price-dialog" aria-labelledby="price-title">
    <form id="price-form" method="dialog" novalidate>
      <h2 id="price-title">What's the price now?</h2>
      <p class="sub">${esc(t.host)} blocks automatic checks, so
        <a href="${esc(t.url)}" target="_blank" rel="noopener noreferrer">open the page</a> and enter what it says.</p>
      <div class="field"><label for="p-price">Price (${esc(t.currency)})</label>
        <input id="p-price" autofocus class="num" inputmode="decimal" autocomplete="off" placeholder="${esc(Number(t.lastPrice).toFixed(2))}" aria-describedby="p-price-error"><div id="p-price-error" role="alert"></div></div>
      <div class="buttons"><button class="btn" type="button" data-action="close">Cancel</button>
        <button class="btn btn-dark" type="submit" id="price-save">Save price</button></div>
    </form></dialog>`;
}

function deleteDialog(t) {
  return `<dialog id="confirm-delete" aria-labelledby="del-title">
    <h2 id="del-title">Stop watching ${esc(label(t))}?</h2>
    <p>Its price history and alerts are deleted too. This can't be undone.</p>
    <div class="buttons"><button class="btn" type="button" data-action="close">Keep watching</button>
      <button class="btn btn-danger" type="button" data-action="confirm-delete">${icon('trash')}Stop watching</button></div>
  </dialog>`;
}

function fieldError(idName, message) {
  const input = document.getElementById(idName);
  input?.setAttribute('aria-invalid', message ? 'true' : 'false');
  document.getElementById(`${idName}-error`).innerHTML = message ? `<p class="error">${icon('alert')}<span>${esc(message)}</span></p>` : '';
}

async function load() {
  try {
    [target, polls, alerts] = await Promise.all([
      api(`/targets/${id}`),
      api(`/targets/${id}/history?days=${days}`),
      api(`/targets/${id}/alerts`),
    ]);
    content.removeAttribute('aria-busy');
    if (!document.querySelector('dialog[open]')) render();
    if (askPrice && target.manual) {
      askPrice = false;
      history.replaceState(null, '', location.pathname);
      document.getElementById('price-dialog').showModal();
    }
    setRate?.(!target.lastPolledAt || target.polling ? 3 : 30);
  } catch (e) {
    content.removeAttribute('aria-busy');
    content.innerHTML = e instanceof ApiError && e.status === 404
      ? `<div class="empty"><h2>Not on your watchlist</h2><p>There's no product at this address. It may have been removed.</p><a class="btn" href="/">Go to watchlist</a></div>`
      : `<div class="problem"><p><strong>Couldn't load this product.</strong> ${esc(e.message)}</p>
         <button class="btn" type="button" data-action="reload">${icon('refresh')}Try again</button></div>`;
  }
}

document.addEventListener('click', async e => {
  const chip = e.target.closest('[data-days]');
  if (chip) { days = Number(chip.dataset.days); await load(); document.querySelector(`[data-days="${days}"]`)?.focus(); return; }

  const retry = e.target.closest('[data-retry]');
  if (retry) {
    await busy(retry, async () => {
      try { await api(`/alerts/${retry.dataset.retry}/retry`, { method: 'POST' }); toast('Sending the alert again'); await load(); }
      catch (err) { toast(err.message); }
    });
    return;
  }

  const btn = e.target.closest('[data-action]');
  if (!btn) return;
  switch (btn.dataset.action) {
    case 'reload': return load();
    case 'table': showTable = !showTable; render(); document.querySelector('[data-action="table"]').focus(); return;
    case 'close': btn.closest('dialog').close(); return;
    case 'edit': document.getElementById('edit').showModal(); return;
    case 'price': document.getElementById('price-dialog').showModal(); return;
    case 'delete': document.getElementById('confirm-delete').showModal(); return;
    case 'poll':
      return busy(btn, async () => {
        try { await api(`/targets/${id}/poll`, { method: 'POST' }); toast('Checking now'); setRate(3); }
        catch (err) { toast(err.message); }
      });
    case 'confirm-delete':
      return busy(btn, async () => {
        try { await api(`/targets/${id}`, { method: 'DELETE' }); location.href = '/'; }
        catch (err) { btn.closest('dialog').close(); toast(`Couldn't remove it: ${err.message}`); }
      });
  }
});

document.addEventListener('submit', async e => {
  if (e.target.id === 'price-form') return savePrice(e);
  if (e.target.id !== 'edit-form') return;
  e.preventDefault();
  const value = typedPrice(document.getElementById('e-threshold').value);
  if (!value) { fieldError('e-threshold', 'Enter a price above zero, such as 49.99'); return; }
  const body = {
    name: document.getElementById('e-name').value.trim(),
    intervalSeconds: Number(document.getElementById('e-interval').value),
  };
  if (Number(value) !== Number(target.threshold)) body.threshold = value;
  await busy(document.getElementById('edit-save'), async () => {
    try {
      await api(`/targets/${id}`, { method: 'PATCH', body });
      document.getElementById('edit').close();
      toast('Changes saved');
      await load();
    } catch (err) {
      const f = err.errors || {};
      fieldError('e-name', f.name || '');
      fieldError('e-threshold', f.threshold || '');
      if (!f.name && !f.threshold) document.getElementById('edit-problem').innerHTML = `<div class="problem"><p>${esc(err.message)}</p></div>`;
    }
  });
});

async function savePrice(e) {
  e.preventDefault();
  const price = typedPrice(document.getElementById('p-price').value);
  if (!price) { fieldError('p-price', 'Enter the price you see, such as 49.99'); return; }
  await busy(document.getElementById('price-save'), async () => {
    try {
      await api(`/targets/${id}/price`, { method: 'POST', body: { price } });
      document.getElementById('price-dialog').close();
      toast(Number(price) <= Number(target.threshold) ? "Saved. That's at your price." : 'Price saved');
      await load();
    } catch (err) {
      fieldError('p-price', err.errors?.price || err.message);
    }
  });
}

// The watchlist's "Update price" lands here with the question already open, once.
let askPrice = new URLSearchParams(location.search).has('update');

let resizeTimer;
addEventListener('resize', () => { clearTimeout(resizeTimer); resizeTimer = setTimeout(() => target && !showTable && !document.querySelector('dialog[open]') && render(), 150); });

setRate = refreshEvery(30, load);
