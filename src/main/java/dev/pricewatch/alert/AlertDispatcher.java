package dev.pricewatch.alert;

import dev.pricewatch.PriceWatchProperties;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Sends what the outbox holds. At-least-once: a row is marked sent only after the notifier
 * returns, so a crash between the two causes a resend, which the receiver deduplicates by
 * sequence id. At-least-once delivery plus receiver deduplication is the exactly-once
 * <em>effect</em>; exactly-once delivery over a network doesn't exist.
 *
 * <p>Claiming is the job-claim problem again, solved the same way: {@code SKIP LOCKED} to
 * split rows between dispatchers, and {@code next_attempt_at} pushed forward as a lease so a
 * dispatcher that dies mid-send doesn't strand the row. No transaction is open during the send.
 */
@Service
public class AlertDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AlertDispatcher.class);

    private final JdbcClient jdbc;
    private final Notifier notifier;
    private final int batch;
    private final int maxAttempts;
    private final long leaseSeconds;

    public AlertDispatcher(JdbcClient jdbc, Notifier notifier, PriceWatchProperties props) {
        this.jdbc = jdbc;
        this.notifier = notifier;
        this.batch = props.alert().dispatchBatch();
        this.maxAttempts = props.alert().maxAttempts();
        this.leaseSeconds = props.alert().sendLease().toSeconds();
    }

    /** @return how many alerts were sent this pass */
    public int dispatch() {
        int sent = 0;
        for (Alert a : claim()) {
            Notifier to = notifier.now();
            try {
                to.send(a);
            } catch (RuntimeException e) {
                failed(a, e);
                continue;
            }
            jdbc.sql("UPDATE outbox SET sent_at = now(), sent_to = :place, last_error = NULL WHERE id = :id AND sent_at IS NULL")
                    .param("place", to.place()).param("id", a.id()).update();
            sent++;
        }
        return sent;
    }

    /** One statement, so it's atomic without @Transactional (and can't be broken by self-invocation). */
    List<Alert> claim() {
        return jdbc.sql("""
                        WITH batch AS (
                            SELECT id FROM outbox
                            WHERE sent_at IS NULL AND failed_at IS NULL AND next_attempt_at <= now()
                            ORDER BY created_at
                            LIMIT :n
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE outbox o
                        SET attempts = o.attempts + 1,
                            next_attempt_at = now() + :lease * interval '1 second'
                        FROM batch
                        WHERE o.id = batch.id
                        RETURNING o.id, o.target_id, o.attempts, o.payload ->> 'name' AS name,
                                  o.payload ->> 'url' AS url, o.payload ->> 'price' AS price,
                                  o.payload ->> 'threshold' AS threshold""")
                .param("n", batch)
                .param("lease", leaseSeconds)
                .query((rs, row) -> new Alert(rs.getObject("id", UUID.class), rs.getLong("target_id"),
                        rs.getString("name"), rs.getString("url"), rs.getString("price"), rs.getString("threshold"), rs.getInt("attempts")))
                .list();
    }

    /** Retry later, 30s doubling to a 1h cap; after max attempts, stop and flag it for a person. */
    private void failed(Alert a, RuntimeException e) {
        String error = String.valueOf(e.getMessage());
        if (a.attempt() >= maxAttempts) {
            jdbc.sql("UPDATE outbox SET failed_at = now(), last_error = :err WHERE id = :id")
                    .param("err", error).param("id", a.id()).update();
            log.error("giving up on alert {} for target={} after {} attempts: {}", a.id(), a.targetId(), a.attempt(), error);
            return;
        }
        long delay = Math.min(3600, 30L << Math.min(a.attempt() - 1, 7));
        jdbc.sql("UPDATE outbox SET next_attempt_at = now() + :s * interval '1 second', last_error = :err WHERE id = :id")
                .param("s", delay).param("err", error).param("id", a.id()).update();
        log.warn("alert {} send failed (attempt {}), retrying in {}s: {}", a.id(), a.attempt(), delay, error);
    }
}
