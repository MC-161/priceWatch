// Liquid Glass, the parts CSS can't do alone.
//
// 1. The lens: real glass bends what's behind it near its edge. An SVG filter can do that to a
//    backdrop, but only Chromium applies one there, so other browsers (and the Mac app, which uses
//    Safari's engine) keep the blurred glass from app.css. Nothing depends on the lens.
// 2. Dragging the highlight of a segmented control, as if it were a drop of glass.

const SVG = 'http://www.w3.org/2000/svg';

// Safari and Firefox accept url() in backdrop-filter when parsing, then draw nothing, so asking CSS isn't enough.
const canBend = Boolean(navigator.userAgentData?.brands?.some(b => b.brand === 'Chromium'))
  && CSS.supports('backdrop-filter', 'url(#x)')
  && !matchMedia('(prefers-reduced-transparency: reduce)').matches;

// How each piece of glass bends: `rim` is how far in from the edge it curves, `bend` how far it
// shifts the picture there (both px), `blur` how frosted the flat middle is, `split` how much the
// colours separate at the rim, as they do in thick glass. The labels and buttons on every card stay
// out: over a plain photo a lens can't be seen, and a dozen of them slow scrolling down.
const LENSES = [
  ['.top-inner', { rim: 20, bend: 44, blur: 16, split: 0.12 }],
  ['.hero .dial', { rim: 22, bend: 40, blur: 0.6, split: 0.2 }],
  ['.menu-list', { rim: 18, bend: 36, blur: 14, split: 0.1 }],
  ['.toast', { rim: 18, bend: 36, blur: 12, split: 0.12 }],
  ['.tip', { rim: 12, bend: 24, blur: 5, split: 0.15 }],
  ['.seg.dragging > .seg-slider', { rim: 12, bend: 20, blur: 0, split: 0.22 }],
  ['dialog', { rim: 26, bend: 56, blur: 20, split: 0.08 }],
];
const ALL = LENSES.map(([selector]) => selector).join(',');
const MAX_FILTERS = 40;

let defs;
const filters = new Map(); // "w x h x radius x lens" -> filter id, oldest first

/**
 * The lens as a picture: red and green say which way to shift each pixel, blue how close it is to
 * the edge. The shift follows a rounded rim, so it's strongest at the very edge and gone by `rim`.
 */
function lensMap(w, h, radius, rim) {
  const canvas = document.createElement('canvas');
  canvas.width = w;
  canvas.height = h;
  const g = canvas.getContext('2d');
  const img = g.createImageData(w, h);
  const px = img.data;
  const hw = w / 2, hh = h / 2;
  const r = Math.min(radius, hw, hh);
  for (let y = 0, i = 0; y < h; y++) {
    for (let x = 0; x < w; x++, i += 4) {
      const dx = x + 0.5 - hw, dy = y + 0.5 - hh;
      const qx = Math.abs(dx) - (hw - r), qy = Math.abs(dy) - (hh - r);
      let depth, nx = 0, ny = 0;              // distance in from the edge, and the way out
      if (qx > 0 && qy > 0) {
        const len = Math.hypot(qx, qy);
        depth = r - len;
        nx = qx / len;
        ny = qy / len;
      } else if (qx > qy) { depth = r - qx; nx = 1; } else { depth = r - qy; ny = 1; }
      const t = Math.min(1, Math.max(0, 1 - depth / rim));
      const curve = 1 - Math.sqrt(1 - t * t);
      px[i] = 128 - Math.sign(dx) * nx * curve * 127;
      px[i + 1] = 128 - Math.sign(dy) * ny * curve * 127;
      px[i + 2] = 255 * t * t * (3 - 2 * t);
      px[i + 3] = 255;
    }
  }
  g.putImageData(img, 0, 0);
  return canvas.toDataURL();
}

function filterFor(w, h, radius, lens) {
  const key = [w, h, radius, lens.rim, lens.bend, lens.blur].join('x');
  let id = filters.get(key);
  if (id) {
    filters.delete(key); // back in as the newest
    filters.set(key, id);
    return id;
  }
  if (!defs) {
    const svg = document.createElementNS(SVG, 'svg');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('width', '0');
    svg.setAttribute('height', '0');
    svg.style.position = 'absolute';
    defs = document.createElementNS(SVG, 'defs');
    svg.append(defs);
    document.body.append(svg);
  }
  id = `lens-${key.replace(/\./g, '_')}`;
  const shift = (scale, out) =>
    `<feDisplacementMap in="soft" in2="map" scale="${scale.toFixed(1)}" xChannelSelector="R" yChannelSelector="G" result="${out}"/>`;
  const only = (from, row, out) =>
    `<feColorMatrix in="${from}" values="${[0, 1, 2].map(c => (c === row ? [0, 1, 2].map(k => (k === c ? 1 : 0)).join(' ') + ' 0 0' : '0 0 0 0 0')).join(' ')} 0 0 0 1 0" result="${out}"/>`;
  const filter = document.createElementNS(SVG, 'filter');
  for (const [k, v] of Object.entries({
    id, x: 0, y: 0, width: w, height: h, filterUnits: 'userSpaceOnUse', primitiveUnits: 'userSpaceOnUse', 'color-interpolation-filters': 'sRGB',
  })) filter.setAttribute(k, v);
  // The middle is frosted; the rim is clearer and bent, once per colour, then laid over the middle.
  filter.innerHTML = `
    <feImage href="${lensMap(w, h, radius, lens.rim)}" x="0" y="0" width="${w}" height="${h}" preserveAspectRatio="none" result="map"/>
    <feGaussianBlur in="SourceGraphic" stdDeviation="${Math.min(1.5, lens.blur / 4)}" result="soft"/>
    ${shift(lens.bend * (1 + lens.split), 'r0')}${only('r0', 0, 'r')}
    ${shift(lens.bend, 'g0')}${only('g0', 1, 'g')}
    ${shift(lens.bend * (1 - lens.split), 'b0')}${only('b0', 2, 'b')}
    <feBlend in="r" in2="g" mode="screen" result="rg"/><feBlend in="rg" in2="b" mode="screen" result="bent"/>
    <feColorMatrix in="map" values="0 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 1 0 0" result="edge"/>
    <feComposite in="bent" in2="edge" operator="in" result="rim"/>
    <feGaussianBlur in="SourceGraphic" stdDeviation="${lens.blur}" result="frost"/>
    <feMerge><feMergeNode in="frost"/><feMergeNode in="rim"/></feMerge>`;
  defs.append(filter);
  filters.set(key, id);
  if (filters.size > MAX_FILTERS) {
    const [oldKey, oldId] = filters.entries().next().value;
    filters.delete(oldKey);
    document.getElementById(oldId)?.remove();
  }
  return id;
}

const sized = new WeakMap(); // element -> the size its lens was cut for
const waiting = new Map();   // element -> timer: a lens is cut once the element stops changing size

function cut(el) {
  waiting.delete(el);
  if (!el.isConnected) return;
  const lens = LENSES.find(([selector]) => el.matches(selector))?.[1];
  const w = el.offsetWidth, h = el.offsetHeight;
  if (!lens || w < 8 || h < 8) return;
  const radius = Math.round(Math.min(parseFloat(getComputedStyle(el).borderTopLeftRadius) || 0, w / 2, h / 2));
  el.style.setProperty('--lens', `url(#${filterFor(w, h, radius, lens)})`);
  el.classList.add('bends');
  sized.set(el, `${w}x${h}`);
}

function plain(el) {
  el.classList.remove('bends');
  el.style.removeProperty('--lens');
}

const resizes = canBend && new ResizeObserver(entries => {
  for (const { target: el } of entries) {
    if (!el.offsetWidth || sized.get(el) === `${el.offsetWidth}x${el.offsetHeight}`) continue;
    const first = !sized.has(el);
    if (!first) plain(el); // a lens of the old size would bend in the wrong places
    clearTimeout(waiting.get(el));
    if (first) cut(el);
    else waiting.set(el, setTimeout(cut, 90, el));
  }
});

function watch(root) {
  if (root.matches?.(ALL)) resizes.observe(root);
  root.querySelectorAll?.(ALL).forEach(el => resizes.observe(el));
}

if (canBend) {
  watch(document.body);
  new MutationObserver(changes => {
    for (const c of changes) c.addedNodes.forEach(n => { if (n.nodeType === 1) watch(n); });
  }).observe(document.body, { childList: true, subtree: true });
}

// ---- the bar draws itself in once you scroll, leaving more of the page in view ----

{
  let small = false;
  const onScroll = () => {
    const now = small ? scrollY > 24 : scrollY > 96; // a gap between the two, so it can't flicker
    if (now !== small) { small = now; document.documentElement.classList.toggle('scrolled', small); }
  };
  addEventListener('scroll', onScroll, { passive: true });
  onScroll();
}

// ---- segmented controls: pick the highlight up and drag it ----

/** Lets the highlight of a segmented control be dragged; letting go picks the option under it. */
export function draggable(group) {
  let start = null;
  let dragged = false;
  const slider = () => group.querySelector(':scope > .seg-slider');
  const nearest = x => [...group.querySelectorAll('.chip')]
    .reduce((a, b) => (Math.abs(b.offsetLeft + b.offsetWidth / 2 - x) < Math.abs(a.offsetLeft + a.offsetWidth / 2 - x) ? b : a));

  group.addEventListener('pointerdown', e => {
    dragged = false;
    const on = e.target.closest('.chip[aria-pressed="true"]');
    if (on && e.button === 0) start = { x: e.clientX, left: on.offsetLeft, width: on.offsetWidth, id: e.pointerId };
  });
  group.addEventListener('pointermove', e => {
    if (!start || e.pointerId !== start.id) return;
    const by = e.clientX - start.x;
    if (!dragged && Math.abs(by) < 5) return;
    if (!dragged) {
      dragged = true;
      group.setPointerCapture(e.pointerId);
      group.classList.add('dragging');
      if (canBend) cut(slider());
    }
    start.at = Math.max(3, Math.min(group.clientWidth - start.width - 3, start.left + by));
    slider().style.transform = `translateX(${start.at}px)`;
  });
  const drop = e => {
    if (!start || e.pointerId !== start.id) return;
    const { at, width, left } = start;
    start = null;
    if (!dragged) return;
    setTimeout(() => { dragged = false; }); // after this drag's own click, so the next one counts
    plain(slider());
    group.classList.remove('dragging');
    const to = e.type === 'pointerup' ? nearest(at + width / 2) : null;
    if (to && to.getAttribute('aria-pressed') !== 'true') to.click();
    else slider().style.transform = `translateX(${left}px)`;
  };
  group.addEventListener('pointerup', drop);
  group.addEventListener('pointercancel', drop);
  // The browser's own click after a drag would pick whatever is under the pointer.
  group.addEventListener('click', e => {
    if (dragged && e.isTrusted) { e.stopPropagation(); e.preventDefault(); }
  }, true);
}
