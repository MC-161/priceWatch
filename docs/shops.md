# Reading prices on real shops

Price Watch reads a page in three ways, cheapest first, and never tries to get past bot protection:

1. **The page's product data.** Shops put their price in schema.org product data (JSON-LD) so Google Shopping can read it, even when the price you see is drawn by JavaScript. Price Watch watches that data with a path such as `json-ld:[@type=Product]/offers/price`. It names a variant by its SKU rather than its position, so the path still works after a redesign or after the shop reorders variants.
2. **The page as sent**, with a CSS selector, for shops without product data.
3. **The page rendered in your own Chrome, Edge, Chromium or Brave**, headless and in the background, only when the first two find nothing. It uses a fresh, empty browser profile and the browser's own headless user agent. Set `PRICEWATCH_RENDER=false` to turn it off.

These are the results from real UK product pages, tested December 2026:

| Shop | Result |
|---|---|
| John Lewis | Works, from the product data. Each phone variant is listed with its SKU, and the one on the page comes first (£999.00). The price element's class has a build hash (`price__now__Zn8Ia`) that changes on redeploys; the data path doesn't. A scheduled check read £999.00. |
| Logitech | Works, from the product data: `[sku=910-007501]/offers/price` (£81.99), in place of a 900-character CSS path through its Svelte layout. The £89.99 strikethrough price is flagged as an old price. |
| Apple | Works, from the product data: "from £1,299" for MacBook Air, labelled as the lowest of several options. The plain page's top amount, £1,200, was a finance calculator's example, now flagged. |
| Scan | Works with a CSS selector. "Find price" picks `.product-prices .price`, scheduled checks read £199.99, and the product photo shows. |
| Amazon UK | Works on in-stock listings. It picks the price you'd pay (`#apex-pricetopay-accessibility-label`, £78.49), not the £5.39 product-care add-on, and a live check fired an alert. Amazon sometimes serves a robot check instead; Price Watch recognises it and backs off. Amazon's conditions of use don't allow automated access, so keep checks infrequent and for personal use. |
| CeX | Its page is built by JavaScript, and it shows a Cloudflare robot check to headless browsers. Price Watch recognises the check and doesn't get past it. |
| Argos, Currys, Box | Refuse automated requests with HTTP 403, and Price Watch doesn't disguise itself to get in. You open the page yourself and the [browser extension](../README.md#shops-that-block-automated-checks) saves its price, or you type it. Either way you get a reminder to look again, and the same history, chart and alerts. |

Out-of-stock and discontinued pages are recognised too: the only prices on them belong to recommended products, and the Add page says so instead of watching the wrong product.
