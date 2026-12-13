package dev.pricewatch;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.util.unit.DataSize;

/** The defaults from application.yml, as a record, for unit tests that need properties. */
public final class TestProps {

    private TestProps() {
    }

    public static PriceWatchProperties with(Duration deadline, Duration lease) {
        return build(deadline, lease, true);
    }

    /** As in production: the SSRF guard checks addresses. */
    public static PriceWatchProperties strict() {
        return build(Duration.ofSeconds(30), Duration.ofMinutes(2), false);
    }

    private static PriceWatchProperties build(Duration deadline, Duration lease, boolean allowPrivate) {
        return new PriceWatchProperties("test-instance",
                new PriceWatchProperties.Http("PriceWatch/test", Duration.ofSeconds(5), Duration.ofSeconds(10),
                        deadline, DataSize.ofMegabytes(2), allowPrivate),
                new PriceWatchProperties.Scheduler(false, Duration.ofSeconds(1), 10, 8, lease),
                new PriceWatchProperties.Source(2, 5, Duration.ofSeconds(30), Duration.ofHours(1),
                        Duration.ofMinutes(10), Duration.ofHours(24)),
                new PriceWatchProperties.Alert(new BigDecimal("0.05"), Duration.ofSeconds(5), 20, 10,
                        Duration.ofMinutes(1), new PriceWatchProperties.Ntfy("https://ntfy.sh", "")));
    }

    public static PriceWatchProperties defaults() {
        return with(Duration.ofSeconds(30), Duration.ofMinutes(2));
    }
}
