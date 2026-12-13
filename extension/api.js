/** Talks to Price Watch on this computer, and nowhere else. */

// The desktop app uses one of the first five (USUAL_PORTS in desktop/src-tauri/src/backend.rs).
// 8080 is Price Watch run as a plain server. The first five are in order: a code's first digit picks one.
const PORTS = [47810, 47811, 47812, 47813, 47814, 8080];

export class AppError extends Error {
  /** kind: 'closed' (not running), 'unconnected', or 'refused' with the server's reason */
  constructor(kind, message, data = {}) {
    super(message);
    this.kind = kind;
    this.data = data;
  }
}

async function send(port, path, body, key) {
  return fetch(`http://127.0.0.1:${port}/extension/api${path}`, {
    method: 'POST',
    credentials: 'omit',
    headers: { 'Content-Type': 'application/json', ...(key ? { 'X-PriceWatch-Extension': key } : {}) },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(path === '/hello' ? 1500 : 10000),
  });
}

const hex = bytes => [...new Uint8Array(bytes)].map(b => b.toString(16).padStart(2, '0')).join('');
const utf8 = text => new TextEncoder().encode(text);

/** What only the app holding this key's hash can answer, on this port (ExtensionLinks.proofs). */
async function expectedProof(key, nonce, port) {
  const hash = hex(await crypto.subtle.digest('SHA-256', utf8(key)));
  const mac = await crypto.subtle.importKey('raw', utf8(hash), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  return hex(await crypto.subtle.sign('HMAC', mac, utf8(`${nonce}:${port}`)));
}

/**
 * Checked before every request. The port can change each time the app starts, and any program on this
 * computer could be waiting on one of them, so the key only goes to an app that proves it knows it.
 */
async function findPort(key) {
  const { port: last } = await chrome.storage.session.get('port');
  let forgotten = false;
  for (const port of new Set([last, ...PORTS].filter(Boolean))) {
    try {
      const nonce = hex(crypto.getRandomValues(new Uint8Array(16)));
      const res = await send(port, '/hello', { nonce });
      const answer = res.ok ? await res.json() : {};
      if (answer.app !== 'price-watch') continue;
      if (answer.proofs?.includes(await expectedProof(key, nonce, port))) {
        await chrome.storage.session.set({ port });
        return port;
      }
      forgotten = true; // it was disconnected, or it isn't really Price Watch: either way it gets no key
    } catch { /* nothing there, or something else */ }
  }
  if (forgotten) throw new AppError('unconnected', 'This browser isn’t connected any more.');
  throw new AppError('closed', 'Price Watch isn’t open on this computer.');
}

async function call(path, body) {
  const { key } = await chrome.storage.local.get('key');
  if (!key) throw new AppError('unconnected', 'Connect this browser first.');
  return request(await findPort(key), path, body, key);
}

async function request(port, path, body, key) {
  let res;
  try {
    res = await send(port, path, body, key);
  } catch {
    throw new AppError('closed', 'Price Watch stopped answering. Try again.');
  }
  const data = await res.json().catch(() => ({}));
  if (res.status === 401) throw new AppError('unconnected', 'This browser isn’t connected any more.');
  if (!res.ok) throw new AppError('refused', Object.values(data.errors ?? {})[0] ?? data.detail ?? 'Price Watch couldn’t do that.', data);
  return data;
}

/** The code's first digit says which port the app is on, so the code goes nowhere else. */
export async function connect(typed) {
  const code = typed.replace(/\s/g, '');
  const digit = /^\d{7}$/.test(code) ? Number(code[0]) : NaN;
  const port = digit <= 4 ? PORTS[digit] : digit === 8 ? 8080 : null;
  if (!port) throw new AppError('refused', 'That isn’t a Price Watch code. It has seven digits.');
  const { token } = await request(port, '/connect', { code });
  await chrome.storage.local.set({ key: token });
}

export const lookup = async url => (await call('/lookup', { url })).product;
export const addProduct = product => call('/products', product);
export const savePrice = (url, price, currency, confirmed) => call('/price', { url, price, currency, confirmed });

/** The permission that lets the extension read one shop's pages when you visit them. */
export const shopPattern = url => `${new URL(url).protocol}//${new URL(url).hostname}/*`;
