package dev.pricewatch.alert;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.pricewatch.PostgresTestConfig;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/** Phone alerts from the Status page to an ntfy server, with no stand-in for the notifier. */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pricewatch.scheduler.enabled=false", "pricewatch.alert.ntfy.topic="})
@Import(PostgresTestConfig.class)
class PhoneAlertsIT {

    record Message(String path, String title, String sequenceId, String body) {
    }

    static final List<Message> received = new CopyOnWriteArrayList<>();
    static volatile int answer = 200;
    static final HttpServer ntfy = start();

    @DynamicPropertySource
    static void ntfyServer(DynamicPropertyRegistry registry) {
        registry.add("pricewatch.alert.ntfy.base-url", () -> "http://127.0.0.1:" + ntfy.getAddress().getPort());
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AlertDispatcher dispatcher;

    @Autowired
    JdbcClient jdbc;

    @AfterAll
    static void stop() {
        ntfy.stop(0);
    }

    @BeforeEach
    void off() {
        rest.delete("/alerts/phone");
        jdbc.sql("UPDATE outbox SET sent_at = now() WHERE sent_at IS NULL").update();
        received.clear();
        answer = 200;
    }

    @Test
    void anAlertReachesThePhoneAsSoonAsItIsTurnedOnAndStopsWhenItIsOff() {
        assertThat(system()).isEqualTo("log");
        assertThat(alert()).as("nobody to tell").isEqualTo("log");
        assertThat(received).isEmpty();

        String topic = turnOn().path("topic").asString();
        assertThat(system()).isEqualTo("phone");
        assertThat(alert()).isEqualTo("phone");
        assertThat(received).singleElement().satisfies(m -> {
            assertThat(m.path()).isEqualTo("/" + topic);
            assertThat(m.title()).isEqualTo("Test kettle: 40 GBP");
            assertThat(m.sequenceId()).isNotBlank();
            assertThat(m.body()).contains("at or below your 50 GBP");
        });

        rest.delete("/alerts/phone");
        assertThat(alert()).isEqualTo("log");
        assertThat(received).hasSize(1);
    }

    @Test
    void theTopicIsHardToGuessKeptWhileOnAndNewNextTime() {
        JsonNode first = turnOn();
        String topic = first.path("topic").asString();
        assertThat(topic).matches("pricewatch-[2-9a-km-np-z]{14}");
        assertThat(turnOn().path("topic").asString()).as("already on: the phone stays connected").isEqualTo(topic);
        assertThat(first.at("/androidQr/size").asInt()).isPositive();

        rest.delete("/alerts/phone");
        assertThat(phone().path("on").asBoolean()).isFalse();
        assertThat(phone().path("topic").isNull()).isTrue();
        assertThat(turnOn().path("topic").asString()).isNotEqualTo(topic);
    }

    @Test
    void aTestSaysWhetherItWasSent() {
        assertThat(test()).isEqualTo(HttpStatusCode.valueOf(409));
        turnOn();
        assertThat(test()).isEqualTo(HttpStatusCode.valueOf(204));
        assertThat(received).singleElement().satisfies(m -> assertThat(m.title()).isEqualTo("Price Watch is connected"));

        answer = 429;
        var refused = rest.postForEntity("/alerts/phone/test", null, JsonNode.class);
        assertThat(refused.getStatusCode().value()).isEqualTo(502);
        assertThat(refused.getBody().path("detail").asString()).contains("too many messages");
    }

    @Test
    void thePhoneCountsAsConnectedOnlyOnceATestHasArrived() {
        rest.postForEntity("/alerts/phone/confirm", null, Void.class);
        assertThat(connected()).as("off").isFalse();
        turnOn();
        assertThat(connected()).as("a topic nobody has subscribed to").isFalse();
        rest.postForEntity("/alerts/phone/confirm", null, Void.class);
        assertThat(connected()).isTrue();

        rest.delete("/alerts/phone");
        turnOn();
        assertThat(connected()).as("a new topic, so the phone has to connect again").isFalse();
    }

    private boolean connected() {
        boolean connected = phone().path("connected").asBoolean();
        assertThat(rest.getForObject("/system/setup", JsonNode.class).path("phone").asBoolean()).isEqualTo(connected);
        return connected;
    }

    private JsonNode turnOn() {
        return rest.postForObject("/alerts/phone", null, JsonNode.class);
    }

    private JsonNode phone() {
        return rest.getForObject("/alerts/phone", JsonNode.class);
    }

    private HttpStatusCode test() {
        return rest.exchange("/alerts/phone/test", HttpMethod.POST, null, String.class).getStatusCode();
    }

    private String system() {
        return rest.getForObject("/system", JsonNode.class).path("alertsGoTo").asString();
    }

    /** A product already at its price, through the real alert path. @return where the alert went */
    private String alert() {
        long id = rest.postForObject("/targets/manual", Map.of("url", "http://93.184.215.14/kettle", "name", "Test kettle", "price", "40",
                "threshold", "50", "currency", "GBP", "intervalSeconds", 86400), JsonNode.class).path("id").asLong();
        dispatcher.dispatch(); // or the app's own dispatcher got there first
        for (int i = 0; i < 50; i++) {
            var sentTo = jdbc.sql("SELECT sent_to FROM outbox WHERE target_id = :id AND sent_at IS NOT NULL").param("id", id)
                    .query(String.class).optional();
            if (sentTo.isPresent()) {
                return sentTo.get();
            }
            sleep();
        }
        throw new AssertionError("the alert was never sent");
    }

    private static void sleep() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                received.add(new Message(ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("X-Title"),
                        ex.getRequestHeaders().getFirst("X-Sequence-ID"), body));
                ex.sendResponseHeaders(answer, -1);
                ex.close();
            });
            server.start();
            return server;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
