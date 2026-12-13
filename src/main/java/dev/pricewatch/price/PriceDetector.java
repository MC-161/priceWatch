package dev.pricewatch.price;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Finds the prices on a page, so a person can pick one instead of writing a CSS selector.
 *
 * <p>It suggests; it never decides. A guessed price is exactly the false-alarm risk the rest of
 * the system exists to prevent ("£5 off" read as the price), so every candidate is shown with the
 * text around it and the person confirms one. Each candidate's selector is checked with the same
 * {@link PriceParser} the poller uses, so what's shown is what will be polled.
 *
 * <p>Where it looks, most trusted first: price meta tags ({@code itemprop=price},
 * {@code product:price:amount}), elements marked as a price, then any short text that looks like
 * a currency amount. Prices in the page's product data (JSON-LD) are candidates too, with a
 * {@code json-ld:} selector (see {@link StructuredData}), and visible prices that agree with that
 * data are marked, which is the strongest hint of the real price.
 */
@Component
public class PriceDetector {

    /**
     * @param origin where it came from: "data" (the page's JSON-LD product data), "meta", "itemprop",
     *     "price-class" or "text"
     * @param matchesStructuredData the page's JSON-LD gives the same price. For a candidate from the
     *     product data itself (origin "data"), the visible page shows the same price.
     * @param looksLikeOldPrice crossed out, or near words like "was", "RRP" or "save"
     * @param looksLikeOtherAmount near words like "basket", "delivery" or "total": money, but not this product's price
     */
    public record Candidate(String selector, BigDecimal price, String text, String context, String origin,
                            boolean matchesStructuredData, boolean looksLikeOldPrice, boolean looksLikeOtherAmount) {
    }

    /**
     * @param currency ISO code if the page says or shows one, else null
     * @param imageUrl the product picture the page offers to link previews, absolute, else null
     * @param unavailable the page says the product is out of stock or discontinued, so prices on it
     *                    are likely other products'
     */
    public record Detection(String title, String currency, BigDecimal structuredPrice, List<Candidate> candidates,
                            String imageUrl, boolean unavailable) {
    }

    private static final Pattern UNAVAILABLE = Pattern.compile(
            "(currently unavailable|out of stock|no longer available|discontinued|sold out|end of life)", Pattern.CASE_INSENSITIVE);

    private static final int MAX_CANDIDATES = 8;
    private static final Pattern SIMPLE_CLASS = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");
    private static final Pattern MONEY_TEXT = Pattern.compile(".{0,3}[£$€¥]\\s?\\d[\\d.,]*.{0,12}|.{0,3}\\d[\\d.,]*\\s?(GBP|USD|EUR)\\b.{0,3}");
    private static final Pattern OLD_PRICE = Pattern.compile(
            "\\b(was|rrp|save|saving|off|before|list price|old|original|previously)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern OLD_PRICE_CLASS = Pattern.compile("(old|was|strike|line-through|original|before|rrp|compare)", Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_AMOUNT = Pattern.compile(
            "(basket|cart|bag|total|subtotal|delivery|shipping|postage|voucher|gift card|per month|/mo|warranty|product care"
                    + "|protection|insurance|cover\\b|subscription|financ|deposit|trade-in|monthly payment|purchase amount|cost of interest)", Pattern.CASE_INSENSITIVE);
    /** Ancestors whose class or id says the price belongs to a different product: recommendations, bundles. */
    private static final Pattern OTHER_PRODUCT = Pattern.compile(
            "(suggest|related|recommend|similar|replacement|carousel|also-?bought|also-?viewed|upsell|cross-?sell"
                    + "|sponsor|accessor|bundle|frequently|sims-|p13n|shoveler)", Pattern.CASE_INSENSITIVE);
    /** Class or id words shops use for the price you'd actually pay. */
    private static final Pattern MAIN_PRICE = Pattern.compile(
            "(pricetopay|price-to-pay|price_to_pay|current-?price|price-?now|now-?price|sale-?price|our-?price"
                    + "|product-?price|final-?price|buy-?box|main-?price)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HAS_CURRENCY = Pattern.compile("[£$€¥]|\\b(GBP|USD|EUR)\\b");
    private static final Map<String, String> SYMBOLS = Map.of("£", "GBP", "€", "EUR", "$", "USD", "¥", "JPY");

    private final PriceParser parser;
    private final ObjectMapper json;

    public PriceDetector(PriceParser parser, ObjectMapper json) {
        this.parser = parser;
        this.json = json;
    }

    public Detection detect(String html) {
        return detect(html, null);
    }

    /** @param pageUrl where the page came from, to turn relative image addresses into absolute ones */
    public Detection detect(String html, String pageUrl) {
        Document doc = pageUrl == null ? Jsoup.parse(html) : Jsoup.parse(html, pageUrl);
        List<StructuredData.Offer> offers = StructuredData.offers(doc);
        StructuredPrice structured = offers.stream()
                .filter(o -> !o.otherProduct() && !o.oldPrice())
                .findFirst()
                .map(o -> new StructuredPrice(o.price(), isCurrency(String.valueOf(o.currency())) ? o.currency() : null))
                .orElse(new StructuredPrice(null, null));
        String currency = Optional.ofNullable(structured.currency())
                .or(() -> metaCurrency(doc))
                .orElse(null);

        Map<Element, String> origins = new LinkedHashMap<>();
        doc.select("meta[itemprop=price], meta[property=product:price:amount], meta[property=og:price:amount]")
                .forEach(e -> origins.putIfAbsent(e, "meta"));
        doc.select("[itemprop=price]").forEach(e -> origins.putIfAbsent(e, "itemprop"));
        doc.select("[class*=price], [class*=Price], [id*=price], [id*=Price], [data-price]").stream()
                .filter(e -> e.text().length() <= 40 && e.text().matches(".*\\d.*"))
                .forEach(e -> origins.putIfAbsent(e, "price-class"));
        doc.body().getAllElements().stream()
                .filter(e -> !e.ownText().isBlank() && e.ownText().length() <= 40 && MONEY_TEXT.matcher(e.ownText()).matches())
                .limit(200)
                .forEach(e -> origins.putIfAbsent(e, "text"));

        if (currency == null) {
            currency = symbolCurrency(origins.keySet()).orElse(null);
        }
        Currency parseAs = Currency.getInstance(currency == null ? "GBP" : currency);

        Map<Element, Integer> position = new java.util.IdentityHashMap<>();
        List<Element> all = doc.getAllElements();
        for (int i = 0; i < all.size(); i++) {
            position.put(all.get(i), i);
        }
        Element title = Optional.ofNullable(doc.selectFirst("#productTitle"))
                .or(() -> Optional.ofNullable(doc.selectFirst("h1")))
                .or(() -> Optional.ofNullable(doc.selectFirst("[itemprop=name]")))
                .orElse(null);

        List<Candidate> candidates = new ArrayList<>();
        Map<Candidate, Element> elementOf = new java.util.IdentityHashMap<>();
        for (var entry : origins.entrySet()) {
            if (hasQualifyingChild(entry.getKey(), origins)) {
                continue; // the child is the more precise selector for the same number
            }
            Element e = wholePrice(entry.getKey());
            String selector = selectorFor(doc, e);
            if (selector == null) {
                continue;
            }
            Optional<Money> price = parser.parse(html, selector, parseAs); // exactly what the poller will do
            if (price.isEmpty()) {
                continue;
            }
            BigDecimal amount = price.get().amount();
            if (candidates.stream().anyMatch(c -> c.selector().equals(selector))) {
                continue;
            }
            String text = e.hasAttr("content") ? e.attr("content") : e.text();
            if (!e.hasAttr("content") && !HAS_CURRENCY.matcher(text).find()) {
                continue; // "Only 13 left in stock" in a price-styled element is not £13
            }
            String context = context(e);
            boolean other = OTHER_AMOUNT.matcher(context).find() || OTHER_AMOUNT.matcher(e.id() + " " + e.className()).find()
                    || insideOtherProduct(e);
            Candidate c = new Candidate(selector, amount, text, context.equals(text.strip()) ? null : context, entry.getValue(),
                    structured.price() != null && structured.price().compareTo(amount) == 0,
                    looksOld(e, context), other);
            candidates.add(c);
            elementOf.put(c, e);
        }

        // How many times each amount appears: the price you'd pay is usually shown more than once.
        Map<BigDecimal, Integer> repeats = new java.util.HashMap<>();
        candidates.forEach(c -> repeats.merge(c.price().stripTrailingZeros(), 1, Integer::sum));

        // The page's product data: it follows the shop's data rather than its layout, and it's there
        // even when the visible price is drawn by JavaScript.
        for (StructuredData.Offer o : offers) {
            if (candidates.stream().anyMatch(c -> c.selector().equals(o.selector()))) {
                continue;
            }
            Optional<Money> price = parser.parse(html, o.selector(), parseAs);
            if (price.isEmpty()) {
                continue;
            }
            BigDecimal amount = price.get().amount();
            // Any visible match counts, flagged or not: the flags are guesses from nearby words, and
            // the data's own price is what's being confirmed.
            boolean shownOnPage = candidates.stream().anyMatch(c -> !"data".equals(c.origin()) && c.price().compareTo(amount) == 0);
            String what = o.lowestOfRange() ? "Lowest of several options" : "Product data";
            candidates.add(new Candidate(o.selector(), amount, display(amount, parseAs),
                    o.label() == null ? what : what + ": " + o.label(), "data", shownOnPage, o.oldPrice(), o.otherProduct()));
        }
        Map<Candidate, Integer> score = new java.util.IdentityHashMap<>();
        for (Candidate c : candidates) {
            score.put(c, score(c, elementOf.get(c), title, position, repeats));
        }
        candidates.sort(Comparator.comparing((Candidate c) -> -score.get(c)));
        List<Candidate> top = dedupeSamePrice(candidates).stream().limit(MAX_CANDIDATES).toList();
        return new Detection(title(doc), currency, structured.price(), top, imageOf(doc), unavailable(doc, title));
    }

    /** The product picture, for a page fetched by a poll. Null if the page doesn't offer one. */
    public String imageOf(String html, String pageUrl) {
        return imageOf(Jsoup.parse(html, pageUrl));
    }

    /**
     * The picture a shop gives link previews (Open Graph, Twitter cards) or its product data.
     * Only absolute http(s) addresses, so a relative one needs the page's own address as base.
     */
    private String imageOf(Document doc) {
        for (String sel : List.of("meta[property=og:image:secure_url]", "meta[property=og:image]",
                "meta[name=twitter:image]", "meta[itemprop=image]", "link[rel=image_src]")) {
            Element e = doc.selectFirst(sel);
            if (e != null) {
                String url = e.hasAttr("content") ? e.absUrl("content") : e.absUrl("href");
                if (isWebUrl(url)) {
                    return url;
                }
            }
        }
        for (Element script : doc.select("script[type=application/ld+json]")) {
            try {
                String found = findImage(json.readTree(script.data()), 0);
                if (found != null) {
                    String url = doc.location().isEmpty() ? found : java.net.URI.create(doc.location()).resolve(found).toString();
                    if (isWebUrl(url)) {
                        return url;
                    }
                }
            } catch (Exception malformed) {
                // ignore broken JSON-LD
            }
        }
        return null;
    }

    private static boolean isWebUrl(String url) {
        return url != null && url.length() <= 2048 && (url.startsWith("https://") || url.startsWith("http://"));
    }

    private static String findImage(JsonNode node, int depth) {
        if (node == null || depth > 6) {
            return null;
        }
        if (node.isArray()) {
            for (JsonNode n : node) {
                String s = findImage(n, depth + 1);
                if (s != null) {
                    return s;
                }
            }
            return null;
        }
        if (!node.isObject()) {
            return null;
        }
        JsonNode image = node.get("image");
        if (image != null) {
            if (image.isString()) {
                return image.asString();
            }
            if (image.isArray() && !image.isEmpty()) {
                JsonNode first = image.get(0);
                return first.isString() ? first.asString() : first.path("url").asString(null);
            }
            if (image.isObject()) {
                return image.path("url").asString(null);
            }
        }
        for (String key : List.of("@graph", "mainEntity", "itemListElement")) {
            String s = findImage(node.get(key), depth + 1);
            if (s != null) {
                return s;
            }
        }
        return null;
    }

    /** Several selectors often point at the same number. Keep the best one per price, but keep both an old and a current price. */
    private static List<Candidate> dedupeSamePrice(List<Candidate> sorted) {
        Map<String, Candidate> best = new LinkedHashMap<>();
        for (Candidate c : sorted) {
            best.putIfAbsent(c.price().stripTrailingZeros().toPlainString() + "|" + c.looksLikeOldPrice(), c);
        }
        return new ArrayList<>(best.values());
    }

    /**
     * Higher is likelier to be the price you'd pay. Generic signals only, no per-shop rules: tested on
     * real pages from Amazon and Scan, where the plain "first price on the page" picked a £5.39
     * warranty, half of a split price, or a recommended product's price.
     */
    private static int score(Candidate c, Element e, Element title, Map<Element, Integer> position,
            Map<BigDecimal, Integer> repeats) {
        int s = 0;
        if (c.matchesStructuredData()) {
            s += 100;
        }
        if (c.looksLikeOldPrice() || c.looksLikeOtherAmount()) {
            s -= 100;
        }
        s += switch (c.origin()) {
            // Above every CSS origin: it survives redesigns. Unconfirmed by the visible page it
            // still loses to a visible price that matches it (+100), which is the safer pick then.
            case "data" -> 50;
            case "meta" -> 40;
            case "itemprop" -> 35;
            case "price-class" -> 10;
            default -> 0;
        };
        if (e == null) {
            if (c.matchesStructuredData()) {
                s += 100; // the data and the visible page agree: the surest pick, and the sturdiest selector
            }
            if (c.selector().endsWith("/lowPrice") || c.context() != null && c.context().startsWith("Lowest of")) {
                s -= 20; // "from £1,299" changes when the cheapest option does, not this one
            }
            return s + 8 * Math.min(3, repeats.getOrDefault(c.price().stripTrailingZeros(), 0));
        }
        if (mainPriceHint(e)) {
            s += 30;
        }
        if (c.selector().split(" > ", -1).length > 3 || c.selector().contains("nth-")) {
            s -= 30; // a long path: fragile, and usually a list of other products
        }
        if (title != null && position.containsKey(e) && position.containsKey(title)) {
            int distance = Math.abs(position.get(e) - position.get(title));
            s += 30 - Math.min(30, distance / 20); // the real price sits near the product's name
        }
        s += 8 * Math.min(3, repeats.getOrDefault(c.price().stripTrailingZeros(), 1) - 1);
        return s;
    }

    /**
     * Looks only at availability markup and the text right after the product's name, not the whole
     * page: "out of stock" appears in every shop's filters and footers.
     */
    private static boolean unavailable(Document doc, Element title) {
        for (Element e : doc.select("[itemprop=availability], #availability, [class*=availability], [class*=stock], [id*=stock]")) {
            String said = e.hasAttr("content") ? e.attr("content") + " " + e.attr("href") : e.text();
            if (said.length() <= 300 && (UNAVAILABLE.matcher(said).find() || said.matches("(?i).*schema.org/(OutOfStock|Discontinued|SoldOut).*"))) {
                return true;
            }
        }
        if (title != null && title.parent() != null) {
            String around = title.parent().text();
            int at = around.indexOf(title.text());
            String after = at < 0 ? "" : around.substring(at, Math.min(around.length(), at + title.text().length() + 300));
            return UNAVAILABLE.matcher(after).find();
        }
        return false;
    }

    private static boolean mainPriceHint(Element e) {
        Element el = e;
        for (int i = 0; i < 4 && el != null; i++, el = el.parent()) {
            if (MAIN_PRICE.matcher(el.id() + " " + el.className()).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean insideOtherProduct(Element e) {
        // All the way up: recommendation carousels nest prices 20+ levels deep (seen on Amazon).
        Element el = e.parent();
        for (; el != null && !el.tagName().equals("body"); el = el.parent()) {
            if (OTHER_PRODUCT.matcher(el.id() + " " + el.className()).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Shops often split a price into pieces for styling: "78." and "49" in separate elements, with
     * "£78.49" only in their container. A piece without a currency sign is promoted to the nearest
     * small container that has one, so the whole price is what gets watched.
     */
    private static Element wholePrice(Element e) {
        if (e.hasAttr("content") || e.text().isBlank() || HAS_CURRENCY.matcher(e.text()).find()) {
            return e; // a meta tag's value, or already a whole price
        }
        Element el = e.parent();
        for (int i = 0; i < 3 && el != null && !el.tagName().equals("body"); i++, el = el.parent()) {
            if (el.text().length() <= 40 && HAS_CURRENCY.matcher(el.text()).find()) {
                return el;
            }
        }
        return e;
    }

    private static boolean hasQualifyingChild(Element e, Map<Element, String> origins) {
        for (Element child : e.getAllElements()) {
            if (child != e && origins.containsKey(child)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The shortest selector whose first match is this element: the poller uses the first match.
     * Short selectors survive page changes better than full paths. Null if nothing usable.
     */
    static String selectorFor(Document doc, Element e) {
        List<String> tries = new ArrayList<>();
        if (!e.id().isBlank() && SIMPLE_CLASS.matcher(e.id()).matches()) {
            tries.add("#" + e.id());
        }
        if (e.hasAttr("itemprop")) {
            tries.add(e.tagName() + "[itemprop=" + e.attr("itemprop") + "]");
        }
        if (e.hasAttr("property")) {
            tries.add(e.tagName() + "[property=" + e.attr("property") + "]");
        }
        List<String> classes = e.classNames().stream().filter(c -> SIMPLE_CLASS.matcher(c).matches()).toList();
        for (String c : classes) {
            tries.add("." + c);
            tries.add(e.tagName() + "." + c);
        }
        if (classes.size() > 1) {
            tries.add(e.tagName() + "." + String.join(".", classes));
        }
        // Anchored on the nearest ancestor with an id: "#corePrice_feature_div .a-price" survives page
        // changes that a full path from <html> wouldn't.
        Element anchor = e.parent();
        for (int i = 0; i < 8 && anchor != null; i++, anchor = anchor.parent()) {
            if (!anchor.id().isBlank() && SIMPLE_CLASS.matcher(anchor.id()).matches()) {
                for (String c : classes) {
                    tries.add("#" + anchor.id() + " ." + c);
                }
                if (classes.size() > 1) {
                    tries.add("#" + anchor.id() + " ." + String.join(".", classes));
                }
                tries.add("#" + anchor.id() + " " + e.tagName());
                break;
            }
        }
        Element parent = e.parent();
        if (parent != null) {
            List<String> parentClasses = parent.classNames().stream().filter(c -> SIMPLE_CLASS.matcher(c).matches()).toList();
            for (String pc : parentClasses) {
                for (String c : classes) {
                    tries.add("." + pc + " ." + c);
                }
            }
        }
        for (String sel : tries) {
            try {
                if (doc.selectFirst(sel) == e) {
                    return sel;
                }
            } catch (RuntimeException invalid) {
                // try the next
            }
        }
        String path = e.cssSelector();
        return doc.selectFirst(path) == e ? path : null;
    }

    /** "£999.00", for a price from data, which has no text of its own on the page. */
    private static String display(BigDecimal amount, Currency currency) {
        BigDecimal a = amount.stripTrailingZeros();
        String plain = a.scale() <= 2 ? String.format(Locale.UK, "%,.2f", a) : a.toPlainString();
        String symbol = SYMBOLS.entrySet().stream().filter(x -> x.getValue().equals(currency.getCurrencyCode()))
                .map(Map.Entry::getKey).findFirst().orElse(null);
        return symbol != null ? symbol + plain : plain + " " + currency.getCurrencyCode();
    }

    private static String context(Element e) {
        Element around = e.parent() != null && e.parent().text().length() <= 160 ? e.parent() : e;
        String text = around.text();
        return text.length() <= 120 ? text : text.substring(0, 117) + "...";
    }

    private static boolean looksOld(Element e, String context) {
        for (Element el = e; el != null && el.tagName() != null; el = el.parent()) {
            String tag = el.tagName().toLowerCase(Locale.ROOT);
            if (tag.equals("del") || tag.equals("s") || tag.equals("strike")) {
                return true;
            }
            if (OLD_PRICE_CLASS.matcher(el.className()).find()) {
                return true;
            }
            if (tag.equals("body")) {
                break;
            }
        }
        String own = e.text();
        if (OLD_PRICE.matcher(own).find()) {
            return true; // "£5 off", "Was £99"
        }
        int at = context.indexOf(own);
        String justBefore = at > 0 ? context.substring(Math.max(0, at - 20), at) : "";
        return OLD_PRICE.matcher(justBefore).find(); // "RRP <span>£99</span>"
    }

    private static String title(Document doc) {
        Element og = doc.selectFirst("meta[property=og:title]");
        String t = og != null && !og.attr("content").isBlank() ? og.attr("content") : doc.title();
        t = t == null ? "" : t.strip();
        return t.length() <= 120 ? t : t.substring(0, 117) + "...";
    }

    private static Optional<String> metaCurrency(Document doc) {
        Element m = doc.selectFirst("meta[itemprop=priceCurrency], meta[property=product:price:currency], meta[property=og:price:currency]");
        return Optional.ofNullable(m).map(x -> x.attr("content").strip().toUpperCase(Locale.ROOT)).filter(PriceDetector::isCurrency);
    }

    private static Optional<String> symbolCurrency(Iterable<Element> elements) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Element e : elements) {
            SYMBOLS.forEach((symbol, code) -> {
                if (e.text().contains(symbol)) {
                    counts.merge(code, 1, Integer::sum);
                }
            });
        }
        return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey);
    }

    private static boolean isCurrency(String code) {
        try {
            Currency.getInstance(code);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private record StructuredPrice(BigDecimal price, String currency) {
    }
}
