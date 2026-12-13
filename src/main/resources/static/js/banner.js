/** On every page: says when Price Watch isn't doing what you'd expect, because silence looks the same as "no news". */
import { api, busy, refreshEvery, toast } from './common.js';

const bar = document.createElement('div');
bar.className = 'notice-bar';
bar.setAttribute('role', 'status');
document.getElementById('main').prepend(bar);
let shown = '';

function html(st) {
  const paused = st.paused
    ? '<div class="problem warn"><p><strong>Checks are paused.</strong> No prices are being checked, so no alerts will come.</p><button class="btn" type="button" data-resume>Resume checks</button></div>' : '';
  const unsent = st.alertsGoTo === 'log'
    ? '<div class="problem warn"><p><strong>Alerts aren’t set up.</strong> Nobody is told when a price is reached: it’s only written to the log.</p><a class="btn" href="/status#phone">Set up phone alerts</a></div>' : '';
  return paused + unsent;
}

async function load() {
  const st = await api('/system').catch(() => null);
  if (!st) return; // the page itself says when Price Watch can't be reached
  const now = html(st);
  if (now === shown) return; // unchanged: leave focus and screen readers alone
  shown = now;
  bar.innerHTML = now;
}

bar.addEventListener('click', e => {
  const button = e.target.closest('[data-resume]');
  if (!button) return;
  busy(button, async () => {
    await api('/system/resume', { method: 'POST' });
    toast('Checks resumed');
    await load();
  }).catch(err => toast(err.message));
});

document.addEventListener('alerts-changed', load);
refreshEvery(15, load);
