import { money, dateTime, esc } from './common.js';

/**
 * Price over time as a hand-drawn SVG: no chart library, so nothing to download and nothing
 * between the data and what's drawn.
 *
 * A failed check breaks the line and shows a red tick under it. It's never drawn as a price of
 * zero, for the same reason the database refuses to store one.
 */
export function drawChart(host, { polls, threshold, alerts, currency, animate = false }) {
  const ok = polls.filter(p => p.status === 'OK' && p.price !== null);
  if (ok.length === 1) {
    host.innerHTML = `<div class="empty"><h2>One check so far</h2><p>It found ${esc(money(ok[0].price, currency))} ${esc(dateTime(ok[0].polledAt))}.
      The chart draws itself once there are two prices to join.</p></div>`;
    return;
  }
  if (ok.length === 0) {
    host.innerHTML = `<div class="empty"><h2>No prices yet</h2><p>${
      polls.length ? 'Every check in this period failed. See the problems below.' : 'The chart fills in after the first successful check.'}</p></div>`;
    return;
  }

  const W = Math.max(320, host.clientWidth || 800);
  const H = 280;
  const m = { l: 64, r: 16, t: 20, b: 28 };
  const times = polls.map(p => Date.parse(p.polledAt));
  const t0 = Math.min(...times);
  const t1 = Math.max(...times, t0 + 3600_000);
  const prices = ok.map(p => Number(p.price)).concat(Number(threshold));
  let lo = Math.min(...prices);
  let hi = Math.max(...prices);
  // Round the axis to steps a person would use (1, 2 or 5 × a power of ten): £90, not £90.57.
  const rough = ((hi - lo) || hi * 0.1 || 1) / 4;
  const mag = 10 ** Math.floor(Math.log10(rough));
  const step = [1, 2, 5, 10].map(k => k * mag).find(v => v >= rough);
  lo = Math.max(0, Math.floor((lo - step * 0.25) / step) * step);
  hi = Math.ceil((hi + step * 0.25) / step) * step;

  const x = t => m.l + ((t - t0) / (t1 - t0)) * (W - m.l - m.r);
  const y = v => m.t + (1 - (v - lo) / (hi - lo)) * (H - m.t - m.b);
  const baseline = H - m.b;

  // line segments, broken at every failed check
  const segments = [];
  let current = [];
  for (const p of polls) {
    if (p.status === 'OK' && p.price !== null) {
      current.push([x(Date.parse(p.polledAt)), y(Number(p.price))]);
    } else if (current.length) {
      segments.push(current);
      current = [];
    }
  }
  if (current.length) segments.push(current);
  const area = segments.filter(s => s.length > 1).map(s =>
    'M' + s.map(([a, b]) => `${a.toFixed(1)},${b.toFixed(1)}`).join('L') + `L${s[s.length - 1][0].toFixed(1)},${baseline}L${s[0][0].toFixed(1)},${baseline}Z`).join('');
  const path = segments.map(s => s.length === 1
    ? `M${s[0][0] - 2},${s[0][1]}h4`
    : 'M' + s.map(([a, b]) => `${a.toFixed(1)},${b.toFixed(1)}`).join('L')).join('');

  // A failed check is a hatched band: no data there, rather than a price of zero.
  const band = Math.max(6, ((W - m.l - m.r) / Math.max(polls.length, 1)) * 0.9);
  const fails = polls.filter(p => p.status !== 'OK')
    .map(p => `<rect x="${(x(Date.parse(p.polledAt)) - band / 2).toFixed(1)}" y="${m.t}" width="${band.toFixed(1)}" height="${baseline - m.t}" fill="url(#hatch)"/>`).join('');

  const marks = alerts.map(a => {
    const ax = x(Date.parse(a.createdAt));
    return `<g><title>Alert ${esc(a.status.toLowerCase())}, ${esc(dateTime(a.createdAt))}</title>
      <line class="cursor" x1="${ax}" x2="${ax}" y1="${m.t}" y2="${baseline}"/>
      <circle class="alert-ring" cx="${ax}" cy="${m.t}" r="7"/><circle class="alert-dot" cx="${ax}" cy="${m.t}" r="3"/></g>`;
  }).join('');

  const grid = [];
  for (let v = lo; v <= hi + step / 2; v += step) {
    grid.push(`<line x1="${m.l}" x2="${W - m.r}" y1="${y(v)}" y2="${y(v)}"/>`);
    grid.push(`<text x="${m.l - 8}" y="${y(v) + 4}" text-anchor="end">${esc(money(v, currency))}</text>`);
  }
  const days = (t1 - t0) / 86400_000;
  const fmt = new Intl.DateTimeFormat(undefined, days > 2 ? { day: 'numeric', month: 'short' } : { hour: '2-digit', minute: '2-digit' });
  for (let i = 0; i <= 4; i++) {
    const t = t0 + ((t1 - t0) * i) / 4;
    grid.push(`<text x="${x(t)}" y="${H - 8}" text-anchor="${i === 0 ? 'start' : i === 4 ? 'end' : 'middle'}">${esc(fmt.format(t))}</text>`);
  }

  const ty = y(Number(threshold));
  const first = Number(ok[0].price);
  const last = Number(ok[ok.length - 1].price);
  const summary = `Price over this period: started at ${money(first, currency)}, now ${money(last, currency)}, `
    + `lowest ${money(Math.min(...ok.map(p => Number(p.price))), currency)}. Your alert price is ${money(threshold, currency)}. `
    + `${alerts.length} alert${alerts.length === 1 ? '' : 's'}, ${polls.length - ok.length} failed check${polls.length - ok.length === 1 ? '' : 's'}. `
    + 'Use the left and right arrow keys to read each price.';

  host.innerHTML = `
    <svg class="chart" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none" tabindex="0" role="img" aria-label="${esc(summary)}">
      <defs>
        <pattern id="hatch" width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(25)">
          <line class="hatch-line" x1="0" y1="0" x2="0" y2="6"/></pattern>
        <linearGradient id="area" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0" style="stop-color:var(--grad-b);stop-opacity:.5"/>
          <stop offset=".6" style="stop-color:var(--grad-a);stop-opacity:.3"/>
          <stop offset="1" style="stop-color:var(--grad-a);stop-opacity:0"/></linearGradient>
      </defs>
      <g class="grid axis">${grid.join('')}</g>
      ${fails}
      <path class="area${animate ? ' draw' : ''}" d="${area}" fill="url(#area)"/>
      <line class="threshold" x1="${m.l}" x2="${W - m.r}" y1="${ty}" y2="${ty}"/>
      <circle class="alert-dot" cx="${W - m.r}" cy="${ty}" r="4"/>
      <text class="threshold-label" x="${W - m.r - 10}" y="${ty - 8}" text-anchor="end">Your price ${esc(money(threshold, currency))}</text>
      <path class="line${animate ? ' draw' : ''}" d="${path}" pathLength="1"/>
      ${marks}
      ${ok.length <= 40 ? ok.map(p => `<circle class="pt" r="3" cx="${x(Date.parse(p.polledAt))}" cy="${y(Number(p.price))}"/>`).join('') : ''}
      <circle class="now-halo" cx="${x(Date.parse(ok[ok.length - 1].polledAt))}" cy="${y(last)}" r="9"/><circle class="now" cx="${x(Date.parse(ok[ok.length - 1].polledAt))}" cy="${y(last)}" r="4"/>
      <g class="hover" style="display:none"><line class="cursor" y1="${m.t}" y2="${baseline}"/><circle class="dot" r="5"/></g>
    </svg>
    <div class="tip" hidden></div>
    <p class="legend">
      <span><svg viewBox="0 0 22 14" aria-hidden="true"><path d="M1 7h20" stroke="currentColor" stroke-width="2.5" stroke-linecap="round"/></svg>Price</span>
      <span><svg viewBox="0 0 22 14" aria-hidden="true"><path d="M1 7h17" stroke="currentColor" stroke-width="1.5"/><circle cx="18" cy="7" r="3" fill="currentColor"/></svg>Your alert price</span>
      <span><svg viewBox="0 0 22 14" aria-hidden="true"><rect x="5" y="0" width="12" height="14" fill="url(#hatch-legend)"/>
        <defs><pattern id="hatch-legend" width="5" height="5" patternUnits="userSpaceOnUse" patternTransform="rotate(25)"><line x1="0" y1="0" x2="0" y2="5" stroke="currentColor" stroke-width="1.2"/></pattern></defs></svg>Check failed</span>
      <span><svg viewBox="0 0 22 14" aria-hidden="true"><circle cx="11" cy="7" r="5" fill="none" stroke="currentColor" stroke-width="2"/><circle cx="11" cy="7" r="2" fill="currentColor"/></svg>Alert</span>
    </p>`;

  // hover and keyboard read-out
  const svg = host.querySelector('svg');
  const hover = svg.querySelector('.hover');
  const tip = host.querySelector('.tip');
  const pts = ok.map(p => ({ x: x(Date.parse(p.polledAt)), y: y(Number(p.price)), p }));
  let index = pts.length - 1;

  const show = i => {
    index = Math.max(0, Math.min(pts.length - 1, i));
    const pt = pts[index];
    const rect = svg.getBoundingClientRect();
    const sx = rect.width / W;
    const sy = rect.height / H;
    hover.style.display = '';
    hover.querySelector('line').setAttribute('x1', pt.x);
    hover.querySelector('line').setAttribute('x2', pt.x);
    hover.querySelector('circle').setAttribute('cx', pt.x);
    hover.querySelector('circle').setAttribute('cy', pt.y);
    tip.hidden = false;
    tip.style.left = `${pt.x * sx}px`;
    tip.style.top = `${pt.y * sy}px`;
    tip.innerHTML = `<span class="t-date">${esc(dateTime(pt.p.polledAt))}</span>${esc(money(pt.p.price, currency))}`;
  };
  const hide = () => { hover.style.display = 'none'; tip.hidden = true; };

  svg.addEventListener('pointermove', e => {
    const rect = svg.getBoundingClientRect();
    const px = ((e.clientX - rect.left) / rect.width) * W;
    let best = 0;
    for (let i = 1; i < pts.length; i++) if (Math.abs(pts[i].x - px) < Math.abs(pts[best].x - px)) best = i;
    show(best);
  });
  svg.addEventListener('pointerleave', hide);
  svg.addEventListener('blur', hide);
  svg.addEventListener('keydown', e => {
    if (e.key === 'ArrowLeft') { show(index - 1); e.preventDefault(); }
    if (e.key === 'ArrowRight') { show(index + 1); e.preventDefault(); }
    if (e.key === 'Home') { show(0); e.preventDefault(); }
    if (e.key === 'End') { show(pts.length - 1); e.preventDefault(); }
  });
}
