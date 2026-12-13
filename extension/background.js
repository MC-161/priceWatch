/**
 * Saves the price when you open a page you're watching, on shops you've allowed. It only reads pages
 * you open: it never loads one itself. On every other shop the browser doesn't even tell it the
 * address.
 */
import { lookup, savePrice, shopPattern } from './api.js';
import { readTab } from './reader.js';

const SETTLE_MS = 1500; // many shops draw the price after the page has "loaded"

chrome.tabs.onUpdated.addListener((tabId, change, tab) => {
  if (change.status === 'complete' && /^https?:/.test(tab.url ?? '')) visit(tabId, tab.url);
});

async function visit(tabId, url) {
  try {
    if (!(await chrome.permissions.contains({ origins: [shopPattern(url)] }))) return;
    const product = await lookup(url);
    if (!product?.manual) return;
    await new Promise(done => setTimeout(done, SETTLE_MS));
    const page = await readTab(tabId);
    if (page?.url !== url) return; // moved on; that page gets its own visit
    if (!page.sure || !page.currency) return badge(tabId, '?', 'Price Watch couldn’t be sure of the price. Click to check it.');
    const { product: now } = await savePrice(url, page.price, page.currency, false);
    if (now.atYourPrice) badge(tabId, '★', 'This is at or below your price.');
    else badge(tabId, '✓', 'Price Watch has this page’s price.');
  } catch (e) {
    if (e.kind === 'refused') badge(tabId, '?', e.message);
    // Not open or not connected: stay quiet, the popup explains it when asked.
  }
}

async function badge(tabId, text, title) {
  try {
    await chrome.action.setBadgeBackgroundColor({ tabId, color: text === '?' ? '#f0b45c' : '#a768e6' });
    await chrome.action.setBadgeTextColor({ tabId, color: text === '?' ? '#151515' : '#ffffff' });
    await chrome.action.setBadgeText({ tabId, text });
    await chrome.action.setTitle({ tabId, title });
  } catch { /* the tab was closed */ }
}
