package dev.pricewatch.source;

import java.time.Duration;

/**
 * Circuit breaker transitions, pure. The state itself lives in the {@code source} table so every
 * instance shares it: an in-memory breaker per JVM would make N instances each learn about an
 * outage separately, and together exceed a rate limit N times over.
 *
 * <pre>
 * CLOSED ──(threshold consecutive source failures)──▶ OPEN
 * OPEN ──(cooldown passed; one claim flips it)──▶ HALF_OPEN (one probe in flight)
 * HALF_OPEN ──probe succeeds──▶ CLOSED      HALF_OPEN ──probe fails──▶ OPEN
 * </pre>
 *
 * Only failures that say the site is unhealthy count: timeouts, 5xx, 429. A 404 or a parse
 * failure is one bad target, and shouldn't stop every other target on that site.
 */
public final class Breaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    /**
     * @param openFor null unless the result is OPEN
     * @param holdOff how long before any claim for this host (the backoff)
     */
    public record Next(State state, int failures, Duration openFor, Duration holdOff) {
    }

    private Breaker() {
    }

    public static Next onHealthy() {
        return new Next(State.CLOSED, 0, null, Duration.ZERO);
    }

    public static Next onSourceFailure(State current, int failuresSoFar, int threshold, Duration backoff, Duration cooldown) {
        int failures = failuresSoFar + 1;
        boolean open = current == State.HALF_OPEN || failures >= threshold;
        return open
                ? new Next(State.OPEN, failures, cooldown, backoff)
                : new Next(State.CLOSED, failures, null, backoff);
    }
}
