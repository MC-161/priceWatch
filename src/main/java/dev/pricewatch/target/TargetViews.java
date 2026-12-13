package dev.pricewatch.target;

import dev.pricewatch.price.BigChange;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The watchlist's read model: each target with its latest price, last poll, alert state and the
 * health of its site, in one query. Read-only, so it can join across every table freely without
 * owning any of them.
 */
@Repository
public class TargetViews {

    /**
     * @param lastPrice the latest successful price, which may be older than the last poll
     * @param polling a poll is in flight right now (a live claim)
     * @param attention why this row needs a look, worded for a person; empty when all is well
     * @param manual the person enters the prices; intervalSeconds is how often to remind them
     * @param recentPrices the last {@value #RECENT} successful prices, oldest first, for a sparkline
     */
    public record TargetView(long id, String name, String url, String host, String imageUrl, String selector, String currency,
                             BigDecimal threshold, int intervalSeconds, Instant createdAt,
                             String alertState, BigDecimal lastPrice, Instant lastPriceAt,
                             Instant lastPolledAt, String lastStatus, String lastError, Integer lastHttpStatus,
                             Instant nextDueAt, boolean polling, String sourceBreaker, int sourceFailures,
                             Instant sourceNextAllowedAt, Instant sourceOpenUntil, int failedAlerts,
                             List<String> attention, List<BigDecimal> recentPrices,
                             boolean manual) {
    }

    static final int RECENT = 30;

    private static final String SELECT = """
            SELECT t.id, t.name, t.url, t.host, t.image_url, t.selector, t.currency, t.threshold, t.interval_seconds, t.created_at, t.manual,
                   COALESCE(a.state, 'ARMED') AS alert_state,
                   ok.price AS last_price, ok.polled_at AS last_price_at,
                   lp.polled_at AS last_polled_at, lp.status AS last_status, lp.error AS last_error,
                   lp.http_status AS last_http_status,
                   j.next_due_at, (j.lease_expires_at IS NOT NULL AND j.lease_expires_at > now()) AS polling,
                   COALESCE(s.breaker, 'CLOSED') AS breaker, COALESCE(s.consecutive_failures, 0) AS failures,
                   CASE WHEN s.next_allowed_at > now() THEN s.next_allowed_at END AS next_allowed_at,
                   s.open_until,
                   (SELECT count(*) FROM outbox o WHERE o.target_id = t.id AND o.failed_at IS NOT NULL) AS failed_alerts,
                   rp.prices AS recent_prices
            FROM target t
            LEFT JOIN job j ON j.target_id = t.id
            LEFT JOIN alert_state a ON a.target_id = t.id
            LEFT JOIN source s ON s.host = t.host
            LEFT JOIN LATERAL (
                SELECT polled_at, status, error, http_status FROM poll
                WHERE target_id = t.id ORDER BY polled_at DESC, id DESC LIMIT 1) lp ON true
            LEFT JOIN LATERAL (
                SELECT price, polled_at FROM poll
                WHERE target_id = t.id AND status = 'OK' ORDER BY polled_at DESC, id DESC LIMIT 1) ok ON true
            LEFT JOIN LATERAL (
                SELECT array_agg(r.price ORDER BY r.polled_at, r.id) AS prices FROM (
                    SELECT price, polled_at, id FROM poll
                    WHERE target_id = t.id AND status = 'OK' ORDER BY polled_at DESC, id DESC LIMIT %d) r) rp ON true
            """.formatted(RECENT);

    private final JdbcClient jdbc;

    public TargetViews(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<TargetView> all() {
        return jdbc.sql(SELECT + " ORDER BY t.id").query(TargetViews::map).list();
    }

    public Optional<TargetView> one(long id) {
        return jdbc.sql(SELECT + " WHERE t.id = :id").param("id", id).query(TargetViews::map).optional();
    }

    private static TargetView map(ResultSet rs, int row) throws SQLException {
        String lastStatus = rs.getString("last_status");
        String lastError = rs.getString("last_error");
        String breaker = rs.getString("breaker");
        Instant nextAllowed = instant(rs, "next_allowed_at");
        Instant openUntil = instant(rs, "open_until");
        int failedAlerts = rs.getInt("failed_alerts");

        List<String> attention = new ArrayList<>();
        boolean manual = rs.getBoolean("manual");
        Instant lastPriceAt = instant(rs, "last_price_at");
        if (manual && lastPriceAt != null
                && lastPriceAt.plusSeconds(rs.getInt("interval_seconds")).isBefore(Instant.now())) {
            attention.add("Time to look up the price again");
        }
        List<BigDecimal> recent = prices(rs);
        if (!manual && "OK".equals(lastStatus) && recent.size() > 1
                && BigChange.between(recent.get(recent.size() - 2), recent.getLast())) {
            attention.add("The price changed a lot, so it's being checked again before any alert");
        }
        if (lastStatus != null && !lastStatus.equals("OK")) {
            attention.add(switch (lastStatus) {
                case "PARSE_ERROR" -> "Last poll found no price: the page may have changed";
                default -> lastError != null && lastError.contains("robot check")
                        ? "The shop showed a robot check instead of the page, so checks are paused for a while"
                        : "Last poll couldn't load the page" + (lastError == null ? "" : ": " + lastError);
            });
        }
        if (manual) {
            // Nothing is fetched, so the health of the site doesn't matter here.
        } else if (!"CLOSED".equals(breaker)) {
            // No times in these sentences: the UI formats sourceOpenUntil and sourceNextAllowedAt
            // in the reader's own time zone.
            attention.add("This site keeps failing, so checks are paused for a while");
        } else if (nextAllowed != null) {
            Integer status = rs.getObject("last_http_status", Integer.class);
            attention.add(status != null && status == 429
                    ? "This site asked for fewer requests, so checks are slowed down for a while"
                    : "This site isn't answering properly, so it's being tried again in a while");
        }
        if (failedAlerts > 0) {
            attention.add(failedAlerts == 1 ? "An alert couldn't be sent" : failedAlerts + " alerts couldn't be sent");
        }

        return new TargetView(rs.getLong("id"), rs.getString("name"), rs.getString("url"), rs.getString("host"),
                rs.getString("image_url"), rs.getString("selector"), rs.getString("currency").strip(), rs.getBigDecimal("threshold"),
                rs.getInt("interval_seconds"), instant(rs, "created_at"), rs.getString("alert_state"),
                rs.getBigDecimal("last_price"), lastPriceAt, instant(rs, "last_polled_at"),
                lastStatus, lastError, rs.getObject("last_http_status", Integer.class), instant(rs, "next_due_at"),
                rs.getBoolean("polling"), breaker, rs.getInt("failures"), nextAllowed, openUntil, failedAlerts,
                List.copyOf(attention), recent, manual);
    }

    private static List<BigDecimal> prices(ResultSet rs) throws SQLException {
        java.sql.Array array = rs.getArray("recent_prices");
        if (array == null) {
            return List.of();
        }
        try {
            return List.of((BigDecimal[]) array.getArray());
        } finally {
            array.free();
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }
}
