package dev.pricewatch.alert;

import dev.pricewatch.PriceWatchProperties;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Whether alerts go to a phone, and the ntfy topic they go to.
 *
 * <p>A topic has no password: anyone who knows its name can read it and post to it. So the app makes
 * the name itself, with 70 random bits, rather than asking for one. It's kept in the database, so it
 * survives restarts and every instance uses the same one. {@code NTFY_TOPIC}, if set, wins.
 */
@Component
public class PhoneAlerts {

    private static final String KEY = "ntfy_topic";
    /** The topic a test is known to have arrived on. */
    private static final String CONFIRMED = "ntfy_confirmed";
    /** No 0, 1, l or o: on an iPhone the name may be typed by hand. 32 characters, so 5 bits each. */
    private static final String LETTERS = "23456789abcdefghijkmnpqrstuvwxyz";
    private static final int RANDOM_LETTERS = 14;

    private final JdbcClient jdbc;
    private final RestClient http;
    private final URI server;
    private final String fixedTopic;
    private final SecureRandom random = new SecureRandom();

    PhoneAlerts(JdbcClient jdbc, RestClient.Builder builder, PriceWatchProperties props) {
        var ntfy = props.alert().ntfy();
        this.jdbc = jdbc;
        this.http = NtfyNotifier.client(builder, ntfy.baseUrl());
        this.server = URI.create(ntfy.baseUrl());
        this.fixedTopic = ntfy.topic() == null || ntfy.topic().isBlank() ? null : ntfy.topic().strip();
    }

    /** Set by {@code NTFY_TOPIC}, so it can't be changed in the app. */
    boolean isFixed() {
        return fixedTopic != null;
    }

    /** Whether a phone is known to receive them. Having a topic isn't enough: nothing may be subscribed to it. */
    public boolean isConnected() {
        return isFixed() || jdbc.sql("""
                SELECT count(*) FROM app_setting t JOIN app_setting c ON c.value = t.value
                WHERE t.key = :topic AND c.key = :confirmed""")
                .param("topic", KEY).param("confirmed", CONFIRMED).query(Long.class).single() > 0;
    }

    /** The person says a test arrived. ntfy can't tell us: it accepts messages nobody is subscribed to. */
    void confirm() {
        jdbc.sql("""
                INSERT INTO app_setting (key, value) SELECT :confirmed, value FROM app_setting WHERE key = :topic
                ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value""")
                .param("topic", KEY).param("confirmed", CONFIRMED).update();
    }

    Optional<String> topic() {
        return fixedTopic != null ? Optional.of(fixedTopic)
                : jdbc.sql("SELECT value FROM app_setting WHERE key = :k").param("k", KEY).query(String.class).optional();
    }

    Optional<NtfyNotifier> notifier() {
        return topic().map(t -> new NtfyNotifier(http, t));
    }

    /** Does nothing if they're already on: the phone is subscribed to the topic there is. */
    void turnOn() {
        if (fixedTopic != null) {
            return;
        }
        StringBuilder name = new StringBuilder("pricewatch-");
        for (int i = 0; i < RANDOM_LETTERS; i++) {
            name.append(LETTERS.charAt(random.nextInt(LETTERS.length())));
        }
        jdbc.sql("INSERT INTO app_setting (key, value) VALUES (:k, :v) ON CONFLICT (key) DO NOTHING")
                .param("k", KEY).param("v", name.toString()).update();
    }

    /** Forgets the topic. Turning them on again makes a new one, which is also what to do if the name gets out. */
    void turnOff() {
        jdbc.sql("DELETE FROM app_setting WHERE key IN (:topic, :confirmed)")
                .param("topic", KEY).param("confirmed", CONFIRMED).update();
    }

    String server() {
        return server.getAuthority();
    }

    /** Opens the ntfy app on that topic and subscribes to it. Android only: the iPhone app has no such link. */
    String androidLink(String topic) {
        return "ntfy://" + server.getAuthority() + "/" + topic + "?display=Price+Watch"
                + ("http".equals(server.getScheme()) ? "&secure=false" : "");
    }
}
