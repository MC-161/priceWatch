package dev.pricewatch.target;

import dev.pricewatch.price.Money;
import java.net.URI;
import java.time.Instant;
import java.util.Locale;

/**
 * @param host lower-cased host of {@code url}: the unit that backoff and the breaker apply to
 * @param name what the person calls it; null means show the host
 * @param imageUrl the product's picture, from the page; null if it has none
 * @param manual the person enters the prices; Price Watch never fetches the page
 */
public record Target(long id, String url, String host, String name, String selector, Money threshold,
                     int intervalSeconds, Instant createdAt, String imageUrl, boolean manual) {

    /** Stored as a manual target's selector, which is never used. */
    static final String NO_SELECTOR = "manual";

    /** @throws IllegalArgumentException if the URL has no host */
    public static String hostOf(String url) {
        String host = URI.create(url).getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("no host in " + url);
        }
        return host.toLowerCase(Locale.ROOT);
    }
}
