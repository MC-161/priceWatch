package dev.pricewatch.source;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.poll.PollOutcome;
import java.time.Duration;
import java.util.List;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Backoff and breaker state per host, in the {@code source} table. */
@Service
public class SourceHealth {

    private static final Logger log = LoggerFactory.getLogger(SourceHealth.class);

    private record Row(Breaker.State breaker, int failures) {
    }

    private final JdbcClient jdbc;
    private final PriceWatchProperties.Source config;
    private final long leaseSeconds;
    private final RandomGenerator random = RandomGenerator.getDefault();

    public SourceHealth(JdbcClient jdbc, PriceWatchProperties props) {
        this.jdbc = jdbc;
        this.config = props.source();
        this.leaseSeconds = props.scheduler().lease().toSeconds();
    }

    public void register(String host) {
        jdbc.sql("INSERT INTO source (host) VALUES (:h) ON CONFLICT DO NOTHING").param("h", host).update();
    }

    /**
     * Hosts whose breaker cooldown has passed and that have a due job. Each returned host has been
     * flipped to HALF_OPEN, which keeps every other claim off it, so the caller may claim exactly one
     * job for it: the probe. {@code open_until} becomes the probe's deadline: if the probe's instance
     * dies, the host is offered again after one lease. One statement, so two instances can't both
     * win the same host.
     */
    public List<String> takeProbes(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbc.sql("""
                        WITH ready AS (
                            SELECT s.host FROM source s
                            WHERE s.breaker <> 'CLOSED' AND s.open_until <= now() AND s.next_allowed_at <= now()
                              AND EXISTS (
                                  SELECT 1 FROM job j JOIN target t ON t.id = j.target_id
                                  WHERE t.host = s.host AND j.next_due_at <= now()
                                    AND (j.lease_expires_at IS NULL OR j.lease_expires_at < now()))
                            LIMIT :n
                            FOR UPDATE OF s SKIP LOCKED
                        )
                        UPDATE source s
                        SET breaker = 'HALF_OPEN', open_until = now() + :lease * interval '1 second'
                        FROM ready
                        WHERE s.host = ready.host
                        RETURNING s.host""")
                .param("n", limit)
                .param("lease", leaseSeconds)
                .query(String.class)
                .list();
    }

    /**
     * Update the host's state from one poll. Runs inside the fenced complete(), so a result that
     * lost its lease can't move the breaker either.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(String host, PollOutcome outcome) {
        boolean sourceFault = outcome instanceof PollOutcome.FetchFailure f && f.sourceFault();
        if (!sourceFault) {
            // Conditional, so a healthy host doesn't take a row lock and a write on every poll.
            int changed = jdbc.sql("""
                            UPDATE source SET breaker = 'CLOSED', consecutive_failures = 0, open_until = NULL
                            WHERE host = :h AND (breaker <> 'CLOSED' OR consecutive_failures <> 0)""")
                    .param("h", host).update();
            if (changed > 0) {
                log.info("source {} healthy again: breaker CLOSED", host);
            }
            return;
        }

        register(host);
        Row row = jdbc.sql("SELECT breaker, consecutive_failures FROM source WHERE host = :h FOR UPDATE")
                .param("h", host)
                .query((rs, n) -> new Row(Breaker.State.valueOf(rs.getString("breaker")), rs.getInt("consecutive_failures")))
                .single();
        var failure = (PollOutcome.FetchFailure) outcome;
        Duration backoff = Backoff.delay(row.failures() + 1, config.backoffBase(), config.backoffCap(),
                failure.retryAfter(), random);
        Breaker.Next next = Breaker.onSourceFailure(row.breaker(), row.failures(), config.breakerThreshold(),
                backoff, config.breakerCooldown());

        jdbc.sql("""
                        UPDATE source
                        SET breaker = :state, consecutive_failures = :failures,
                            open_until = CASE WHEN :state = 'OPEN' THEN now() + :openMs * interval '1 millisecond' END,
                            next_allowed_at = now() + :holdMs * interval '1 millisecond'
                        WHERE host = :h""")
                .param("state", next.state().name())
                .param("failures", next.failures())
                .param("openMs", next.openFor() == null ? 0 : next.openFor().toMillis())
                .param("holdMs", next.holdOff().toMillis())
                .param("h", host)
                .update();

        if (next.state() == Breaker.State.OPEN && row.breaker() != Breaker.State.OPEN) {
            log.warn("source {} breaker OPEN after {} consecutive failures ({}), for {}",
                    host, next.failures(), failure.reason(), next.openFor());
        } else {
            log.info("source {} failure {} ({}), backing off {}", host, next.failures(), failure.reason(), backoff);
        }
    }
}
