// Shared by every page: talking to the API, formatting, icons, toasts.

import { draggable } from './glass.js';

// Inside the desktop app (it sets this flag before any page script runs). Links to shops open in
// your browser: the app's window only ever shows Price Watch itself.
export const DESKTOP = Boolean(window.__PRICEWATCH_DESKTOP__);
if (DESKTOP) {
  document.documentElement.classList.add('desktop');
  document.addEventListener('click', e => {
    const a = e.target.closest('a[href]');
    if (a && new URL(a.href, location.href).origin !== location.origin) {
      e.preventDefault();
      location.assign(a.href); // the app intercepts this and hands it to your browser
    }
  });
}

/** An API error with the server's own words: `detail`, and per-field `errors` for a 400. */
export class ApiError extends Error {
  constructor(status, detail, errors, data) {
    super(detail);
    this.data = data || {};
    this.status = status;
    this.errors = errors || {};
  }
}

/** fetch + JSON, turning problem details into ApiError so pages can show the real reason. */
export async function api(path, { method = 'GET', body, keepalive } = {}) {
  let res;
  try {
    res = await fetch(path, {
      method,
      keepalive,
      headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new ApiError(0, "Can't reach Price Watch. Is it still running?");
  }
  if (res.status === 204 || res.status === 202) return null;
  const text = await res.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    if (res.ok) throw new ApiError(res.status, 'Price Watch sent an answer this page could not read.');
    // an error page that isn't JSON: the status below still says what happened
  }
  if (!res.ok) {
    throw new ApiError(res.status, (data && (data.detail || data.title)) || `Something went wrong (HTTP ${res.status}).`, data && data.errors, data);
  }
  return data;
}

/** What someone typed as a price ("£1,299.00", "1299") as plain digits for the API, or null if it isn't one. */
export function typedPrice(text) {
  const digits = String(text).trim().replace(/[^\d.,]/g, '').replace(/,(?=\d{3}(\D|$))/g, '').replace(',', '.');
  return /^\d+(\.\d+)?$|^\.\d+$/.test(digits) && Number(digits) > 0 ? digits : null;
}

export function money(amount, currency) {
  if (amount === null || amount === undefined) return '–';
  try {
    return new Intl.NumberFormat(undefined, { style: 'currency', currency, minimumFractionDigits: 2 }).format(Number(amount));
  } catch {
    return `${Number(amount).toFixed(2)} ${currency}`;
  }
}

const rtf = new Intl.RelativeTimeFormat(undefined, { numeric: 'auto' });

/** "3 minutes ago", "in 2 hours". */
export function ago(iso) {
  if (!iso) return 'never';
  const seconds = (new Date(iso).getTime() - Date.now()) / 1000;
  const abs = Math.abs(seconds);
  const [value, unit] =
    abs < 45 ? [seconds, 'second'] :
    abs < 2700 ? [seconds / 60, 'minute'] :
    abs < 64800 ? [seconds / 3600, 'hour'] :
    [seconds / 86400, 'day'];
  if (unit === 'second') return seconds < 0 ? 'just now' : 'in a moment';
  return rtf.format(Math.round(value), unit);
}

export function dateTime(iso) {
  return iso ? new Date(iso).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' }) : '–';
}

export function every(seconds) {
  if (seconds % 86400 === 0) return seconds === 86400 ? 'Daily' : `Every ${seconds / 86400} days`;
  if (seconds % 3600 === 0) return seconds === 3600 ? 'Hourly' : `Every ${seconds / 3600} hours`;
  return `Every ${Math.round(seconds / 60)} minutes`;
}

export function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

/**
 * The product's picture, loaded straight from the shop. No referrer is sent, and if it fails to
 * load the card falls back to the product's initial (see the error listener below).
 */
export function productImage(t, extraClass = '') {
  const first = label(t).charAt(0);
  // A letter reads as a monogram; a digit (a bare IP address) doesn't, so that gets the tag mark.
  const initial = `<span class="monogram" aria-hidden="true">${/\p{L}/u.test(first) ? esc(first) : icon('tag')}</span>`;
  return t.imageUrl
    ? `<img class="${extraClass}" src="${esc(t.imageUrl)}" alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" data-initial="${esc(label(t).charAt(0))}">`
    : initial;
}

document.addEventListener('error', e => {
  const img = e.target;
  if (img instanceof HTMLImageElement && img.dataset.initial !== undefined) {
    const span = document.createElement('span');
    span.className = 'monogram';
    span.setAttribute('aria-hidden', 'true');
    span.textContent = img.dataset.initial;
    img.replaceWith(span);
  }
}, true);

/** What to call a target: its name, else its site. */
export function label(t) {
  return t.name || t.host;
}

// One icon family: 24px grid, 2px round strokes, drawn for this app.
const PATHS = {
  tag: '<path d="M3 12V4a1 1 0 0 1 1-1h8l9 9-9 9z"/><circle cx="8" cy="8" r="1.6"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  refresh: '<path d="M20 11a8 8 0 0 0-14.5-4.5L4 8"/><path d="M4 3v5h5"/><path d="M4 13a8 8 0 0 0 14.5 4.5L20 16"/><path d="M20 21v-5h-5"/>',
  trash: '<path d="M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3"/>',
  external: '<path d="M14 4h6v6M20 4l-9 9"/><path d="M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5"/>',
  check: '<circle cx="12" cy="12" r="9"/><path d="M8 12.5l2.5 2.5L16 9.5"/>',
  alert: '<path d="M12 4 2.8 19.5a1 1 0 0 0 .9 1.5h16.6a1 1 0 0 0 .9-1.5z"/><path d="M12 10v4M12 17.5v.01"/>',
  tick: '<path d="M5 12.5l4.5 4.5L19 7.5"/>',
  cross: '<circle cx="12" cy="12" r="9"/><path d="M9 9l6 6M15 9l-6 6"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
  pause: '<circle cx="12" cy="12" r="9"/><path d="M10 9v6M14 9v6"/>',
  bell: '<path d="M6 16V11a6 6 0 0 1 12 0v5l2 2H4z"/><path d="M10 21h4"/>',
  search: '<circle cx="11" cy="11" r="7"/><path d="M20 20l-4-4"/>',
  pencil: '<path d="M4 20h4L19 9l-4-4L4 16z"/><path d="M13 7l4 4"/>',
  back: '<path d="M15 6l-6 6 6 6"/>',
  sort: '<path d="M8 9l4-4 4 4M8 15l4 4 4-4"/>',
  more: '<circle cx="5" cy="12" r="1.4" fill="currentColor"/><circle cx="12" cy="12" r="1.4" fill="currentColor"/><circle cx="19" cy="12" r="1.4" fill="currentColor"/>',
};

export function icon(name, title) {
  const a11y = title ? `role="img" aria-label="${esc(title)}"` : 'aria-hidden="true"';
  return `<svg class="i" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" ${a11y}>${PATHS[name] || ''}</svg>`;
}

/** Colour, icon and word together: never colour alone. */
export function statusBadge(kind, text) {
  const ic = { ok: 'check', warn: 'alert', bad: 'cross', quiet: 'clock' }[kind];
  return `<span class="status ${kind}">${icon(ic)}${esc(text)}</span>`;
}

let toastHost;

/**
 * A short message at the bottom of the screen, announced politely to screen readers without
 * stealing focus. With `action`, a button (such as Undo) that calls `onAction`.
 */
export function toast(message, { action, onAction, ms = 5000 } = {}) {
  if (!toastHost) {
    toastHost = document.createElement('div');
    toastHost.className = 'toasts';
    toastHost.setAttribute('aria-live', 'polite');
    document.body.append(toastHost);
  }
  const el = document.createElement('div');
  el.className = 'toast';
  el.innerHTML = `<span>${esc(message)}</span>`;
  let done = false;
  const close = () => { if (!done) { done = true; el.remove(); } };
  if (action) {
    const b = document.createElement('button');
    b.className = 'btn';
    b.type = 'button';
    b.textContent = action;
    b.addEventListener('click', () => { onAction?.(); close(); });
    el.append(b);
  }
  toastHost.append(el);
  setTimeout(close, ms);
  return close;
}

/** Copies text; if the browser refuses, selects `from` so the keyboard can. */
export async function copy(text, from, said) {
  try {
    await navigator.clipboard.writeText(text);
    toast(said);
  } catch {
    getSelection().selectAllChildren(from);
    if (document.execCommand('copy')) return toast(said); // older, but works where the newer one is refused
    toast('Selected. Press ⌘C or Ctrl+C to copy it.');
  }
}

/** A row of choices where one is picked; `pick` gets its value. */
export function choice(name, options, current) {
  return `<div class="chips" role="group" aria-label="${esc(name)}">${options.map(([value, text]) =>
    `<button type="button" class="chip" data-pick="${esc(value)}" aria-pressed="${value === current}">${esc(text)}</button>`).join('')}</div>`;
}

/** Mark a button busy for the length of `work`, so it can't be pressed twice. */
export async function busy(button, work) {
  button.setAttribute('aria-busy', 'true');
  button.disabled = true;
  try {
    return await work();
  } finally {
    button.removeAttribute('aria-busy');
    button.disabled = false;
  }
}

/** Calls `fn` now and every `seconds` while the tab is visible; returns a function to change the rate. */
export function refreshEvery(seconds, fn) {
  let timer;
  let rate = seconds;
  const schedule = () => {
    clearTimeout(timer);
    if (!document.hidden) timer = setTimeout(async () => { await fn(); schedule(); }, rate * 1000);
  };
  document.addEventListener('visibilitychange', () => { if (!document.hidden) { fn(); } schedule(); });
  fn().finally(schedule);
  return newRate => { rate = newRate; schedule(); };
}

// ---- number ticker: figures count to their new value instead of jumping ----

const shownValues = new Map(); // key -> the value last on screen, so a refresh with no change stays still
const formats = new Map();    // key -> its formatter, set when the markup is made
const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)');

/**
 * Markup for a number that ticks. The final text is in the HTML from the start, so screen readers,
 * copy and paste and a failed script all get the real value; tick() only animates what's seen.
 * @param key stable name for this figure, e.g. "total-watching"
 * @param format (n) => text, the same formatter the plain text used
 */
export function ticker(key, value, format) {
  const n = Number(value);
  formats.set(key, format);
  return `<span class="tick" data-tick="${esc(key)}" data-value="${n}" data-final="${esc(format(n))}">${esc(format(n))}</span>`;
}


/** Animates every ticker under root whose value changed since it was last shown. */
export function tick(root) {
  root.querySelectorAll('[data-tick]').forEach(el => {
    const key = el.dataset.tick;
    const to = Number(el.dataset.value);
    const from = shownValues.has(key) ? shownValues.get(key) : 0;
    shownValues.set(key, to);
    if (from === to || reduceMotion.matches || !Number.isFinite(to)) return;
    const fmt = formats.get(key) || (x => String(Math.round(x)));
    const start = performance.now();
    const ms = 700;
    el.setAttribute('aria-hidden', 'true'); // the moving digits are noise to a screen reader
    const label = document.createElement('span');
    label.className = 'visually-hidden';
    label.textContent = el.dataset.final;
    el.after(label);
    const step = now => {
      const t = Math.min(1, (now - start) / ms);
      const eased = 1 - Math.pow(2, -10 * t); // fast start, gentle landing
      el.textContent = t < 1 ? fmt(from + (to - from) * eased) : el.dataset.final;
      if (t < 1) requestAnimationFrame(step);
      else { el.removeAttribute('aria-hidden'); label.remove(); }
    };
    requestAnimationFrame(step);
  });
}

// ---- sparkline: a product's recent prices at a glance ----

const drawnSparks = new Set(); // ids already drawn once, so the 30-second refresh doesn't replay the animation

/**
 * A small line of recent prices, oldest to newest, with your price as a dashed line when it falls
 * inside the range. Falling is good news here, so a fall is drawn in the accent colour.
 * @param prices numbers or numeric strings, oldest first
 * @param threshold your price, or null
 * @param key stable id, to animate only the first time
 * @returns markup, or '' with fewer than two prices
 */
export function sparkline(prices, threshold, key, currency) {
  const ys = (prices || []).map(Number).filter(Number.isFinite);
  if (ys.length < 2) return '';
  const W = 100, H = 32, pad = 3;
  const lo = Math.min(...ys), hi = Math.max(...ys);
  const span = hi - lo || 1;
  const x = i => (i / (ys.length - 1)) * W;
  const y = v => (hi === lo ? H / 2 : pad + (1 - (v - lo) / span) * (H - pad * 2));
  const pts = ys.map((v, i) => `${x(i).toFixed(2)},${y(v).toFixed(2)}`).join(' ');
  const first = ys[0], last = ys[ys.length - 1];
  const trend = last < first ? 'down' : last > first ? 'up' : 'flat';
  const t = Number(threshold);
  const line = Number.isFinite(t) && t >= lo && t <= hi
    ? `<line class="spark-threshold" x1="0" x2="${W}" y1="${y(t).toFixed(2)}" y2="${y(t).toFixed(2)}"/>` : '';
  const change = first ? ((last - first) / first) * 100 : 0;
  const said = trend === 'flat' ? `No change over the last ${ys.length} checks`
    : `${trend === 'down' ? 'Down' : 'Up'} ${Math.abs(change).toFixed(1)}% over the last ${ys.length} checks, from ${money(first, currency)}`;
  const animate = !drawnSparks.has(key) && !reduceMotion.matches;
  drawnSparks.add(key);
  return `<div class="spark ${trend}" role="img" aria-label="${esc(said)}" title="${esc(said)}">
    <svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="none" aria-hidden="true">
      ${line}
      <polygon class="spark-area" points="0,${H} ${pts} ${W},${H}"/>
      <polyline class="spark-line${animate ? ' draw' : ''}" points="${pts}" pathLength="1"/>
    </svg>
    <span class="spark-dot" style="top:${((y(last) / H) * 100).toFixed(1)}%"></span>
  </div>`;
}

// ---- segmented control: one highlight that slides to the chosen option ----

const lastSlide = new Map(); // group key -> {x, w}: where the highlight was, so a re-render slides from there
const watchedGroups = new WeakSet();

/**
 * Turns a group of chips (buttons with aria-pressed) into a segmented control whose highlight
 * slides between options. Safe to call after every render: it only moves the highlight.
 * The chips keep their own pressed styling underneath, so without this script nothing breaks.
 */
export function segmented(group) {
  if (!group) return;
  const key = group.dataset.seg || group.getAttribute('aria-label') || '';
  group.classList.add('seg');
  let slider = group.querySelector(':scope > .seg-slider');
  if (!slider) {
    slider = document.createElement('span');
    slider.className = 'seg-slider';
    slider.setAttribute('aria-hidden', 'true');
    group.prepend(slider);
  }
  const active = group.querySelector('[aria-pressed="true"]');
  if (!active) { slider.style.opacity = '0'; return; }
  const to = { x: active.offsetLeft, w: active.offsetWidth };
  const from = lastSlide.get(key);
  const place = p => { slider.style.transform = `translateX(${p.x}px)`; slider.style.width = `${p.w}px`; };
  // With nowhere to slide from, it starts in place instead of sweeping in from the left.
  if (!from || (!reduceMotion.matches && (from.x !== to.x || from.w !== to.w))) {
    slider.style.transition = 'none';
    place(from || to);
    slider.getBoundingClientRect(); // commit the start position before animating
    slider.style.transition = '';
  }
  slider.style.opacity = '1';
  // It stretches as it goes and settles round again, like a drop being pulled along.
  if (from && from.x !== to.x && !reduceMotion.matches) {
    slider.animate([{ scale: '1 1' }, { scale: '1.08 0.86', offset: 0.3 }, { scale: '0.98 1.04', offset: 0.7 }, { scale: '1 1' }],
      { duration: 460, easing: 'ease-out' });
  }
  place(to);
  lastSlide.set(key, to);
  if (!watchedGroups.has(group)) {
    watchedGroups.add(group);
    draggable(group);
    new ResizeObserver(() => segmented(group)).observe(group);
  }
}

// ---- dial: how close a price is to yours, as a ring of ticks ----

/**
 * @param percent 0–100, or null before the first price
 * @param reached at or below your price: the lit ticks take the gradient
 */
export function dial(percent, reached) {
  const TICKS = 60;
  const lit = percent === null ? 0 : reached ? TICKS : Math.min(TICKS - 1, Math.round((percent / 100) * TICKS));
  const ticks = Array.from({ length: TICKS }, (_, i) => {
    const a = (i / TICKS) * Math.PI * 2 - Math.PI / 2;
    const [c, s] = [Math.cos(a), Math.sin(a)];
    const on = i < lit;
    const tint = reached ? ` style="stroke:color-mix(in srgb, var(--grad-a) ${Math.round((i / TICKS) * 100)}%, var(--grad-b))"` : '';
    return `<line class="${on ? 'on' : ''}"${on ? tint : ''} x1="${(50 + c * 39).toFixed(2)}" y1="${(50 + s * 39).toFixed(2)}" x2="${(50 + c * 47).toFixed(2)}" y2="${(50 + s * 47).toFixed(2)}"/>`;
  }).join('');
  const text = percent === null ? '–' : percent >= 99.95 ? '100' : String(Math.floor(percent));
  return `<div class="dial" role="img" aria-label="${percent === null ? 'No price yet' : `${text}% of the way to your price`}">
    <svg viewBox="0 0 100 100" aria-hidden="true">${ticks}</svg><span aria-hidden="true">${text}${percent === null ? '' : '<small>%</small>'}</span></div>`;
}

const EDGE_LIT = '.card, .panel, .chart-panel, .fact, .step, .counts > div, .table-panel, .setup-card, .candidate label, '
  + '.top-inner, .btn, .chips.seg, .menu summary, .menu-list, .flag, .toast, .hero .dial, dialog[open]';

// ---- panels and glass light up along the edge nearest the pointer ----

if (matchMedia('(hover: hover)').matches) {
  let frame = 0;
  document.addEventListener('pointermove', e => {
    if (frame) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      // Every panel near the pointer, not only the one under it, so the light crosses the gaps.
      document.querySelectorAll(EDGE_LIT).forEach(el => {
        const r = el.getBoundingClientRect();
        if (e.clientX < r.left - 160 || e.clientX > r.right + 160 || e.clientY < r.top - 160 || e.clientY > r.bottom + 160) {
          if (el.dataset.lit) { delete el.dataset.lit; }
          return;
        }
        el.dataset.lit = '1';
        el.style.setProperty('--mx', `${e.clientX - r.left}px`);
        el.style.setProperty('--my', `${e.clientY - r.top}px`);
      });
    });
  }, { passive: true });
  document.documentElement.addEventListener('pointerleave', () => {
    document.querySelectorAll('[data-lit]').forEach(el => { delete el.dataset.lit; });
  });
}
