package dev.pricewatch.extension;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * The browser extension's way in, with a desktop launch token set, as in the desktop app. The
 * extension never has that token: only its own key, which must open its own endpoints and no others.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"pricewatch.scheduler.enabled=false", "pricewatch.desktop.token=" + ExtensionIT.LAUNCH_TOKEN})
@Import(PostgresTestConfig.class)
class ExtensionIT {

    static final String LAUNCH_TOKEN = "launch-token-for-extension-tests";
    static final String EXTENSION = "chrome-extension://abcdefghijklmnopabcdefghijklmnop";
    static final String URL = "https://example.com/product/7694402";

    @Autowired
    TestRestTemplate rest;

    @LocalServerPort
    int port;

    @Autowired
    ExtensionLinks links;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clean() {
        rest.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory()); // can send Origin
        jdbc.sql("DELETE FROM target").update();
        links.disconnectAll();
    }

    @AfterEach
    void realClock() {
        links.useClock(Clock.systemUTC());
    }

    @Test
    void aCodeFromTheAppConnectsABrowserOnce() {
        String code = newCode();

        ResponseEntity<JsonNode> connected = ext("/connect", null, Map.of("code", code.substring(0, 3) + " " + code.substring(3)));
        assertThat(connected.getStatusCode().value()).isEqualTo(200);
        String key = connected.getBody().get("token").asString();
        assertThat(ext("/lookup", key, Map.of("url", URL)).getStatusCode().value()).isEqualTo(200);

        assertThat(ext("/connect", null, Map.of("code", code)).getStatusCode().value()).as("second use").isEqualTo(403);
        assertThat(jdbc.sql("SELECT token_hash FROM extension_link").query(String.class).single()).isNotEqualTo(key);
    }

    @Test
    void codesCannotBeGuessedOrKept() {
        String code = newCode();
        String wrong = code.equals("0000000") ? "0000001" : "0000000";
        for (int i = 0; i < ExtensionLinks.MAX_WRONG; i++) {
            assertThat(ext("/connect", null, Map.of("code", wrong)).getStatusCode().value()).isEqualTo(403);
        }
        assertThat(ext("/connect", null, Map.of("code", code)).getStatusCode().value()).as("after too many wrong tries").isEqualTo(403);

        String late = newCode();
        links.useClock(Clock.offset(Clock.systemUTC(), ExtensionLinks.CODE_LASTS.plus(Duration.ofSeconds(1))));
        assertThat(ext("/connect", null, Map.of("code", late)).getStatusCode().value()).as("after five minutes").isEqualTo(403);
    }

    @Test
    void theKeyOpensOnlyTheExtensionsOwnEndpoints() {
        String key = connect();
        for (String path : new String[] {"/targets", "/extension", "/system", "/alerts"}) {
            assertThat(send(HttpMethod.GET, path, EXTENSION, key, null).getStatusCode().value()).as(path).isEqualTo(401);
        }
        assertThat(send(HttpMethod.POST, "/extension/code", EXTENSION, key, null).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(send(HttpMethod.POST, "/extension/api/../../targets/manual", EXTENSION, key, Map.of()).getStatusCode().is2xxSuccessful()).isFalse();
    }

    /** Found in review: any program waiting on the port first was handed the key. */
    @Test
    void theAppProvesItselfBeforeItIsSentTheKey() throws Exception {
        String key = connect();
        String nonce = "0123456789abcdef0123456789abcdef";
        JsonNode answer = ext("/hello", null, Map.of("nonce", nonce)).getBody();
        assertThat(answer.get("proofs").get(0).asString()).isEqualTo(proof(key, nonce, port));
        assertThat(proof(key, nonce, port + 1)).as("no use to a pretender on another port").isNotEqualTo(proof(key, nonce, port));
        assertThat(answer.toString()).doesNotContain(key);
        assertThat(ext("/hello", null, Map.of("nonce", "short")).getStatusCode().value()).isEqualTo(400);
    }

    /** The same sum as extension/api.js. */
    private static String proof(String key, String nonce, int port) throws Exception {
        var hex = java.util.HexFormat.of();
        String hash = hex.formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes()));
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(hash.getBytes(), "HmacSHA256"));
        return hex.formatHex(mac.doFinal((nonce + ":" + port).getBytes()));
    }

    @Test
    void aCodeNamesTheAppsOwnPort() {
        assertThat(ExtensionLinks.portDigit(47812)).contains(2);
        assertThat(ExtensionLinks.portDigit(8080)).contains(8);
        assertThat(links.newCode(2).code()).matches("2\\d{6}");
        HttpHeaders h = new HttpHeaders();
        h.set("X-PriceWatch-Token", LAUNCH_TOKEN);
        assertThat(rest.exchange("/extension/code", HttpMethod.POST, new HttpEntity<>(h), JsonNode.class).getStatusCode().value())
                .as("the extension couldn't find this port").isEqualTo(409);
    }

    @Test
    void webPagesAndUnconnectedBrowsersAreRefused() {
        String key = connect();
        assertThat(send(HttpMethod.POST, "/extension/api/lookup", "https://evil.example", key, Map.of("url", URL)).getStatusCode().value()).isEqualTo(403);
        assertThat(send(HttpMethod.POST, "/extension/api/lookup", null, key, Map.of("url", URL)).getStatusCode().value()).isEqualTo(403);
        assertThat(ext("/lookup", null, Map.of("url", URL)).getStatusCode().value()).isEqualTo(401);
        assertThat(ext("/lookup", "wrong", Map.of("url", URL)).getStatusCode().value()).isEqualTo(401);

        links.disconnectAll();
        assertThat(ext("/lookup", key, Map.of("url", URL)).getStatusCode().value()).as("after disconnecting").isEqualTo(401);
    }

    @Test
    void aVisitRecordsThePriceAndAlertsOnce() {
        String key = connect();
        ResponseEntity<JsonNode> added = ext("/products", key, product(URL + "?clickPR=plp:2:61", "59.99", "50"));
        assertThat(added.getStatusCode().value()).isEqualTo(201);
        long id = added.getBody().get("id").asLong();
        assertThat(jdbc.sql("SELECT url FROM target").query(String.class).single()).isEqualTo(URL);

        assertThat(ext("/products", key, product(URL, "59.99", "50")).getStatusCode().value()).as("same page again").isEqualTo(409);
        assertThat(ext("/price", key, seen(URL + "?clickSR=x", "59.99", false)).getBody().get("saved").asBoolean()).as("unchanged").isFalse();

        JsonNode drop = ext("/price", key, seen(URL, "45", false)).getBody();
        assertThat(drop.get("saved").asBoolean()).isTrue();
        assertThat(drop.at("/product/atYourPrice").asBoolean()).isTrue();
        ext("/price", key, seen(URL, "44", false));

        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE target_id = :t").param("t", id).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM job").query(Long.class).single()).as("nothing to fetch").isZero();
    }

    @Test
    void aDoubtfulPriceIsNotSavedByItself() {
        String key = connect();
        ext("/products", key, product(URL, "59.99", "50"));

        ResponseEntity<JsonNode> misread = ext("/price", key, seen(URL, "5.99", false));
        assertThat(misread.getStatusCode().value()).isEqualTo(409);
        assertThat(misread.getBody().get("confirm").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single()).isZero();
        assertThat(ext("/price", key, seen(URL, "5.99", true)).getStatusCode().value()).as("the person says it's right").isEqualTo(200);

        Map<String, Object> euros = seen(URL, "6", false);
        euros.put("currency", "EUR");
        assertThat(ext("/price", key, euros).getStatusCode().value()).isEqualTo(409);
    }

    private String connect() {
        return ext("/connect", null, Map.of("code", newCode())).getBody().get("token").asString();
    }

    /** Tests run on a random port, which the app's own endpoint refuses (see below), so ask the service. */
    private String newCode() {
        return links.newCode(0).code();
    }

    private static Map<String, Object> product(String url, String price, String threshold) {
        return new HashMap<>(Map.of("name", "Dash cam", "url", url, "price", price, "threshold", threshold,
                "currency", "GBP", "intervalSeconds", 86400));
    }

    private static Map<String, Object> seen(String url, String price, boolean confirmed) {
        return new HashMap<>(Map.of("url", url, "price", price, "currency", "GBP", "confirmed", confirmed));
    }

    private ResponseEntity<JsonNode> ext(String path, String key, Map<String, ?> body) {
        return send(HttpMethod.POST, "/extension/api" + path, EXTENSION, key, body);
    }

    private ResponseEntity<JsonNode> send(HttpMethod method, String path, String origin, String key, Map<String, ?> body) {
        HttpHeaders h = new HttpHeaders();
        if (origin != null) {
            h.setOrigin(origin);
        }
        if (key != null) {
            h.set(ExtensionApiController.HEADER, key);
        }
        return rest.exchange(path, method, new HttpEntity<>(body, h), JsonNode.class);
    }
}
