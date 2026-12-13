package dev.pricewatch.desktop;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.RawHttp;
import dev.pricewatch.alert.Alert;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The desktop profile, as the desktop app starts it: embedded PostgreSQL (no Docker), a launch
 * token, and the endpoints the shell uses. Migrations run against the embedded server too, so this
 * also proves the desktop app runs the same SQL as the server.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=desktop",
        "pricewatch.scheduler.enabled=false",
        "pricewatch.desktop.ready-proof=proof-of-this-launch",
        "pricewatch.desktop.token=" + DesktopIT.TOKEN})
class DesktopIT {

    static final String TOKEN = "test-launch-token-0123456789";

    @TempDir
    static Path data;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry r) {
        r.add("pricewatch.desktop.data-dir", () -> data.resolve("db").toString());
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    DesktopInbox inbox;

    @Test
    void theApiNeedsTheLaunchToken() {
        assertThat(rest.getForEntity("/targets", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/targets").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void theBackendProvesItselfBeforeTheAppSendsItsToken() {
        assertThat(rest.getForObject("/desktop/ready", String.class)).isEqualTo("proof-of-this-launch");
    }

    @Test
    void encodedAndParameterisedPathsStillNeedTheToken() throws Exception {
        // Found in review: the check used the raw path, Spring routes on the decoded one.
        for (String path : new String[] {"/%74argets", "/desktop;x/summary", "/targets;a=b", "//targets", "/system/../targets"}) {
            assertThat(RawHttp.send(port, "GET", path, Map.of()).status()).as(path).isIn(400, 401, 404);
            assertThat(RawHttp.send(port, "GET", path, Map.of()).status()).as(path).isNotEqualTo(200);
        }
        assertThat(RawHttp.send(port, "POST", "/%73ystem/pause", Map.of()).status()).isNotEqualTo(204);
        assertThat(RawHttp.send(port, "GET", "/js/common.js", Map.of()).status()).as("assets stay open").isEqualTo(200);
    }

    @Autowired
    io.zonky.test.db.postgres.embedded.EmbeddedPostgres pg;

    @Autowired
    javax.sql.DataSource dataSource;

    @Test
    void theDatabaseRefusesConnectionsWithoutItsPassword() throws Exception {
        // Found in review: the embedding library trusts every local connection by default.
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        java.sql.DriverManager.getConnection(pg.getJdbcUrl("postgres", "postgres")).close())
                .isInstanceOf(java.sql.SQLException.class)
                .hasMessageContaining("password");
        assertThat(data.resolve("db-password")).exists();
        assertThat(java.nio.file.Files.getPosixFilePermissions(data.resolve("db-password")))
                .containsExactlyInAnyOrder(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
    }

    @Test
    void theDatabaseIsCrashSafe() throws Exception {
        // Found in review: the embedding library turns fsync off, which can corrupt data on power loss.
        try (var c = dataSource.getConnection(); var st = c.createStatement()) {
            for (String setting : new String[] {"fsync", "synchronous_commit", "full_page_writes"}) {
                var rs = st.executeQuery("SHOW " + setting);
                rs.next();
                assertThat(rs.getString(1)).as(setting).isEqualTo("on");
            }
        }
    }

    @Test
    void pagesAndHealthStayOpen() {
        assertThat(rest.getForEntity("/", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @LocalServerPort
    int port;

    @Test
    void theSessionLinkSetsAStrictHttpOnlyCookie() throws Exception {
        assertThat(RawHttp.send(port, "GET", "/desktop/session?token=nope", Map.of()).status()).isEqualTo(401);

        RawHttp.Response right = RawHttp.send(port, "GET", "/desktop/session?token=" + TOKEN, Map.of());
        assertThat(right.status()).isEqualTo(302);
        assertThat(right.headers().get("set-cookie"))
                .contains("pw_session=" + TOKEN).contains("HttpOnly").contains("SameSite=Strict");
        assertThat(RawHttp.send(port, "GET", "/targets", Map.of("Cookie", "pw_session=" + TOKEN)).status()).isEqualTo(200);
    }

    @Test
    void theTraySummaryAndPauseWork() {
        assertThat(post("/system/pause").getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(get("/desktop/summary").getBody().get("paused").asBoolean()).isTrue();
        post("/system/resume");
        assertThat(get("/desktop/summary").getBody().get("paused").asBoolean()).isFalse();
    }

    @Test
    void anAlertIsDeliveredOnlyOnceTheDesktopAppConfirmsIt() throws Exception {
        Alert alert = new Alert(UUID.randomUUID(), 7, "Desk lamp", "http://example.com/lamp", "140 GBP", "150 GBP", 1);
        CompletableFuture<Void> sending = CompletableFuture.runAsync(() -> inbox.deliver(alert));

        List<Alert> waiting = inbox.await(java.time.Duration.ofSeconds(5));
        assertThat(waiting).extracting(Alert::id).containsExactly(alert.id());
        assertThat(sending).as("not delivered until confirmed").isNotDone();

        inbox.confirm(alert.id());
        sending.get(5, TimeUnit.SECONDS);
        assertThat(inbox.await(java.time.Duration.ofMillis(100))).isEmpty();
    }

    @Test
    void anUnconfirmedAlertFailsSoTheOutboxRetriesIt() throws Exception {
        Alert alert = new Alert(UUID.randomUUID(), 7, "Desk lamp", "http://example.com/lamp", "140 GBP", "150 GBP", 1);
        long began = System.nanoTime();
        try {
            inbox.deliver(alert);
            throw new AssertionError("should have failed");
        } catch (IllegalStateException expected) {
            assertThat(expected).hasMessageContaining("didn't confirm");
        }
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began)).isBetween(9L, 12L);
        assertThat(inbox.await(java.time.Duration.ofMillis(100))).as("dropped; the outbox retries it").isEmpty();
    }

    private ResponseEntity<JsonNode> get(String path) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(tokenHeader()), JsonNode.class);
    }

    private ResponseEntity<Void> post(String path) {
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(tokenHeader()), Void.class);
    }

    private static HttpHeaders tokenHeader() {
        HttpHeaders h = new HttpHeaders();
        h.set("X-PriceWatch-Token", TOKEN);
        return h;
    }
}
