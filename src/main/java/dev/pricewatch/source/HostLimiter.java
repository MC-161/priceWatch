package dev.pricewatch.source;

import dev.pricewatch.PriceWatchProperties;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Component;

/**
 * At most {@code max-concurrent-per-host} polls in flight to one host, from this instance.
 * Backoff and the breaker handle a site that's failing; this handles one that's merely slow,
 * which would otherwise occupy every worker and delay every other site.
 *
 * <p>Per instance, not global: N instances allow N × the limit. A global limit would mean
 * serialising claims on the source row, which costs every claim a lock wait. Rate-limit
 * responses (429) are handled globally, through backoff in the source table.
 */
@Component
public class HostLimiter {

    private final int perHost;
    private final Map<String, Semaphore> permits = new ConcurrentHashMap<>();

    public HostLimiter(PriceWatchProperties props) {
        this.perHost = props.source().maxConcurrentPerHost();
    }

    public boolean tryAcquire(String host) {
        return permits.computeIfAbsent(host, h -> new Semaphore(perHost)).tryAcquire();
    }

    public void release(String host) {
        permits.get(host).release();
    }

    /** Hosts with no room left, so the next claim can skip their jobs. */
    public Set<String> saturated() {
        return permits.entrySet().stream()
                .filter(e -> e.getValue().availablePermits() == 0)
                .map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
    }
}
