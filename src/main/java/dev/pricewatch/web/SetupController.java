package dev.pricewatch.web;

import dev.pricewatch.alert.PhoneAlerts;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** How far the setup guide has got. Worked out from what's really connected, not from which pages were seen. */
@RestController
class SetupController {

    private static final String KEY = "setup_finished";

    /** @param finished finished or skipped, so the app stops offering it */
    record Setup(boolean finished, boolean phone, long browsers, long products) {
    }

    private final JdbcClient jdbc;
    private final PhoneAlerts phone;

    SetupController(JdbcClient jdbc, PhoneAlerts phone) {
        this.jdbc = jdbc;
        this.phone = phone;
    }

    @GetMapping("/system/setup")
    Setup setup() {
        return new Setup(count("app_setting WHERE key = '" + KEY + "'") > 0,
                phone.isConnected(), count("extension_link"), count("target"));
    }

    @PostMapping("/system/setup/finish")
    ResponseEntity<Void> finish() {
        jdbc.sql("INSERT INTO app_setting (key, value) VALUES (:k, 'true') ON CONFLICT (key) DO NOTHING").param("k", KEY).update();
        return ResponseEntity.noContent().build();
    }

    private long count(String from) {
        return jdbc.sql("SELECT count(*) FROM " + from).query(Long.class).single();
    }
}
