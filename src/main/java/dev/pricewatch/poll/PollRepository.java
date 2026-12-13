package dev.pricewatch.poll;

import dev.pricewatch.price.Money;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PollRepository {

    private static final String COLUMNS = "id, target_id, polled_at, status, price, http_status, error";

    private final JdbcClient jdbc;

    public PollRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public PollRecord insert(long targetId, PollOutcome outcome) {
        var stmt = jdbc.sql("""
                        INSERT INTO poll (target_id, status, price, http_status, error, raw_response)
                        VALUES (:targetId, :status, :price, :httpStatus, :error, :raw)
                        RETURNING %s
                        """.formatted(COLUMNS))
                .param("targetId", targetId)
                .param("raw", storable(outcome.rawResponse()));
        stmt = switch (outcome) {
            case PollOutcome.Success s -> stmt.param("status", "OK")
                    .param("price", s.price().amount())
                    .param("httpStatus", s.httpStatus())
                    .param("error", null);
            case PollOutcome.ParseFailure f -> stmt.param("status", "PARSE_ERROR")
                    .param("price", null)
                    .param("httpStatus", f.httpStatus())
                    .param("error", storable(f.reason()));
            case PollOutcome.FetchFailure f -> stmt.param("status", "FETCH_ERROR")
                    .param("price", null)
                    .param("httpStatus", f.httpStatus())
                    .param("error", storable(f.reason()));
        };
        return stmt.query(PollRepository::map).single();
    }

    /** Postgres text can't hold a NUL character, and one in a page used to lose the whole check. */
    private static String storable(String text) {
        return text == null ? null : text.replace('\0', '\uFFFD');
    }

    /** How many of this target's latest checks in a row couldn't load the page, counting at most {@code limit}. */
    public int fetchFailuresInARow(long targetId, int limit) {
        return (int) jdbc.sql("SELECT status FROM poll WHERE target_id = :id ORDER BY polled_at DESC, id DESC LIMIT :limit")
                .param("id", targetId).param("limit", limit).query(String.class).list().stream()
                .takeWhile("FETCH_ERROR"::equals).count();
    }

    public Optional<BigDecimal> lastPrice(long targetId) {
        return jdbc.sql("SELECT price FROM poll WHERE target_id = :id AND status = 'OK' ORDER BY polled_at DESC, id DESC LIMIT 1")
                .param("id", targetId).query(BigDecimal.class).optional();
    }

    /** A price the person entered. Nothing was fetched, so there's no HTTP status and no body. */
    public PollRecord insertEntered(long targetId, Money price) {
        return jdbc.sql("INSERT INTO poll (target_id, status, price) VALUES (:id, 'OK', :price) RETURNING " + COLUMNS)
                .param("id", targetId)
                .param("price", price.amount())
                .query(PollRepository::map)
                .single();
    }

    public List<PollRecord> history(long targetId, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM poll WHERE target_id = :id ORDER BY polled_at DESC, id DESC LIMIT :limit")
                .param("id", targetId)
                .param("limit", limit)
                .query(PollRepository::map)
                .list();
    }

    /** Polls from the last {@code days} days, oldest first, for the price chart. At most {@code limit}. */
    public List<PollRecord> recent(long targetId, int days, int limit) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT %s FROM poll
                            WHERE target_id = :id AND polled_at > now() - :days * interval '1 day'
                            ORDER BY polled_at DESC, id DESC LIMIT :limit) newest
                        ORDER BY polled_at, id""".formatted(COLUMNS))
                .param("id", targetId)
                .param("days", days)
                .param("limit", limit)
                .query(PollRepository::map)
                .list();
    }

    private static PollRecord map(ResultSet rs, int row) throws SQLException {
        return new PollRecord(
                rs.getLong("id"),
                rs.getLong("target_id"),
                rs.getTimestamp("polled_at").toInstant(),
                rs.getString("status"),
                rs.getBigDecimal("price"),
                rs.getObject("http_status", Integer.class),
                rs.getString("error"));
    }
}
