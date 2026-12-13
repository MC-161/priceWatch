package dev.pricewatch.poll;

import dev.pricewatch.price.Money;
import java.time.Duration;

/**
 * Result of one poll. A failure is its own case, never a price of zero:
 * a parse failure read as 0 would fire a false alert.
 */
public sealed interface PollOutcome {

    String rawResponse();

    record Success(Money price, int httpStatus, String rawResponse) implements PollOutcome {
    }

    /** Fetched fine, but the page didn't contain a readable price. */
    record ParseFailure(String reason, int httpStatus, String rawResponse) implements PollOutcome {
    }

    /**
     * Couldn't fetch. {@code httpStatus} is null if there was no response.
     *
     * @param retryAfter the server's Retry-After, if it sent one
     * @param sourceFault true if this says the <em>site</em> is unhealthy (timeouts, 5xx, 429), so it
     *     counts towards backoff and the breaker. A 404 is one bad URL and says nothing about the site.
     */
    record FetchFailure(String reason, Integer httpStatus, String rawResponse, Duration retryAfter,
                        boolean sourceFault) implements PollOutcome {

        /**
         * The connection or the server failed, which often passes in a minute, so it's worth another
         * try soon. Not a 429 or a robot check: those are the site asking for fewer visits.
         */
        public boolean maybeBrief() {
            return sourceFault && (httpStatus == null || httpStatus >= 500);
        }

        /** No response at all: connection refused, timeout, deadline. */
        public static FetchFailure network(String reason) {
            return new FetchFailure(reason, null, null, null, true);
        }

        public static FetchFailure http(int status, String body, Duration retryAfter) {
            return new FetchFailure("HTTP " + status, status, body, retryAfter, status == 429 || status >= 500);
        }

        /** We chose not to fetch or keep it (robots.txt, oversized page). Not the site's fault. */
        public static FetchFailure refused(String reason) {
            return new FetchFailure(reason, null, null, null, false);
        }
    }
}
