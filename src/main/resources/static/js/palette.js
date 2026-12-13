// Command palette: ⌘K (Ctrl+K elsewhere) or "/" to jump to a product, a page, or add a new one.
// A native <dialog>, so focus is trapped and Escape closes it for free; the list is an ARIA
// combobox, so arrow keys and screen readers work the way they do in any search box.

import { api, money, esc, label, icon } from './common.js';

const isMac = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent);
const shortcut = isMac ? '⌘K' : 'Ctrl K';

let dialog, input, list;
let targets = null;  // loaded when first opened
let items = [];      // what's listed now
let active = 0;

const PAGES = [
  { kind: 'page', text: 'Watchlist', hint: 'All your products', href: '/', ic: 'tag' },
  { kind: 'page', text: 'Add a product', hint: 'Paste a product page', href: '/add', ic: 'plus' },
  { kind: 'page', text: 'Setup guide', hint: 'Phone alerts and browser extension', href: '/setup', ic: 'check' },
  { kind: 'page', text: 'Status', hint: 'Checks, alerts and sites', href: '/status', ic: 'clock' },
];

function build() {
  dialog = document.createElement('dialog');
  dialog.className = 'palette';
  dialog.setAttribute('aria-label', 'Search Price Watch');
  dialog.innerHTML = `
    <div class="palette-search">
      ${icon('search')}
      <input id="palette-input" type="text" role="combobox" aria-expanded="true" aria-controls="palette-list"
             aria-autocomplete="list" autocomplete="off" spellcheck="false"
             placeholder="Search products, pages, or paste a product address">
      <kbd>esc</kbd>
    </div>
    <ul id="palette-list" role="listbox" aria-label="Results"></ul>
    <div class="palette-foot" aria-hidden="true"><span><kbd>↑</kbd><kbd>↓</kbd> move</span><span><kbd>↵</kbd> open</span></div>`;
  document.body.append(dialog);
  input = dialog.querySelector('input');
  list = dialog.querySelector('ul');

  input.addEventListener('input', () => { active = 0; draw(); });
  input.addEventListener('keydown', e => {
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      if (!items.length) return;
      active = (active + (e.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length;
      mark();
    } else if (e.key === 'Enter') {
      e.preventDefault();
      if (items[active]) go(items[active]);
    }
  });
  list.addEventListener('mousemove', e => {
    const li = e.target.closest('[role=option]');
    if (li && Number(li.dataset.i) !== active) { active = Number(li.dataset.i); mark(); }
  });
  list.addEventListener('click', e => {
    const li = e.target.closest('[role=option]');
    if (li) go(items[Number(li.dataset.i)]);
  });
  // A click on the backdrop (outside the panel) closes it.
  dialog.addEventListener('click', e => { if (e.target === dialog) dialog.close(); });
}

function looksLikeAddress(q) {
  return /^https?:\/\/\S+\.\S+/i.test(q);
}

function matches() {
  const q = input.value.trim();
  const ql = q.toLowerCase();
  const out = [];
  if (looksLikeAddress(q)) {
    out.push({ kind: 'action', text: 'Add this product', hint: q, href: `/add?url=${encodeURIComponent(q)}`, ic: 'plus' });
  }
  for (const t of targets || []) {
    if (!ql || label(t).toLowerCase().includes(ql) || t.host.toLowerCase().includes(ql)) {
      out.push({ kind: 'product', text: label(t), hint: t.host, href: `/watch/${t.id}`,
        right: t.lastPrice === null ? '' : money(t.lastPrice, t.currency), t });
    }
  }
  for (const p of PAGES) {
    if (!ql || p.text.toLowerCase().includes(ql) || p.hint.toLowerCase().includes(ql)) out.push(p);
  }
  return out;
}

function draw() {
  items = matches();
  if (!items.length) {
    list.innerHTML = `<li class="palette-empty">Nothing matches “${esc(input.value.trim())}”. Paste a product address to add it.</li>`;
    input.removeAttribute('aria-activedescendant');
    return;
  }
  let group = '';
  list.innerHTML = items.map((it, i) => {
    const heading = { action: 'Add', product: 'Products', page: 'Go to' }[it.kind];
    const head = heading !== group ? `<li class="palette-group" role="presentation">${heading}</li>` : '';
    group = heading;
    const lead = it.kind === 'product'
      ? `<span class="palette-icon">${esc(it.text.charAt(0).toUpperCase())}</span>`
      : `<span class="palette-icon">${icon(it.ic)}</span>`;
    return `${head}<li role="option" id="palette-opt-${i}" data-i="${i}" aria-selected="false">
      ${lead}<span class="palette-text"><span>${esc(it.text)}</span><span class="palette-hint">${esc(it.hint)}</span></span>
      ${it.right ? `<span class="palette-right">${esc(it.right)}</span>` : ''}</li>`;
  }).join('');
  mark();
}

function mark() {
  list.querySelectorAll('[role=option]').forEach(li => {
    const on = Number(li.dataset.i) === active;
    li.setAttribute('aria-selected', String(on));
    if (on) { input.setAttribute('aria-activedescendant', li.id); li.scrollIntoView({ block: 'nearest' }); }
  });
}

function go(it) {
  dialog.close();
  location.href = it.href;
}

async function open() {
  if (!dialog) build();
  if (dialog.open) return;
  input.value = '';
  active = 0;
  draw();
  dialog.showModal();
  input.focus();
  try {
    targets = await api('/targets');
    if (dialog.open) {
      const picked = items[active]?.href; // keep the highlight on what was picked, wherever it moves to
      items = matches();
      active = input.value || active ? Math.max(0, items.findIndex(it => it.href === picked)) : 0;
      draw();
    }
  } catch {
    // pages still work without the product list
  }
}

function typingInAField(el) {
  return el && (el.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName));
}

document.addEventListener('keydown', e => {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault();
    if (dialog?.open) dialog.close(); else open();
  } else if (e.key === '/' && !typingInAField(document.activeElement) && !document.querySelector('dialog[open]')) {
    e.preventDefault();
    open();
  }
});

// A visible way in, beside the main navigation, so it isn't a hidden shortcut.
const nav = document.querySelector('.top .nav');
if (nav) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'palette-trigger';
  btn.setAttribute('aria-label', `Search (${shortcut})`);
  btn.innerHTML = `${icon('search')}<span class="palette-trigger-text">Search</span><kbd>${shortcut}</kbd>`;
  btn.addEventListener('click', open);
  nav.before(btn);
}
