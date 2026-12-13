/** Connecting the browser extension: on the Status page, and as a step of the setup guide. */
import { ago, api, busy, choice, copy, esc, icon, segmented, toast } from './common.js';

const BROWSERS = {
  chrome: { name: 'Chrome', address: 'chrome://extensions', toggle: 'at the top right' },
  edge: { name: 'Edge', address: 'edge://extensions', toggle: 'on the left' },
  brave: { name: 'Brave', address: 'brave://extensions', toggle: 'at the top right' },
};
const MAC = /Mac/.test(navigator.platform);

/** What the extension's icon says after it has read a page. */
export const LEGEND = `<dl class="legend"><div><dt>✓</dt><dd>Price Watch has this page’s price</dd></div>
  <div><dt>★</dt><dd>It’s at or below your price</dd></div><div><dt>?</dt><dd>It wasn’t sure. Click it to check the price</dd></div></dl>`;

/**
 * @param box where to draw
 * @param guide always show the steps until a browser is connected, for the setup guide
 * @param onChange called when a browser is connected or all are disconnected
 */
export function mountBrowser(box, { guide = false, onChange = () => {} } = {}) {
  let browser = /Edg\//.test(navigator.userAgent) ? 'edge' : 'chrome';
  let waiting; // checks for the new connection while a code is on screen
  const find = id => box.querySelector(`#${id}`);
  const on = (id, work) => find(id)?.addEventListener('click', e => busy(e.currentTarget, work).catch(err => toast(err.message)));

  function steps(state) {
    clearInterval(waiting);
    const b = BROWSERS[browser];
    box.innerHTML = `<div class="ask"><p>Which browser do you shop in?</p>${choice('Your browser', Object.entries(BROWSERS).map(([k, v]) => [k, v.name]), browser)}
        <p class="lede">Safari and Firefox aren’t supported.</p></div>
      <ol class="how">
        <li><p><strong>Open ${b.name}’s extensions page.</strong> Paste this into the address bar and press Enter.</p>
          <p class="copy-row"><code id="address">${b.address}</code><button class="btn" type="button" id="copy-address">Copy</button></p></li>
        <li><p><strong>Turn on Developer mode</strong>, ${b.toggle} of that page. ${b.name} needs it for extensions that aren’t from its store.</p></li>
        <li><p><strong>Drag the extension in.</strong> This button shows a folder called “Price Watch extension”. Drag it onto the extensions page.</p>
          <button class="btn" type="button" id="folder">Show the folder</button><div id="folder-path"></div></li>
        <li><p><strong>Pin it and connect.</strong> In ${b.name}’s toolbar click the puzzle piece, pin Price Watch, then click its icon and type the code.</p>
          <div id="code"><button class="btn btn-primary" type="button" id="connect">Get a code</button></div></li>
      </ol>
      ${guide ? '' : '<button class="btn btn-quiet" type="button" id="close">Close</button>'}`;
    segmented(box.querySelector('.ask .chips'));
    box.querySelectorAll('[data-pick]').forEach(c => c.addEventListener('click', () => {
      browser = c.dataset.pick;
      steps(state);
      box.querySelector(`[data-pick="${browser}"]`).focus();
    }));
    on('copy-address', () => copy(b.address, find('address'), `Copied. Paste it into ${b.name}’s address bar.`));
    on('folder', showFolder);
    on('connect', () => showCode(state.browsers));
    on('close', load);
  }

  async function showFolder() {
    const { path, shown } = await api('/extension/folder', { method: 'POST' });
    find('folder-path').innerHTML = `<details class="more" ${shown ? '' : 'open'}><summary>Can’t drag it?</summary>
      <p>Click “Load unpacked” on the extensions page${MAC ? ', press ⌘⇧G, paste this and press Enter twice' : ' and choose this folder'}.</p>
      <p class="copy-row"><code id="path">${esc(path)}</code><button class="btn" type="button" id="copy-path">Copy</button></p></details>
      <p class="lede">Leave the folder where it is. The browser keeps using it.</p>`;
    on('copy-path', () => copy(path, find('path'), 'Folder path copied.'));
  }

  async function showCode(before) {
    const { code, expiresAt } = await api('/extension/code', { method: 'POST' });
    find('code').innerHTML = `<p class="pair-code num"><span class="visually-hidden">${[...code].join(' ')}</span><span aria-hidden="true">${code.slice(0, 3)} ${code.slice(3)}</span></p>
      <p class="lede" role="status">Waiting for your browser. The code works once, for five minutes.</p>`;
    clearInterval(waiting);
    waiting = setInterval(async () => {
      if (!box.isConnected || !find('code')) return clearInterval(waiting);
      const now = await api('/extension').catch(() => null);
      if (now?.browsers > before) {
        show(now);
        onChange();
        toast('Browser connected.');
      } else if (now && Date.now() > Date.parse(expiresAt)) {
        clearInterval(waiting);
        find('code').innerHTML = '<p>That code ran out.</p><button class="btn btn-primary" type="button" id="connect">Get a new code</button>';
        on('connect', () => showCode(before));
      }
    }, 2000);
  }

  function show(state) {
    clearInterval(waiting);
    if (guide && !state.browsers) return steps(state);
    const { browsers, lastUsedAt } = state;
    box.innerHTML = `<p class="${browsers ? 'status ok' : ''}">${browsers
      ? `${icon('check')}${browsers === 1 ? 'One browser' : `${browsers} browsers`} connected${lastUsedAt ? `, last used ${esc(ago(lastUsedAt))}` : ''}`
      : 'No browser connected yet.'}</p>
      ${browsers ? `<p>Open a product page and click the Price Watch icon to start watching it. Then choose “Update when I visit” and the icon tells you what it found:</p>${LEGEND}` : ''}
      <div class="inline-row"><button class="btn ${browsers ? '' : 'btn-primary'}" type="button" id="start">${browsers ? 'Connect another' : 'Connect a browser'}</button>
        ${browsers && !guide ? '<button class="btn btn-quiet" type="button" id="disconnect">Disconnect all</button>' : ''}</div>`;
    on('start', async () => { steps(state); box.querySelector('.ask .chip[aria-pressed="true"]').focus(); });
    on('disconnect', async () => {
      await api('/extension', { method: 'DELETE' });
      toast('Disconnected. The extension can no longer save prices.');
      await load();
      onChange();
    });
  }

  const load = async () => show(await api('/extension'));
  load().catch(e => { box.innerHTML = `<p>Couldn’t check the browser extension. ${esc(e.message)}</p>`; });
  return () => clearInterval(waiting);
}
