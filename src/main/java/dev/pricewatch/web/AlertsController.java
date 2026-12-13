package dev.pricewatch.web;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The outbox, as people see it: alerts per target, and a manual retry for ones that gave up. */
@RestController
class AlertsController {

    /**
     * @param sentTo where a SENT alert went; "log" means nobody was told
     * @param status SENT, PENDING (queued or retrying) or FAILED (gave up; can be retried) */
    record AlertView(UUID id, long targetId, long crossingNo, BigDecimal price, String status, int attempts,
                     Instant createdAt, Instant sentAt, String sentTo, Instant failedAt, String lastError) {
    }

    private final JdbcClient jdbc;

    AlertsController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/targets/{id}/alerts")
    List<AlertView> forTarget(@PathVariable long id) {
        return jdbc.sql("""
                        SELECT id, target_id, crossing_no, payload ->> 'price' AS price, attempts,
                               created_at, sent_at, sent_to, failed_at, last_error
                        FROM outbox WHERE target_id = :id ORDER BY created_at DESC LIMIT 100""")
                .param("id", id)
                .query((rs, n) -> new AlertView(
                        rs.getObject("id", UUID.class), rs.getLong("target_id"), rs.getLong("crossing_no"),
                        amount(rs.getString("price")),
                        rs.getTimestamp("sent_at") != null ? "SENT" : rs.getTimestamp("failed_at") != null ? "FAILED" : "PENDING",
                        rs.getInt("attempts"), instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("sent_at")), rs.getString("sent_to"),
                        instant(rs.getTimestamp("failed_at")), rs.getString("last_error")))
                .list();
    }

    /**
     * Try a given-up alert again, now. Attempts start over, so it gets the full set of retries.
     * Only a FAILED alert can be retried: a pending one is already being retried, and a sent one
     * must not be sent twice.
     */
    @PostMapping("/alerts/{id}/retry")
    ResponseEntity<Void> retry(@PathVariable UUID id) {
        int changed = jdbc.sql("""
                        UPDATE outbox SET failed_at = NULL, attempts = 0, next_attempt_at = now()
                        WHERE id = :id AND failed_at IS NOT NULL""")
                .param("id", id).update();
        if (changed == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only an alert that failed to send can be retried.");
        }
        return ResponseEntity.accepted().build();
    }

    /** The payload stores Money's display form, "77.49 GBP". */
    private static BigDecimal amount(String display) {
        if (display == null) {
            return null;
        }
        try {
            return new BigDecimal(display.split(" ")[0]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
