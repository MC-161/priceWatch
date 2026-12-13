package dev.pricewatch.target;

import dev.pricewatch.price.Money;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TargetRepository {

    private final JdbcClient jdbc;

    public TargetRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Target insert(String name, String url, String selector, Money threshold, int intervalSeconds, String imageUrl,
            boolean manual) {
        return jdbc.sql("""
                        INSERT INTO target (name, url, host, selector, currency, threshold, interval_seconds, image_url, manual)
                        VALUES (:name, :url, :host, :selector, :currency, :threshold, :interval, :image, :manual)
                        RETURNING *
                        """)
                .param("name", name)
                .param("url", url)
                .param("host", Target.hostOf(url))
                .param("selector", selector)
                .param("currency", threshold.currency().getCurrencyCode())
                .param("threshold", threshold.amount())
                .param("interval", intervalSeconds)
                .param("image", imageUrl)
                .param("manual", manual)
                .query(TargetRepository::map)
                .single();
    }

    public Optional<Target> findById(long id) {
        return jdbc.sql("SELECT * FROM target WHERE id = :id").param("id", id).query(TargetRepository::map).optional();
    }

    /** Locks the row until the transaction ends, so an edit can't land between reading it and deciding. */
    public Optional<Target> findByIdForUpdate(long id) {
        return jdbc.sql("SELECT * FROM target WHERE id = :id FOR UPDATE").param("id", id).query(TargetRepository::map).optional();
    }

    public List<Target> findAll() {
        return jdbc.sql("SELECT * FROM target ORDER BY id").query(TargetRepository::map).list();
    }

    /** Fields left null are unchanged. A blank name clears it. */
    public void update(long id, String name, BigDecimal threshold, Integer intervalSeconds) {
        jdbc.sql("""
                        UPDATE target SET
                            name = CASE WHEN :setName THEN NULLIF(btrim(:name), '') ELSE name END,
                            threshold = COALESCE(:threshold, threshold),
                            interval_seconds = COALESCE(:interval, interval_seconds)
                        WHERE id = :id""")
                .param("setName", name != null)
                .param("name", name == null ? "" : name)
                .param("threshold", threshold)
                .param("interval", intervalSeconds)
                .param("id", id)
                .update();
    }

    /** Fills in the picture once; a picture someone already has is never replaced by a poll. */
    public void setImageIfMissing(long id, String imageUrl) {
        jdbc.sql("UPDATE target SET image_url = :url WHERE id = :id AND image_url IS NULL")
                .param("url", imageUrl).param("id", id).update();
    }

    /** Deletes the target with its job, history, alert state and outbox rows (ON DELETE CASCADE). */
    public boolean delete(long id) {
        return jdbc.sql("DELETE FROM target WHERE id = :id").param("id", id).update() > 0;
    }

    private static Target map(ResultSet rs, int row) throws SQLException {
        Currency currency = Currency.getInstance(rs.getString("currency"));
        BigDecimal threshold = rs.getBigDecimal("threshold");
        return new Target(
                rs.getLong("id"),
                rs.getString("url"),
                rs.getString("host"),
                rs.getString("name"),
                rs.getString("selector"),
                new Money(threshold, currency),
                rs.getInt("interval_seconds"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getString("image_url"),
                rs.getBoolean("manual"));
    }
}
