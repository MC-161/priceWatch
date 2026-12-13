/** The setup guide. What counts as done comes from the server, so closing it halfway loses nothing. */
import { api, busy, esc, icon, toast } from './common.js';
import { mountBrowser } from './browser.js';
import { mountPhone } from './phone.js';

const panel = document.getElementById('step');
const list = document.getElementById('steps');
const finish = document.getElementById('finish');
let state;
let shown; // the step on screen, which stays put when it's ticked
let stop = () => {}; // ends whatever the step on screen was waiting for

const STEPS = [
  { id: 'phone', title: 'Alerts on your phone', short: 'Phone alerts', done: () => state.phone,
    why: 'A notification when a price reaches your number, wherever you are. This computer does the checking, so it has to be on with Price Watch running.',
    mount: box => mountPhone(box, { guide: true, onChange: refresh, onDone: refresh }) },
  { id: 'browser', title: 'Shops that block automatic checks', short: 'Browser extension', done: () => state.browsers > 0,
    why: 'Argos, Currys and some other shops don’t let Price Watch look by itself. With the extension, the price is saved when you open the page. Skip this if you don’t use shops like those.',
    mount: box => mountBrowser(box, { guide: true, onChange: refresh }) },
  { id: 'product', title: 'Watch your first product', short: 'First product', done: () => state.products > 0,
    why: 'Pick something you’d buy if it were cheaper.', mount: mountProduct },
];
const current = () => STEPS.find(s => `#${s.id}` === location.hash) ?? STEPS.find(s => !s.done()) ?? STEPS.at(-1);

function drawList() {
  const now = shown;
  list.innerHTML = STEPS.map((s, i) => `<li><a href="#${s.id}" ${s === now ? 'aria-current="step"' : ''}>
    <span class="step-no ${s.done() ? 'is-done' : ''}" aria-hidden="true">${s.done() ? icon('tick') : i + 1}</span>
    <span>${esc(s.short)}${s.done() ? '<span class="visually-hidden">, done</span>' : ''}</span></a></li>`).join('');
  finish.textContent = STEPS.every(s => s.done()) ? 'Finish' : 'Skip setup';
  const next = document.getElementById('next');
  if (next) next.textContent = now === STEPS.at(-1) ? 'Finish' : now.done() ? 'Next' : 'Skip this step';
  if (next) next.className = `btn ${now.done() ? 'btn-primary' : 'btn-quiet'}`;
}

function draw(focus = true) {
  stop();
  const step = shown = current();
  const i = STEPS.indexOf(step);
  panel.removeAttribute('aria-busy');
  panel.innerHTML = `<h2 id="step-title" tabindex="-1">${esc(step.title)}</h2><p class="lede">${esc(step.why)}</p>
    <div id="step-body" class="guide-body"></div>
    <div class="guide-foot">${i ? '<button class="btn btn-quiet" type="button" id="back">Back</button>' : ''}<button type="button" id="next"></button></div>`;
  stop = step.mount(document.getElementById('step-body')) ?? (() => {});
  drawList();
  document.getElementById('back')?.addEventListener('click', () => { location.hash = STEPS[i - 1].id; });
  document.getElementById('next').addEventListener('click', e => {
    if (i < STEPS.length - 1) location.hash = STEPS[i + 1].id;
    else leave(e.currentTarget, '/');
  });
  if (focus) document.getElementById('step-title').focus({ preventScroll: true });
  if (focus) scrollTo({ top: 0 });
}

function mountProduct(box) {
  box.innerHTML = `<div class="ways">
    <form id="by-link" novalidate><h3>Most shops</h3><p>Paste the product page’s address. Price Watch then checks it for you.</p>
      <div class="field"><label for="link">Product page address</label><input id="link" type="url" inputmode="url" placeholder="https://shop.example.com/product" aria-describedby="link-error"><p class="error" id="link-error" role="alert"></p></div>
      <button class="btn btn-primary" type="submit">Find the price</button></form>
    <div><h3>Argos, Currys, Box and others that block checks</h3>
      ${state.browsers
        ? '<p>Open the product page in your browser, click the Price Watch icon, set your price and choose “Start watching”. This step ticks itself off when it arrives.</p>'
        : '<p>These work through the browser extension, which isn’t connected yet.</p><a class="btn" href="#browser">Connect the extension</a>'}</div></div>
    <p class="status ok" id="watching" role="status"></p>`;
  const watching = () => {
    const n = state.products;
    document.getElementById('watching').innerHTML = n ? `${icon('check')}You’re watching ${n === 1 ? 'one product' : `${n} products`}` : '';
  };
  watching();
  const form = document.getElementById('by-link');
  form.addEventListener('submit', e => {
    e.preventDefault();
    const link = form.querySelector('input');
    let url = null;
    try { url = new URL(/^https?:/i.test(link.value.trim()) ? link.value.trim() : `https://${link.value.trim()}`); } catch { /* explained below */ }
    const bad = !link.value.trim() || !url?.hostname.includes('.');
    link.setAttribute('aria-invalid', String(bad));
    document.getElementById('link-error').textContent = bad ? 'Paste the whole address, such as https://www.johnlewis.com/…' : '';
    if (bad) return link.focus();
    leave(form.querySelector('[type=submit]'), `/add?url=${encodeURIComponent(url.href)}`);
  });
  // A product added from the browser arrives without this page doing anything.
  const timer = setInterval(async () => {
    await refresh();
    if (shown.id === 'product') watching(); // only this line, so a half-typed address stays
  }, 3000);
  return () => clearInterval(timer);
}

async function refresh() {
  state = await api('/system/setup').catch(() => state);
  drawList();
}

const leave = (button, to) => busy(button, async () => {
  await api('/system/setup/finish', { method: 'POST' });
  location.href = to;
}).catch(e => toast(e.message));

finish.addEventListener('click', () => leave(finish, '/'));
addEventListener('hashchange', () => draw());

api('/system/setup').then(s => { state = s; draw(false); }).catch(e => {
  panel.removeAttribute('aria-busy');
  panel.innerHTML = `<p><strong>Couldn’t open the setup guide.</strong> ${esc(e.message)}</p>`;
});
