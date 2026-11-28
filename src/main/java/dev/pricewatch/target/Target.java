package dev.pricewatch.target;

import dev.pricewatch.price.Money;
import java.net.URI;
import java.time.Instant;
import java.util.Locale;

/** @param host lower-cased host of {@code url}: the unit that backoff and the breaker apply to */
public record Target(long id, String url, String host, String selector, Money threshold, int intervalSeconds,
                     Instant createdAt) {

    /** @throws IllegalArgumentException if the URL has no host */
    public static String hostOf(String url) {
        String host = URI.create(url).getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("no host in " + url);
        }
        return host.toLowerCase(Locale.ROOT);
    }
}
