import { api, ago, esc, icon, statusBadge, refreshEvery } from './common.js';
import { mountBrowser } from './browser.js';
import { mountPhone } from './phone.js';

mountPhone(document.getElementById('phone-state'));
mountBrowser(document.getElementById('browser-state'));

const content = document.getElementById('content');
content.addEventListener('click', e => { if (e.target.closest('[data-reload]')) location.reload(); });

function siteState(s) {
  if (s.breaker === 'OPEN') return statusBadge('bad', `Paused until ${new Date(s.openUntil).toLocaleTimeString()}`);
  if (s.breaker === 'HALF_OPEN') return statusBadge('warn', 'Testing whether it has recovered');
  if (s.nextAllowedAt) return statusBadge('warn', `Backing off, ${ago(s.nextAllowedAt)}`);
  return statusBadge('ok', 'Healthy');
}

function render(st) {
  const holders = st.claimsByInstance.length
    ? `<ul class="rows panel">${st.claimsByInstance.map(h => `<li><code>${esc(h.instance)}</code>
        <span class="num">${h.claims} ${h.claims === 1 ? 'job' : 'jobs'}</span>
        ${h.instance === st.thisInstance ? '<span class="why">This instance</span>' : ''}</li>`).join('')}</ul>`
    : `<p class="lede">No instance is checking a price at this moment.</p>`;

  content.innerHTML = `
    <section aria-labelledby="sched-title">
      <h2 id="sched-title">Checks</h2>
      <div class="counts">
        <div><span class="n">${st.jobs.total}</span><span class="what">products watched</span></div>
        <div><span class="n">${st.jobs.dueNow}</span><span class="what">due for a check</span></div>
        <div><span class="n">${st.jobs.claimed}</span><span class="what">being checked now</span></div>
      </div>
    </section>

    <section aria-labelledby="inst-title">
      <h2 id="inst-title">Who is checking</h2>
      <p class="lede">Each running copy of Price Watch claims jobs with a lease. This one is <code>${esc(st.thisInstance)}</code>.
        A copy only shows here while it holds a claim.</p>
      ${holders}
    </section>

    <section aria-labelledby="sites-title">
      <h2 id="sites-title">Sites</h2>
      <p class="lede">A site that keeps failing is left alone for a while, for every copy at once. Problems are listed first.</p>
      ${st.sites.length ? `<div class="table-panel"><table class="list"><caption class="visually-hidden">Sites</caption>
        <thead><tr><th scope="col">Site</th><th scope="col">Products</th><th scope="col">State</th><th scope="col">Failures in a row</th></tr></thead>
        <tbody>${st.sites.map(s => `<tr><td>${esc(s.host)}</td><td class="num">${s.targets}</td><td>${siteState(s)}</td>
          <td class="num">${s.consecutiveFailures}</td></tr>`).join('')}</tbody></table></div>`
        : '<p class="lede">No sites yet.</p>'}
    </section>

    <section aria-labelledby="out-title">
      <h2 id="out-title">Alerts waiting to send</h2>
      <div class="counts">
        <div><span class="n">${st.outbox.pending}</span><span class="what">sending or retrying</span></div>
        <div><span class="n">${st.outbox.failed}</span><span class="what">gave up${st.outbox.failed ? ', see the product pages' : ''}</span></div>
        <div><span class="n">${st.outbox.sentLast24h}</span><span class="what">sent in the last day</span></div>
      </div>
      ${st.outbox.failed ? `<p><a href="/?show=attention">Show products with alerts that couldn't be sent</a></p>` : ''}
    </section>`;
}

async function load() {
  try {
    const st = await api('/system');
    content.removeAttribute('aria-busy');
    render(st);
  } catch (e) {
    content.removeAttribute('aria-busy');
    content.innerHTML = `<div class="problem"><p><strong>Couldn't load the status.</strong> ${esc(e.message)}</p>
      <button class="btn" type="button" data-reload>${icon('refresh')}Try again</button></div>`;
  }
}

refreshEvery(10, load);
