package dev.pricewatch.schedule;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * "Pause checks": stored in the database, so it survives restarts and every instance sees it.
 * Read on every tick, once a second, which costs one primary-key lookup.
 *
 * <p>Pausing stops new claims. Checks already running finish, and alerts already decided are still
 * sent: pausing means "stop fetching pages", not "lose what was found".
 */
@Component
public class Pause {

    private static final String KEY = "checks_paused";

    private final JdbcClient jdbc;

    public Pause(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isPaused() {
        return jdbc.sql("SELECT value FROM app_setting WHERE key = :k").param("k", KEY)
                .query(String.class).optional().map(Boolean::parseBoolean).orElse(false);
    }

    public void set(boolean paused) {
        jdbc.sql("""
                        INSERT INTO app_setting (key, value) VALUES (:k, :v)
                        ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value""")
                .param("k", KEY).param("v", String.valueOf(paused)).update();
    }
}
