package dev.pricewatch.source;

import crawlercommons.robots.BaseRobotRules;
import crawlercommons.robots.SimpleRobotRulesParser;
import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.poll.PageFetcher;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Checks robots.txt before each poll. One fetch per site per {@code robots-cache-for} (24h),
 * cached in memory: the rules are public and rarely change, so each instance keeping its own copy
 * costs one extra request per site per day.
 *
 * <p>When robots.txt can't be read, the rule follows RFC 9309: a 4xx means no rules, so polling
 * is allowed. A 5xx or no response means the site is unwell, and that is treated as a failure of
 * the site, so it counts towards backoff and the breaker.
 */
@Component
public class RobotsPolicy {

    private static final Logger log = LoggerFactory.getLogger(RobotsPolicy.class);
    private static final String ROBOT_NAME = "pricewatch";

    public sealed interface Verdict {
        record Allowed() implements Verdict {
        }

        record Disallowed() implements Verdict {
        }

        /** The site's address isn't allowed at all (see UrlGuard). */
        record Blocked(String reason) implements Verdict {
        }

        /** robots.txt itself couldn't be fetched. Not cached: it's tried again next poll. */
        record Unreachable(String reason) implements Verdict {
        }
    }

    private record Cached(BaseRobotRules rules, Instant expiresAt) {
    }

    private final PageFetcher fetcher;
    private final Duration cacheFor;
    private final Clock clock = Clock.systemUTC();
    private final SimpleRobotRulesParser parser = new SimpleRobotRulesParser();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public RobotsPolicy(PageFetcher fetcher, PriceWatchProperties props) {
        this.fetcher = fetcher;
        this.cacheFor = props.source().robotsCacheFor();
    }

    public Verdict check(String url) {
        URI uri = URI.create(url);
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        Cached cached = fresh(origin);
        if (cached == null) {
            // One fetch per site at a time. Without this, two polls of the same site in one tick
            // both missed the cache and both fetched robots.txt (found by ResilienceIT). Other
            // sites aren't held up: the lock is per site.
            synchronized (locks.computeIfAbsent(origin, o -> new Object())) {
                cached = fresh(origin);
                if (cached == null) {
                    String robotsUrl = origin + "/robots.txt";
                    PageFetcher.Page page;
                    try {
                        page = fetcher.get(robotsUrl);
                    } catch (PageFetcher.BlockedException e) {
                        return new Verdict.Blocked(e.getMessage());
                    } catch (IOException e) {
                        return new Verdict.Unreachable("couldn't read robots.txt: " + PageFetcher.describe(e));
                    }
                    if (page.status() >= 500) {
                        return new Verdict.Unreachable("robots.txt returned HTTP " + page.status());
                    }
                    BaseRobotRules rules = page.ok()
                            ? parser.parseContent(robotsUrl, page.body().getBytes(StandardCharsets.UTF_8), "text/plain",
                                    List.of(ROBOT_NAME))
                            : parser.failedFetch(page.status()); // 4xx: allow all, per RFC 9309
                    cached = new Cached(rules, clock.instant().plus(cacheFor));
                    cache.put(origin, cached);
                    log.info("robots.txt for {}: HTTP {}", origin, page.status());
                }
            }
        }
        return cached.rules().isAllowed(url) ? new Verdict.Allowed() : new Verdict.Disallowed();
    }

    private Cached fresh(String origin) {
        Cached c = cache.get(origin);
        return c == null || clock.instant().isAfter(c.expiresAt()) ? null : c;
    }

    /** For tests that change a stub site's robots.txt. */
    public void forget() {
        cache.clear();
    }
}
