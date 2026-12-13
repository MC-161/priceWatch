package dev.pricewatch.web;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.alert.Notifier;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import dev.pricewatch.schedule.Pause;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * What the distributed machinery is doing right now: who holds which jobs, which sites are backed
 * off or broken, and what's waiting in the outbox. Read-only, straight from the tables.
 *
 * <p>Instances are only visible while they hold a claim: there's no heartbeat table, so an idle
 * instance can't be told apart from a stopped one.
 */
@RestController
class StatusController {

    /**
     * @param paused checks are paused for every instance (see Pause)
     * @param alertsGoTo "phone", "computer", both, or "log" when nobody would be told
     */
    record Status(String thisInstance, boolean paused, Jobs jobs, List<Holder> claimsByInstance, List<Site> sites, Outbox outbox,
                  String alertsGoTo) {
    }

    record Jobs(long total, long dueNow, long claimed) {
    }

    record Holder(String instance, long claims) {
    }

    record Site(String host, long targets, String breaker, int consecutiveFailures, Instant openUntil,
                Instant nextAllowedAt) {
    }

    record Outbox(long pending, long failed, long sentLast24h) {
    }

    private final JdbcClient jdbc;
    private final String instanceId;
    private final Pause pause;
    private final Notifier notifier;

    StatusController(JdbcClient jdbc, PriceWatchProperties props, Pause pause, Notifier notifier) {
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.instanceId = props.instanceId();
        this.pause = pause;
    }

    /** Stop starting new checks, on every instance, until resumed. Survives restarts. */
    @PostMapping("/system/pause")
    ResponseEntity<Void> pause() {
        pause.set(true);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/system/resume")
    ResponseEntity<Void> resume() {
        pause.set(false);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/system")
    Status status() {
        Jobs jobs = jdbc.sql("""
                        SELECT count(*) AS total,
                               count(*) FILTER (WHERE next_due_at <= now() AND (lease_expires_at IS NULL OR lease_expires_at < now())) AS due,
                               count(*) FILTER (WHERE lease_expires_at > now()) AS claimed
                        FROM job""")
                .query((rs, n) -> new Jobs(rs.getLong("total"), rs.getLong("due"), rs.getLong("claimed"))).single();
        List<Holder> holders = jdbc.sql("""
                        SELECT claimed_by, count(*) AS n FROM job
                        WHERE lease_expires_at > now() GROUP BY claimed_by ORDER BY claimed_by""")
                .query((rs, n) -> new Holder(rs.getString("claimed_by"), rs.getLong("n"))).list();
        List<Site> sites = jdbc.sql("""
                        SELECT s.host, count(t.id) AS targets, s.breaker, s.consecutive_failures, s.open_until,
                               CASE WHEN s.next_allowed_at > now() THEN s.next_allowed_at END AS next_allowed_at
                        FROM source s LEFT JOIN target t ON t.host = s.host
                        GROUP BY s.host HAVING count(t.id) > 0
                        ORDER BY (s.breaker <> 'CLOSED') DESC, (s.next_allowed_at > now()) DESC, s.host""")
                .query((rs, n) -> new Site(rs.getString("host"), rs.getLong("targets"), rs.getString("breaker"),
                        rs.getInt("consecutive_failures"), instant(rs.getTimestamp("open_until")),
                        instant(rs.getTimestamp("next_allowed_at"))))
                .list();
        Outbox outbox = jdbc.sql("""
                        SELECT count(*) FILTER (WHERE sent_at IS NULL AND failed_at IS NULL) AS pending,
                               count(*) FILTER (WHERE failed_at IS NOT NULL) AS failed,
                               count(*) FILTER (WHERE sent_at > now() - interval '1 day' AND sent_to IS DISTINCT FROM 'log') AS sent
                        FROM outbox""")
                .query((rs, n) -> new Outbox(rs.getLong("pending"), rs.getLong("failed"), rs.getLong("sent"))).single();
        return new Status(instanceId, pause.isPaused(), jobs, holders, sites, outbox, notifier.place());
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
