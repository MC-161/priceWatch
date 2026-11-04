package dev.pricewatch.target;

import dev.pricewatch.price.Money;
import java.time.Instant;

public record Target(long id, String url, String selector, Money threshold, int intervalSeconds, Instant createdAt) {
}
