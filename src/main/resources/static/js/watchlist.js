import { api, money, ago, esc, label, icon, statusBadge, toast, busy, refreshEvery, productImage, ticker, tick, sparkline, segmented, dial } from './common.js';
import './surface.js';

const content = document.getElementById('content');
const overview = document.getElementById('overview');
const sortSelect = document.getElementById('sort');
let targets = [];
let loaded = false;
let filter = new URLSearchParams(location.search).get('show') || 'all';
const pendingDeletes = new Map(); // id -> timer: gone from view, not yet deleted on the server

const reached = t => t.lastPrice !== null && Number(t.lastPrice) <= Number(t.threshold);

/** How far along the way to your price, 0–100. At or below it is 100. Unknown price is null. */
function closeness(t) {
  if (t.lastPrice === null) return null;
  return Math.min(100, (Number(t.threshold) / Number(t.lastPrice)) * 100);
}
const pct = v => (v >= 99.95 ? '100' : v.toFixed(1).replace(/\.0$/, ''));

function lastCheck(t) {
  if (t.manual) return statusBadge('quiet', `Updated ${ago(t.lastPriceAt)}`);
  if (t.polling) return statusBadge('quiet', 'Checking now');
  if (!t.lastPolledAt) return statusBadge('quiet', 'First check soon');
  if (t.lastStatus === 'OK') return statusBadge('ok', `Checked ${ago(t.lastPolledAt)}`);
  if (t.lastStatus === 'PARSE_ERROR') return statusBadge('warn', 'Price not found');
  return statusBadge('bad', "Couldn't load page");
}

// ---- overview: the dark hero and the totals ----

// A soft ridge of light with the moving dots over it.
const WAVE = `<svg class="wave" viewBox="0 0 400 220" preserveAspectRatio="none" aria-hidden="true">
  <defs><linearGradient id="wave-a" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#2a1030"/><stop offset="1" stop-color="#6b2f74"/></linearGradient></defs>
  <path d="M0 110 C 90 70, 150 180, 250 150 S 380 60, 400 50 L400 220 L0 220 Z" fill="url(#wave-a)" opacity=".75"/>
</svg><dot-wave></dot-wave>`;

function hero(list) {
  const known = list.filter(t => closeness(t) !== null);
  if (known.length === 0) {
    return `<a class="hero" href="/add">${WAVE}
      <div class="who"><span class="icon-tile">${icon('plus')}</span>Add your first product</div>
      <p class="kicker">Paste a product page and the price you'd pay.</p>
      <div class="figure"><span class="price">0</span><span class="unit">products</span></div>
      <p class="foot">Price Watch checks it for you and tells you once.</p></a>`;
  }
  // The most interesting product: at your price with the biggest saving, else the closest to it.
  const best = [...known].sort((a, b) =>
    (closeness(b) - closeness(a)) || ((Number(a.lastPrice) / Number(a.threshold)) - (Number(b.lastPrice) / Number(b.threshold))))[0];
  const at = reached(best);
  return `<a class="hero" href="/watch/${best.id}" aria-label="${esc(label(best))}: ${at ? 'at your price' : `${pct(closeness(best))}% of the way to your price`}">${WAVE}
    <div class="who"><span class="icon-tile hero-thumb">${productImage(best)}</span><span class="who-name">${esc(label(best))}</span>${dial(closeness(best), at)}</div>
    <p class="kicker">${at ? 'At your price now' : 'Closest to your price'}</p>
    <div class="figure"><span class="price">${ticker(`hero-${best.id}-price`, best.lastPrice, n => money(n, best.currency))}</span></div>
    <p class="foot">${at
      ? `${esc(money(Number(best.threshold) - Number(best.lastPrice), best.currency))} below your ${esc(money(best.threshold, best.currency))}`
      : `${esc(money(Number(best.lastPrice) - Number(best.threshold), best.currency))} above your ${esc(money(best.threshold, best.currency))}`}</p></a>`;
}

function totals(list) {
  const n = list.length || 1;
  const atPrice = list.filter(reached).length;
  const attention = list.filter(t => t.attention.length > 0).length;
  const cell = (ic, text, value, fill, kind, cap) => `<div>
      <span class="label"><span class="icon-tile round">${icon(ic)}</span>${text}</span>
      <span class="n">${ticker(`total-${ic}`, value, n => String(Math.round(n)))}</span>
      <span class="cap">${cap}</span>
      <span class="meter ${kind}" aria-hidden="true"><span class="fill" style="width:${fill}%"></span></span></div>`;
  return `<div class="side">
    <div class="panel totals" role="group" aria-label="Totals">
      ${cell('tag', 'Watching', list.length, 100, '', list.length === 1 ? 'product' : 'products')}
      ${cell('bell', 'At your price', atPrice, (atPrice / n) * 100, 'reached', `of ${list.length} ${list.length === 1 ? 'product' : 'products'}`)}
      ${cell('alert', 'Needs a look', attention, (attention / n) * 100, 'soft', attention ? 'see the notes on each' : 'all working')}
    </div>
  </div>`;
}

// ---- product cards ----

function card(t) {
  const close = closeness(t);
  const at = reached(t);
  const priceText = t.lastPrice === null ? '–' : money(t.lastPrice, t.currency);
  const gap = t.lastPrice === null ? 'No price yet'
    : at ? `${money(Number(t.threshold) - Number(t.lastPrice), t.currency)} below`
    : `${money(Number(t.lastPrice) - Number(t.threshold), t.currency)} to go`;
  const under = t.attention.length
    ? `<p class="warn-line">${icon('alert')}<span>${esc(t.attention[0])}</span></p>`
    : `<span class="host">${esc(t.host)}</span>`;
  return `<article class="card" data-id="${t.id}">
    <div class="media">
      ${productImage(t)}
      ${at ? '<span class="flag">At your price</span>' : ''}
      <details class="menu">
        <summary aria-label="More for ${esc(label(t))}">${icon('more')}</summary>
        <div class="menu-list">
          ${t.manual ? `<a href="/watch/${t.id}?update">${icon('pencil')}Update price</a>`
            : `<button type="button" data-action="poll">${icon('refresh')}Check now</button>`}
          <button type="button" data-action="delete" class="danger">${icon('trash')}Stop watching</button>
        </div>
      </details>
    </div>
    <div class="card-body">
      <a class="name" href="/watch/${t.id}">${esc(label(t))}</a>
      ${under}
      <div class="figures">
        <span class="price">${esc(priceText)}</span>
        ${close === null ? '' : `<span class="pct" aria-hidden="true">${pct(close)}<small>%</small></span>`}
      </div>
      ${sparkline(t.recentPrices, t.threshold, `card-${t.id}`, t.currency)}
      <div class="meter ${at ? 'reached' : ''}" role="meter" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${close === null ? 0 : close.toFixed(0)}"
           aria-label="${close === null ? 'No price yet' : `${pct(close)}% of the way to your price`}"><span class="fill" style="width:${close ?? 0}%"></span></div>
      <div class="meter-foot"><span>Your price <strong>${esc(money(t.threshold, t.currency))}</strong></span><span>${esc(gap)}</span></div>
    </div>
    <footer class="card-foot">${lastCheck(t)}${t.alertState === 'FIRED' ? `<span class="status quiet">${icon('bell')}Alerted</span>` : ''}</footer>
  </article>`;
}

const sorters = {
  closest: (a, b) => (closeness(b) ?? -1) - (closeness(a) ?? -1),
  attention: (a, b) => (b.attention.length - a.attention.length) || sorters.closest(a, b),
  name: (a, b) => label(a).localeCompare(label(b)),
  checked: (a, b) => (b.lastPolledAt || '').localeCompare(a.lastPolledAt || ''),
};

function render() {
  const visible = targets.filter(t => !pendingDeletes.has(t.id));
  overview.innerHTML = hero(visible) + totals(visible);
  tick(overview);
  document.documentElement.classList.toggle('has-reached', visible.some(reached)); // the light behind the page warms up
  const count = pred => { const n = visible.filter(pred).length; return n ? String(n) : ''; };
  document.querySelector('[data-count="all"]').textContent = visible.length || '';
  document.querySelector('[data-count="reached"]').textContent = count(reached);
  document.querySelector('[data-count="attention"]').textContent = count(t => t.attention.length > 0);
  document.querySelectorAll('.chip[data-filter]').forEach(c => c.setAttribute('aria-pressed', String(c.dataset.filter === filter)));
  segmented(document.querySelector('.chips[aria-label="Show"]'));

  if (visible.length === 0) {
    content.innerHTML = `<div class="empty"><h2>Nothing on your watchlist yet</h2>
      <p>Add a product page and the price you'd pay. Price Watch checks it for you and tells you once when it gets there.</p>
      <div class="inline-row"><a class="btn btn-dark" href="/add">${icon('plus')}Add a product</a><a class="btn" href="/setup">Open the setup guide</a></div></div>`;
    return;
  }
  const shown = visible
    .filter(t => filter === 'all' || (filter === 'attention' ? t.attention.length > 0 : reached(t)))
    .sort(sorters[sortSelect.value] || sorters.closest);
  content.innerHTML = shown.length
    ? `<div class="cards">${shown.map(card).join('')}</div>`
    : `<div class="empty"><h2>${filter === 'attention' ? 'Everything is working' : 'Nothing is at your price yet'}</h2>
        <p>${filter === 'attention' ? 'No product needs a look right now.' : "You'll get an alert the moment one is."}</p>
        <button class="btn btn-dark" type="button" data-filter="all">Show all ${visible.length}</button></div>`;
}

/** The first time, with nothing here yet, go straight to the guide. After that it's a card until it's done or hidden. */
function offerSetup(setup) {
  const left = [!setup.phone && 'phone alerts', !setup.browsers && 'the browser extension'].filter(Boolean);
  if (setup.finished || !left.length) return false;
  if (!targets.length && !sessionStorage.getItem('setup-offered')) {
    sessionStorage.setItem('setup-offered', '1');
    location.replace('/setup');
    return true;
  }
  const box = document.getElementById('setup-card');
  box.innerHTML = `<div class="setup-card"><p><strong>Finish setting up.</strong> Still to connect: ${left.join(' and ')}.</p>
    <div class="inline-row"><a class="btn btn-primary" href="/setup">Continue</a><button class="btn btn-quiet" type="button">Hide</button></div></div>`;
  box.querySelector('button').addEventListener('click', e => busy(e.currentTarget, async () => {
    await api('/system/setup/finish', { method: 'POST' });
    box.innerHTML = '';
    toast('Hidden. The setup guide is always on the Status page.');
  }).catch(err => toast(err.message)));
  return false;
}

async function load() {
  try {
    const [found, setup] = await Promise.all([api('/targets'), loaded ? null : api('/system/setup').catch(() => null)]);
    targets = found;
    if (setup && offerSetup(setup)) return;
    loaded = true;
    content.removeAttribute('aria-busy');
    render();
  } catch (e) {
    if (loaded) return toast(`Couldn't refresh: ${e.message}`);
    overview.innerHTML = '';
    content.innerHTML = `<div class="problem"><p><strong>Couldn't load your watchlist.</strong> ${esc(e.message)}</p>
      <button class="btn btn-dark" type="button" data-action="retry">${icon('refresh')}Try again</button></div>`;
  }
}

function setFilter(f) {
  filter = f;
  const url = new URL(location.href);
  if (f === 'all') url.searchParams.delete('show'); else url.searchParams.set('show', f);
  history.replaceState(null, '', url);
  render();
}

sortSelect.addEventListener('change', render);

// Menus: one open at a time; outside click or Escape closes them.
document.addEventListener('toggle', e => {
  if (e.target.matches?.('details.menu') && e.target.open) {
    document.querySelectorAll('details.menu[open]').forEach(d => { if (d !== e.target) d.open = false; });
  }
}, true);
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') {
    const open = document.querySelector('details.menu[open]');
    if (open) { open.open = false; open.querySelector('summary').focus(); }
  }
});

document.addEventListener('click', async e => {
  if (!e.target.closest('details.menu')) document.querySelectorAll('details.menu[open]').forEach(d => { d.open = false; });
  const chip = e.target.closest('[data-filter]');
  if (chip) return setFilter(chip.dataset.filter);

  const btn = e.target.closest('[data-action]');
  if (!btn) return;
  if (btn.dataset.action === 'retry') return load();
  btn.closest('details.menu')?.removeAttribute('open');
  const id = Number(btn.closest('[data-id]').dataset.id);
  const t = targets.find(x => x.id === id);

  if (btn.dataset.action === 'poll') {
    await busy(btn, async () => {
      try {
        await api(`/targets/${id}/poll`, { method: 'POST' });
        toast(`Checking ${label(t)} now`);
        setTimeout(load, 3000);
      } catch (err) {
        toast(err.message);
      }
    });
  }

  if (btn.dataset.action === 'delete') {
    const timer = setTimeout(() => commitDelete(id), 6000);
    pendingDeletes.set(id, timer);
    render();
    toast(`Stopped watching ${label(t)}`, {
      action: 'Undo', ms: 6000,
      onAction: () => { clearTimeout(pendingDeletes.get(id)); pendingDeletes.delete(id); render(); },
    });
  }
});

async function commitDelete(id, keepalive = false) {
  pendingDeletes.delete(id);
  try {
    await api(`/targets/${id}`, { method: 'DELETE', keepalive });
    targets = targets.filter(t => t.id !== id);
  } catch (err) {
    if (!keepalive) { toast(`Couldn't remove it: ${err.message}`); render(); }
  }
}

// Leaving the page inside the undo window still deletes.
addEventListener('pagehide', () => {
  for (const [id, timer] of pendingDeletes) { clearTimeout(timer); commitDelete(id, true); }
});

refreshEvery(30, load);
