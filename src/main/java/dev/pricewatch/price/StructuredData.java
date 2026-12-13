package dev.pricewatch.price;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Prices in a page's schema.org product data (JSON-LD), and selectors that point at one.
 *
 * <p>Why this matters: shops that draw their prices with JavaScript still put the price in the
 * page's HTML as JSON-LD, because that's what Google Shopping and search results read. So this
 * works without running the page's scripts, and it's sturdier than a CSS selector: it follows
 * the shop's data, not its layout, which changes with every redesign.
 *
 * <p>A selector looks like {@code json-ld:[@type=Product]/offers/price}. It starts from the list of
 * every JSON-LD item on the page. Each step is a field name, a list index, or {@code [field=value]}
 * for the first list item with that field: so a variant is found by its SKU rather than its
 * position, which survives the shop reordering variants. {@code %}, {@code /} and {@code ]} in a
 * value are percent-encoded.
 */
public final class StructuredData {

    public static final String PREFIX = "json-ld:";

    /**
     * @param selector a {@code json-ld:} selector that reads this price
     * @param label what the offer is for, from the product data: name, SKU, colour
     * @param lowestOfRange the lowest of several prices ("from £1,299"), not one option's price
     * @param otherProduct inside a related, similar or listed product rather than this one
     * @param oldPrice a strikethrough or list price
     */
    public record Offer(String selector, BigDecimal price, String currency, String label,
                        boolean lowestOfRange, boolean otherProduct, boolean oldPrice) {
    }

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final int MAX_DEPTH = 12;
    private static final int MAX_OFFERS = 50;
    /** Fields that identify a list item, most specific first. */
    private static final List<String> IDENTIFIERS = List.of("sku", "gtin", "gtin13", "gtin12", "productID", "productGroupID", "@id", "url", "name", "@type");
    /** Fields whose contents describe a different product. */
    private static final Set<String> OTHER_PRODUCT_FIELDS = Set.of(
            "isRelatedTo", "isSimilarTo", "isAccessoryOrSparePartFor", "isConsumableFor", "itemListElement", "relatedLink");
    private static final Pattern OLD_PRICE_TYPE = Pattern.compile("(Strikethrough|ListPrice|SRP|MSRP|InvoicePrice)", Pattern.CASE_INSENSITIVE);
    private static final Pattern STEP_FILTER = Pattern.compile("\\[([^=\\]]+)=([^\\]]*)]");

    private StructuredData() {
    }

    public static boolean isSelector(String selector) {
        return selector != null && selector.startsWith(PREFIX);
    }

    /** @throws IllegalArgumentException if it isn't a well-formed {@code json-ld:} selector */
    public static void validate(String selector) {
        String path = selector.substring(PREFIX.length());
        if (path.isBlank()) {
            throw new IllegalArgumentException("empty path");
        }
        for (String step : path.split("/", -1)) {
            if (step.isEmpty() || (step.startsWith("[") && !STEP_FILTER.matcher(step).matches())) {
                throw new IllegalArgumentException("bad step: " + step);
            }
        }
    }

    /** The text at a {@code json-ld:} selector, as the poller reads it. Empty if nothing's there. */
    public static Optional<String> read(Document doc, String selector) {
        JsonNode node = roots(doc);
        for (String step : selector.substring(PREFIX.length()).split("/", -1)) {
            node = step(node, step);
            if (node == null) {
                return Optional.empty();
            }
        }
        return node.isValueNode() && !node.isNull() ? Optional.of(node.asString()) : Optional.empty();
    }

    /**
     * The currency that applies to a {@code json-ld:} price: the nearest {@code priceCurrency} on the
     * way to it, so a price inside a priceSpecification uses its offer's.
     */
    static Optional<String> currencyAt(Document doc, String selector) {
        JsonNode node = roots(doc);
        Optional<String> currency = Optional.empty();
        for (String step : selector.substring(PREFIX.length()).split("/", -1)) {
            if (node == null) {
                return Optional.empty();
            }
            Optional<String> here = valueOf(node.get("priceCurrency")).map(c -> c.toUpperCase(Locale.ROOT));
            currency = here.isPresent() ? here : currency;
            node = step(node, step);
        }
        return currency;
    }

    /** Every offer price in the page's product data, in page order. */
    public static List<Offer> offers(Document doc) {
        List<Offer> found = new ArrayList<>();
        ArrayNode roots = roots(doc);
        for (int i = 0; i < roots.size(); i++) {
            walk(roots.get(i), PREFIX + stepInto(roots, i), null, null, false, 0, found);
        }
        return found;
    }

    /** All JSON-LD items as one list: top-level arrays and {@code @graph} lists are flattened. */
    private static ArrayNode roots(Document doc) {
        ArrayNode roots = JSON.createArrayNode();
        for (Element script : doc.select("script[type=application/ld+json]")) {
            JsonNode tree;
            try {
                tree = JSON.readTree(script.data());
            } catch (Exception malformed) {
                continue; // shops often ship broken JSON-LD; the rest of the page still counts
            }
            if (tree == null) {
                continue;
            }
            for (JsonNode item : tree.isArray() ? tree : List.of(tree)) {
                if (item.isObject() && item.path("@graph").isArray()) {
                    item.get("@graph").forEach(roots::add);
                } else {
                    roots.add(item);
                }
            }
        }
        return roots;
    }

    private static JsonNode step(JsonNode node, String step) {
        var filter = STEP_FILTER.matcher(step);
        if (filter.matches()) {
            if (!node.isArray()) {
                return null;
            }
            String field = decode(filter.group(1));
            String value = decode(filter.group(2));
            for (JsonNode item : node) {
                if (item.isObject() && valueOf(item.get(field)).filter(value::equals).isPresent()) {
                    return item;
                }
            }
            return null;
        }
        if (node.isArray() && step.chars().allMatch(Character::isDigit) && step.length() < 6) {
            return node.get(Integer.parseInt(step));
        }
        return node.isObject() ? node.get(decode(step)) : null;
    }

    private static void walk(JsonNode node, String path, String label, String currency, boolean other, int depth,
                             List<Offer> found) {
        if (node == null || depth > MAX_DEPTH || found.size() >= MAX_OFFERS) {
            return;
        }
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                walk(node.get(i), path + "/" + stepInto((ArrayNode) node, i), label, currency, other, depth + 1, found);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        label = labelOf(node).orElse(label);
        currency = valueOf(node.get("priceCurrency")).map(c -> c.toUpperCase(Locale.ROOT)).orElse(currency);
        String type = node.path("@type").asString("");
        boolean range = type.contains("AggregateOffer") || (!node.has("price") && node.has("lowPrice"));
        boolean old = OLD_PRICE_TYPE.matcher(node.path("priceType").asString("")).find();
        boolean offerLike = type.contains("Offer") || type.contains("PriceSpecification") || node.has("priceCurrency");
        if (offerLike) {
            String field = node.has("price") ? "price" : "lowPrice";
            Optional<BigDecimal> price = valueOf(node.get(field)).flatMap(StructuredData::amount);
            if (price.isPresent()) {
                found.add(new Offer(path + "/" + field, price.get(), currency, offerLabel(node, label), range, other, old));
            }
        }
        for (var f : node.properties()) {
            if (f.getValue().isContainer()) {
                walk(f.getValue(), path + "/" + encode(f.getKey()), label, currency,
                        other || OTHER_PRODUCT_FIELDS.contains(f.getKey()), depth + 1, found);
            }
        }
    }

    /**
     * The step to item {@code i}: a filter on a field no other item shares, so it still finds the
     * same item if the list is reordered; the index only as a last resort.
     */
    private static String stepInto(ArrayNode list, int i) {
        JsonNode item = list.get(i);
        if (item.isObject()) {
            for (String field : IDENTIFIERS) {
                Optional<String> value = valueOf(item.get(field));
                if (value.isPresent() && value.get().length() <= 200 && unique(list, field, value.get())) {
                    return "[" + encode(field) + "=" + encode(value.get()) + "]";
                }
            }
        }
        return Integer.toString(i);
    }

    private static boolean unique(ArrayNode list, String field, String value) {
        int n = 0;
        for (JsonNode item : list) {
            if (item.isObject() && valueOf(item.get(field)).filter(value::equals).isPresent()) {
                n++;
            }
        }
        return n == 1;
    }

    /** The product's label plus what tells this offer apart from its siblings: its SKU and stock. */
    private static String offerLabel(JsonNode offer, String label) {
        StringBuilder s = new StringBuilder(label == null ? "" : label);
        valueOf(offer.get("sku")).filter(sku -> !s.toString().contains(sku))
                .ifPresent(sku -> s.append(s.isEmpty() ? "" : ", ").append("SKU ").append(sku));
        String stock = offer.path("availability").asString("");
        if (stock.matches("(?i).*(OutOfStock|SoldOut|Discontinued).*")) {
            s.append(s.isEmpty() ? "" : ", ").append("out of stock");
        }
        return s.isEmpty() ? null : s.toString();
    }

    private static Optional<String> labelOf(JsonNode node) {
        Optional<String> name = valueOf(node.get("name"));
        if (name.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder s = new StringBuilder(name.get().strip());
        for (String extra : List.of("color", "size")) {
            valueOf(node.get(extra)).filter(v -> !s.toString().contains(v)).ifPresent(v -> s.append(", ").append(v));
        }
        String label = s.toString();
        return Optional.of(label.length() <= 100 ? label : label.substring(0, 97) + "...");
    }

    private static Optional<String> valueOf(JsonNode node) {
        return node != null && (node.isString() || node.isNumber()) && !node.asString().isBlank()
                ? Optional.of(node.asString().strip()) : Optional.empty();
    }

    private static Optional<BigDecimal> amount(String text) {
        try {
            BigDecimal p = new BigDecimal(text);
            return p.signum() > 0 ? Optional.of(p) : Optional.empty();
        } catch (NumberFormatException notPlain) {
            return Optional.empty(); // "£99.99" or "99,99": not the plain number the schema asks for
        }
    }

    private static String encode(String s) {
        return s.replace("%", "%25").replace("/", "%2F").replace("]", "%5D").replace("=", "%3D");
    }

    private static String decode(String s) {
        return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
