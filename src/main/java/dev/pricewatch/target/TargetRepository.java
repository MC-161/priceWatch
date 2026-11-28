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

    public Target insert(String url, String selector, Money threshold, int intervalSeconds) {
        return jdbc.sql("""
                        INSERT INTO target (url, host, selector, currency, threshold, interval_seconds)
                        VALUES (:url, :host, :selector, :currency, :threshold, :interval)
                        RETURNING *
                        """)
                .param("url", url)
                .param("host", Target.hostOf(url))
                .param("selector", selector)
                .param("currency", threshold.currency().getCurrencyCode())
                .param("threshold", threshold.amount())
                .param("interval", intervalSeconds)
                .query(TargetRepository::map)
                .single();
    }

    public Optional<Target> findById(long id) {
        return jdbc.sql("SELECT * FROM target WHERE id = :id").param("id", id).query(TargetRepository::map).optional();
    }

    public List<Target> findAll() {
        return jdbc.sql("SELECT * FROM target ORDER BY id").query(TargetRepository::map).list();
    }

    private static Target map(ResultSet rs, int row) throws SQLException {
        Currency currency = Currency.getInstance(rs.getString("currency"));
        BigDecimal threshold = rs.getBigDecimal("threshold");
        return new Target(
                rs.getLong("id"),
                rs.getString("url"),
                rs.getString("host"),
                rs.getString("selector"),
                new Money(threshold, currency),
                rs.getInt("interval_seconds"),
                rs.getTimestamp("created_at").toInstant());
    }
}
