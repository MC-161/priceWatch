package dev.pricewatch.alert;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.price.Money;
import dev.pricewatch.target.Target;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Decides whether a successful price fires an alert, and if so writes the alert to the outbox.
 * Never sends anything: that's {@link AlertDispatcher}, after this transaction has committed.
 */
@Service
public class AlertService {

    private record StateRow(AlertRule.State state, long crossingNo) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final BigDecimal band;

    public AlertService(JdbcClient jdbc, ObjectMapper json, PriceWatchProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.band = props.alert().rearmBand();
    }

    /**
     * Must run inside the caller's transaction (the fenced {@code complete}), so the poll, the
     * new state and the outbox row commit together or not at all. MANDATORY makes calling it
     * outside one an error instead of a silent loss of that guarantee.
     *
     * @return true if an alert was written to the outbox
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean onPrice(Target target, Money price) {
        // Row lock: two completes for one target can't both read ARMED and both fire. Fencing
        // already makes that near-impossible; this makes it impossible.
        jdbc.sql("INSERT INTO alert_state (target_id) VALUES (:id) ON CONFLICT DO NOTHING")
                .param("id", target.id()).update();
        StateRow row = jdbc.sql("SELECT state, crossing_no FROM alert_state WHERE target_id = :id FOR UPDATE")
                .param("id", target.id())
                .query((rs, n) -> new StateRow(AlertRule.State.valueOf(rs.getString("state")), rs.getLong("crossing_no")))
                .single();

        AlertRule.Decision d = AlertRule.evaluate(row.state(), price.amount(), target.threshold().amount(), band);
        long next = d.fire() ? row.crossingNo() + 1 : row.crossingNo();
        jdbc.sql("UPDATE alert_state SET state = :state, crossing_no = :n WHERE target_id = :id")
                .param("state", d.next().name()).param("n", next).param("id", target.id()).update();

        if (d.fire()) {
            jdbc.sql("""
                            INSERT INTO outbox (target_id, crossing_no, payload)
                            VALUES (:id, :n, CAST(:payload AS jsonb))""")
                    .param("id", target.id()).param("n", next).param("payload", payload(target, price))
                    .update();
        }
        return d.fire();
    }

    private String payload(Target target, Money price) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("targetId", target.id());
        p.put("name", target.name() != null ? target.name() : target.host());
        p.put("url", target.url());
        p.put("price", price.toString());
        p.put("threshold", target.threshold().toString());
        try {
            return json.writeValueAsString(p);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
