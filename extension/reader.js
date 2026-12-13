/**
 * Reads the product on the page it runs in. chrome.scripting copies this function into the page, so
 * it can't use anything defined outside itself.
 *
 * It trusts the shop's own product data (JSON-LD, then microdata, then price meta tags) and never
 * guesses from the text. With none of those, price is null and the person types it.
 *
 * `sure` means the price is safe to save without anyone looking: the product data gives exactly one
 * price, that price is also visible on the page, and the data is about this page. The last part
 * matters on shops that swap products without reloading, where the old product's data can linger.
 */
export function readPage() {
  const text = v => (typeof v === 'string' || typeof v === 'number' ? String(v).trim() : '');
  const list = v => (Array.isArray(v) ? v : v == null ? [] : [v]);
  const isA = (o, type) => list(o?.['@type']).some(t => text(t).replace(/^.*[/:]/, '') === type);
  const amount = v => {
    const s = text(v).replace(/[^\d.,]/g, '');
    const plain = /^\d{1,3}(,\d{3})+(\.\d+)?$/.test(s) ? s.replaceAll(',', '') : s.replace(/^(\d+),(\d{1,2})$/, '$1.$2');
    return /^\d+(\.\d{1,4})?$/.test(plain) && Number(plain) > 0 ? plain : null;
  };
  const address = v => {
    if (!text(v)) return null; // "" would resolve to this page
    try { const u = new URL(text(v), location.href); return /^https?:$/.test(u.protocol) ? u.href : null; } catch { return null; }
  };
  const meta = name => document.querySelector(`meta[property="${name}"], meta[name="${name}"]`)?.content;

  const items = [];
  for (const script of document.querySelectorAll('script[type="application/ld+json"]')) {
    try {
      for (const item of list(JSON.parse(script.textContent))) items.push(...(item?.['@graph'] ? list(item['@graph']) : [item]));
    } catch { /* shops often ship broken product data; the rest still counts */ }
  }
  const product = items.find(i => isA(i, 'Product')) ?? items.find(i => isA(i, 'ProductGroup'));

  let found = []; // { price, currency }
  let single = true;
  for (const offer of product ? [...list(product.offers), ...list(product.hasVariant).flatMap(v => list(v?.offers))] : []) {
    if (offer?.lowPrice != null && offer.price == null) {
      found.push({ price: amount(offer.lowPrice), currency: text(offer.priceCurrency) });
      if (amount(offer.lowPrice) !== amount(offer.highPrice)) single = false; // "from £50"
      continue;
    }
    const spec = list(offer?.priceSpecification).find(s => s?.price != null && !/Strikethrough|ListPrice|SRP|MSRP/i.test(text(s.priceType)));
    found.push({ price: amount(offer?.price ?? spec?.price), currency: text(offer?.priceCurrency ?? spec?.priceCurrency) });
  }
  if (!found.some(f => f.price)) {
    found = [...document.querySelectorAll('[itemprop="price"]')].map(e => {
      const c = e.closest('[itemprop="offers"], [itemscope]')?.querySelector('[itemprop="priceCurrency"]');
      return { price: amount(e.getAttribute('content') ?? e.textContent), currency: text(c?.getAttribute('content') ?? c?.textContent) };
    });
  }
  if (!found.some(f => f.price)) {
    found = [{ price: amount(meta('product:price:amount') ?? meta('og:price:amount')), currency: text(meta('product:price:currency') ?? meta('og:price:currency')) }];
  }
  found = found.filter(f => f.price);
  const best = found.toSorted((a, b) => a.price - b.price)[0] ?? null;
  if (found.some(f => Number(f.price) !== Number(best.price))) single = false;

  let shown = false;
  if (best) {
    const n = Number(best.price);
    const forms = [n.toFixed(2), n.toLocaleString('en-GB', { minimumFractionDigits: 2 }), n.toFixed(2).replace('.', ',')];
    if (Number.isInteger(n)) forms.push(String(n), n.toLocaleString('en-GB'));
    const pageText = document.body?.innerText ?? '';
    // Not part of a longer number: 9.99 isn't shown by "59.99".
    shown = forms.some(f => new RegExp(`(?<![\\d.,])${f.replace(/[.]/g, '\\.')}(?![\\d]|[.,]\\d)`).test(pageText));
  }

  const about = product?.url ? address(product.url) : null;
  const samePage = !about || new URL(about).pathname.replace(/\/+$/, '') === location.pathname.replace(/\/+$/, '');
  const image = list(product?.image)[0];
  const name = text(product?.name) || text(document.querySelector('h1')?.textContent) || document.title;
  const decoded = new DOMParser().parseFromString(name, 'text/html').documentElement.textContent; // &apos; and friends

  return {
    url: location.href,
    name: decoded.replace(/\s+/g, ' ').trim().slice(0, 120),
    image: address(image?.url ?? image?.contentUrl ?? image ?? meta('og:image')) ,
    price: best?.price ?? null,
    currency: /^[A-Z]{3}$/.test(best?.currency ?? '') ? best.currency : null,
    sure: Boolean(best && single && shown && samePage),
  };
}

/** Run readPage in a tab. Null where extensions can't read, such as the browser's own pages. */
export async function readTab(tabId) {
  try {
    const [{ result }] = await chrome.scripting.executeScript({ target: { tabId }, func: readPage });
    return result;
  } catch {
    return null;
  }
}
