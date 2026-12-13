/** Just enough of the browser's extension API for api.js and background.js, and a stand-in for Price Watch. */
import { createHash, createHmac } from 'node:crypto';

const area = () => {
  let data = {};
  return {
    get: async name => (name in data ? { [name]: data[name] } : {}),
    set: async values => { data = { ...data, ...values }; },
    clear: async () => { data = {}; },
  };
};

export function fakeChrome() {
  const chrome = {
    badge: null,
    allowed: [],
    page: null,
    reads: 0,
    storage: { local: area(), session: area() },
    permissions: { contains: async ({ origins }) => origins.every(o => chrome.allowed.includes(o)) },
    tabs: { onUpdated: { addListener: fn => { chrome.visit = fn; } } },
    scripting: { executeScript: async () => { chrome.reads++; return [{ result: chrome.page }]; } },
    action: {
      setBadgeText: async ({ text }) => { chrome.badge = text; },
      setBadgeBackgroundColor: async () => {}, setBadgeTextColor: async () => {}, setTitle: async () => {},
    },
  };
  return chrome;
}

/** The proof a real app on `port` gives for a key (ExtensionLinks.proofs). */
export function proof(key, nonce, port) {
  const hash = createHash('sha256').update(key).digest('hex');
  return createHmac('sha256', hash).update(`${nonce}:${port}`).digest('hex');
}

/** Replaces fetch. `apps` maps a port to a handler of { path, body, key }; every request is kept in `sent`. */
export function fakeNetwork(apps) {
  const sent = [];
  globalThis.fetch = async (url, options) => {
    const { port, pathname, hostname } = new URL(url);
    const request = {
      host: hostname, port: Number(port), path: pathname.replace('/extension/api', ''),
      body: JSON.parse(options.body), key: options.headers['X-PriceWatch-Extension'],
    };
    sent.push(request);
    const app = apps[port];
    if (!app) throw new TypeError('connection refused');
    const { status = 200, json } = app(request);
    return new Response(JSON.stringify(json), { status });
  };
  return sent;
}

export const realApp = (key, port, answers = {}) => ({ path, body }) => {
  if (path === '/hello') return { json: { app: 'price-watch', proofs: [proof(key, body.nonce, port)] } };
  const answer = answers[path];
  return typeof answer === 'function' ? answer(body) : answer ?? { json: {} };
};
