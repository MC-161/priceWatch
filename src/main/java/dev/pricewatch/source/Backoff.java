package dev.pricewatch.source;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * How long to leave a struggling site alone: exponential with full jitter.
 *
 * <pre>delay = random(0, min(cap, base × 2^(failures − 1))), then at least Retry-After</pre>
 *
 * Exponential gives the site room to recover; the randomness stops many targets (or many
 * instances) retrying in step and hitting it in waves; the cap bounds the wait.
 */
public final class Backoff {

    private Backoff() {
    }

    /** The ceiling before jitter: base, 2×base, 4×base … up to cap. */
    public static Duration ceiling(int failures, Duration base, Duration cap) {
        if (failures < 1) {
            return Duration.ZERO;
        }
        int doublings = Math.min(failures - 1, 30); // 2^30 × any sane base is far past any cap
        long millis = base.toMillis() << doublings;
        return millis < 0 || millis > cap.toMillis() ? cap : Duration.ofMillis(millis);
    }

    public static Duration delay(int failures, Duration base, Duration cap, Duration retryAfter, RandomGenerator random) {
        long ceiling = ceiling(failures, base, cap).toMillis();
        Duration jittered = Duration.ofMillis(ceiling == 0 ? 0 : random.nextLong(ceiling + 1));
        return retryAfter != null && retryAfter.compareTo(jittered) > 0 ? retryAfter : jittered;
    }
}
