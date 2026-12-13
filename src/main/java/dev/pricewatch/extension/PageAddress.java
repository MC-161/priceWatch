package dev.pricewatch.extension;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Whether two addresses are the same product page. Shops add tracking to their links, so the same
 * page rarely has the same address twice.
 *
 * <p>Only parameters known to be tracking are ignored. Any other difference counts as a different
 * page, because in many shops {@code ?variant=} or {@code ?sku=} picks the product: saving one
 * variant's price under another would be worse than not recognising the page.
 */
final class PageAddress {

    private static final Set<String> TRACKING = Set.of("gclid", "gbraid", "wbraid", "gad_source", "gad_campaignid",
            "dclid", "fbclid", "msclkid", "ttclid", "awc", "cjevent", "irclickid", "mc_cid", "mc_eid", "_ga", "_gl",
            "clickpr", "clicksr", "clickorigin", "tag");

    private PageAddress() {
    }

    /** The address without tracking parameters or the part after #. */
    static String clean(String url) {
        String noFragment = url.split("#", 2)[0];
        String[] parts = noFragment.split("\\?", 2);
        String query = parts.length < 2 ? "" : Arrays.stream(parts[1].split("&"))
                .filter(p -> !p.isBlank() && !isTracking(p.split("=", 2)[0]))
                .collect(Collectors.joining("&"));
        return query.isEmpty() ? parts[0] : parts[0] + "?" + query;
    }

    static boolean same(String a, String b) {
        return key(a).equals(key(b));
    }

    private static boolean isTracking(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith("utm_") || TRACKING.contains(n);
    }

    /** Host in lower case, path without a trailing slash, remaining parameters in order of name. */
    private static String key(String url) {
        String[] parts = clean(url).replaceFirst("^(?i)https?://", "").split("\\?", 2);
        int slash = parts[0].indexOf('/');
        String host = (slash < 0 ? parts[0] : parts[0].substring(0, slash)).toLowerCase(Locale.ROOT);
        String path = slash < 0 ? "" : parts[0].substring(slash).replaceFirst("/+$", "");
        String query = parts.length < 2 ? "" : Arrays.stream(parts[1].split("&")).sorted().collect(Collectors.joining("&"));
        return host + path + "?" + query;
    }
}
