/** Connecting a phone: on the Status page, and as a step of the setup guide. */
import { api, busy, choice, copy, esc, icon, segmented, toast } from './common.js';

const APPS = {
  iphone: 'https://apps.apple.com/app/ntfy/id1625396347',
  android: 'https://play.google.com/store/apps/details?id=io.heckel.ntfy',
};

/**
 * @param box where to draw
 * @param guide always show the steps, for the setup guide
 * @param onChange called when phone alerts are turned on or off
 * @param onDone called once the person says the test arrived
 */
export function mountPhone(box, { guide = false, onChange = () => {}, onDone = () => {} } = {}) {
  let phone = /Mac/.test(navigator.platform) ? 'iphone' : 'android'; // a guess; the first question asks
  const find = id => box.querySelector(`#${id}`);
  const on = (id, work) => find(id)?.addEventListener('click', e => busy(e.currentTarget, work).catch(err => toast(err.message)));
  const changed = () => { document.dispatchEvent(new Event('alerts-changed')); onChange(); }; // the banner listens too

  function connect(p) {
    const other = p.server === 'ntfy.sh' ? '' : ` Choose “Use another server” and enter <code>${esc(p.server)}</code>.`;
    const name = `<p class="copy-row"><code id="topic">${esc(p.topic)}</code><button class="btn" type="button" id="copy">Copy</button></p>`;
    return phone === 'iphone' ? `
      <li><p><strong>Open ntfy and tap +</strong>, then enter this topic name exactly.${other}</p>${name}
        <p class="lede">If your iPhone and Mac share an Apple Account, copy it here and paste it on the phone.</p></li>` : `
      <li><p><strong>Scan this with your camera</strong> and open the link. It connects ntfy for you.</p>
        <svg class="qr" viewBox="-4 -4 ${p.androidQr.size + 8} ${p.androidQr.size + 8}" role="img" aria-label="QR code that opens the ntfy app" shape-rendering="crispEdges"><path d="${esc(p.androidQr.path)}"/></svg>
        <details class="more"><summary>No link appears?</summary><p>Tap + in ntfy and enter this topic name exactly.${other}</p>${name}</details></li>`;
  }

  function steps(p) {
    return `<div class="ask"><p>Which phone do you have?</p>${choice('Your phone', [['iphone', 'iPhone'], ['android', 'Android']], phone)}</div>
      <ol class="how">
        <li><p><strong>Install ntfy</strong>, a free app that receives the alerts. <a href="${APPS[phone]}" target="_blank" rel="noreferrer">${phone === 'iphone' ? 'Get it from the App Store' : 'Get it from Google Play'}</a>. Allow notifications when it asks.</p></li>
        ${connect(p)}
        <li><p><strong>Send a test</strong> and look at your phone.</p>
          <div id="try"><button class="btn btn-primary" type="button" id="test">Send a test alert</button></div></li>
      </ol>
      <p class="lede">Keep the topic name private: anyone who has it can read your alerts. Product names, prices and links pass through ${esc(p.server)}.</p>`;
  }

  async function test() {
    await api('/alerts/phone/test', { method: 'POST' });
    find('try').innerHTML = `<p>Sent. Did it arrive?</p><div class="inline-row"><button class="btn btn-primary" type="button" id="arrived">Yes, it arrived</button>
      <button class="btn" type="button" id="missing">No</button></div>`;
    on('arrived', async () => {
      await api('/alerts/phone/confirm', { method: 'POST' });
      find('try').innerHTML = `<p class="status ok">${icon('check')}Your phone is connected</p>`;
      onDone();
    });
    on('missing', async () => {
      find('try').innerHTML = `<p>Check these, then try again:</p><ul class="checks">
          <li>The topic name in ntfy matches this one exactly, with no space at the end.</li>
          <li>Notifications for ntfy are allowed in your phone’s settings.</li>
          <li>Do Not Disturb or a Focus mode isn’t hiding it. The message is also inside the ntfy app.</li></ul>
        <button class="btn btn-primary" type="button" id="test">Send another test</button>`;
      on('test', test);
      find('test').focus();
    });
    find('arrived').focus();
  }

  function show(p, open = guide && !p.connected) {
    if (!p.on) {
      box.innerHTML = `${guide ? '' : '<p>Phone alerts are off.</p>'}<button class="btn btn-primary" type="button" id="turn-on">Set up phone alerts</button>`;
      on('turn-on', async () => {
        show(await api('/alerts/phone', { method: 'POST' }), true);
        changed();
        box.querySelector('.ask .chip[aria-pressed="true"]').focus();
      });
      return;
    }
    const state = p.fixed ? '<p><strong>Phone alerts are on.</strong> Set by <code>NTFY_TOPIC</code>.</p>'
      : p.connected ? `<p class="status ok">${icon('check')}Your phone is connected</p>`
      : '<p><strong>Phone alerts are on, but no test has arrived yet.</strong> Connect your phone and send one to be sure.</p>';
    box.innerHTML = `${open ? '' : state}
      ${open ? steps(p) : ''}
      <div class="inline-row">${open ? '' : `<button class="btn" type="button" id="open">${p.connected ? 'Connect another phone or send a test' : 'Connect your phone'}</button>`}
        ${p.fixed || guide ? '' : '<button class="btn btn-quiet" type="button" id="turn-off">Turn off</button>'}</div>`;
    segmented(box.querySelector('.ask .chips'));
    box.querySelectorAll('[data-pick]').forEach(b => b.addEventListener('click', () => {
      phone = b.dataset.pick;
      show(p, true);
      box.querySelector(`[data-pick="${phone}"]`).focus();
    }));
    on('open', async () => { show(p, true); box.querySelector('.ask .chip[aria-pressed="true"]').focus(); });
    on('copy', () => copy(p.topic, find('topic'), 'Topic name copied.'));
    on('test', test);
    on('turn-off', async () => {
      box.innerHTML = `<p><strong>Turn off phone alerts?</strong> To use them again you’d connect your phone to a new topic name.</p>
        <div class="inline-row"><button class="btn" type="button" id="off-yes">Turn off</button>
          <button class="btn btn-quiet" type="button" id="off-no">Keep them on</button></div>`;
      on('off-yes', async () => {
        await api('/alerts/phone', { method: 'DELETE' });
        show(await api('/alerts/phone'));
        changed();
        toast('Phone alerts are off. You can delete the topic in the ntfy app.');
      });
      on('off-no', async () => show(p));
      find('off-no').focus();
    });
  }

  api('/alerts/phone').then(p => show(p))
    .catch(e => { box.innerHTML = `<p>Couldn’t check phone alerts. ${esc(e.message)}</p>`; });
}
