package dev.pricewatch.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.StubSite;
import dev.pricewatch.schedule.Scheduler;
import dev.pricewatch.source.RobotsPolicy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** The API the UI is built on, through HTTP, against real Postgres and a stub shop. */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pricewatch.scheduler.enabled=false")
@Import(PostgresTestConfig.class)
class ApiIT {

    static final String PRODUCT = """
            <html><head><title>Keychron K2</title>
            <script type="application/ld+json">{"@type":"Product","offers":{"price":"77.49","priceCurrency":"GBP"}}</script>
            </head><body>
              <span class="badge">£5 off</span>
              <p>RRP <del>£99.99</del></p>
              <span class="price">£77.49</span>
            </body></html>""";

    static final StubSite shop = new StubSite()
            .respond("/k2", 200, PRODUCT)
            .respond("/gone", 404, "not here")
            .respond("/forbidden", 403, "<h1>Access Denied</h1>");

    static final StubSite politeShop = new StubSite()
            .respond("/robots.txt", 200, "User-agent: *\nDisallow: /\n")
            .respond("/item", 200, PRODUCT);

    @Autowired
    TestRestTemplate rest;

    @Autowired
    Scheduler scheduler;

    @Autowired
    RobotsPolicy robots;

    @Autowired
    JdbcClient jdbc;

    @AfterAll
    static void stop() {
        shop.close();
        politeShop.close();
    }

    @BeforeEach
    void isolate() {
        // TestRestTemplate's default client can't send PATCH.
        rest.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day'").update();
        jdbc.sql("UPDATE source SET breaker = 'CLOSED', consecutive_failures = 0, open_until = NULL, next_allowed_at = now()").update();
        robots.forget();
    }

    // --- preview ---

    @Test
    void previewSuggestsTheRealPriceFirstAndFlagsTheOthers() {
        JsonNode p = preview(Map.of("url", shop.url("/k2"))).getBody();

        assertThat(p.get("title").asString()).isEqualTo("Keychron K2");
        assertThat(p.get("currency").asString()).isEqualTo("GBP");
        JsonNode first = p.get("candidates").get(0);
        assertThat(first.get("price").decimalValue()).isEqualByComparingTo("77.49");
        assertThat(first.get("matchesStructuredData").asBoolean()).isTrue();
        assertThat(p.get("candidates").findValues("looksLikeOldPrice")).anyMatch(JsonNode::asBoolean);
    }

    @Test
    void previewTestsATypedSelector() {
        JsonNode found = preview(Map.of("url", shop.url("/k2"), "selector", ".price")).getBody();
        assertThat(found.at("/selectorResult/price").decimalValue()).isEqualByComparingTo("77.49");

        JsonNode missing = preview(Map.of("url", shop.url("/k2"), "selector", ".nope")).getBody();
        assertThat(missing.at("/selectorResult/price").isNull()).isTrue();
        assertThat(missing.at("/selectorResult/message").asString()).contains("No price found");
    }

    @Test
    void previewExplainsPagesItCannotWatch() {
        ResponseEntity<JsonNode> gone = preview(Map.of("url", shop.url("/gone")));
        assertThat(gone.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(gone.getBody().get("detail").asString()).contains("doesn't exist");

        ResponseEntity<JsonNode> disallowed = preview(Map.of("url", politeShop.url("/item")));
        assertThat(disallowed.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(disallowed.getBody().get("detail").asString()).contains("robots.txt");
        assertThat(politeShop.hits("/item")).as("never fetched").isZero();
    }

    // --- targets ---

    @Test
    void theWatchlistShowsTheLatestPriceAndState() throws Exception {
        long id = create("Keychron K2", shop.url("/k2"), ".price", "80.00");
        pollNow(id);

        JsonNode view = rest.getForObject("/targets/{id}", JsonNode.class, id);
        assertThat(view.get("name").asString()).isEqualTo("Keychron K2");
        assertThat(view.get("lastPrice").decimalValue()).isEqualByComparingTo("77.49");
        assertThat(view.get("lastStatus").asString()).isEqualTo("OK");
        assertThat(view.get("alertState").asString()).isEqualTo("FIRED");
        assertThat(view.get("attention")).isEmpty();
        assertThat(rest.getForObject("/targets", JsonNode.class).findValues("id")).extracting(JsonNode::asLong).contains(id);
    }

    @Test
    void aFailingTargetSaysWhyItNeedsAttention() throws Exception {
        long id = create(null, shop.url("/k2"), ".not-there", "80.00");
        pollNow(id);

        JsonNode view = rest.getForObject("/targets/{id}", JsonNode.class, id);
        assertThat(view.get("lastStatus").asString()).isEqualTo("PARSE_ERROR");
        assertThat(view.get("attention").get(0).asString()).contains("no price");
        assertThat(view.get("name").isNull()).isTrue();
    }

    @Test
    void changingTheThresholdRearmsTheAlert() throws Exception {
        long id = create("K2", shop.url("/k2"), ".price", "80.00");
        pollNow(id);
        assertThat(rest.getForObject("/targets/{id}", JsonNode.class, id).get("alertState").asString()).isEqualTo("FIRED");

        JsonNode updated = rest.exchange("/targets/{id}", HttpMethod.PATCH,
                new HttpEntity<>(Map.of("threshold", new BigDecimal("70.00"), "name", "Keyboard")), JsonNode.class, id).getBody();

        assertThat(updated.get("threshold").decimalValue()).isEqualByComparingTo("70.00");
        assertThat(updated.get("name").asString()).isEqualTo("Keyboard");
        assertThat(updated.get("alertState").asString()).isEqualTo("ARMED");
    }

    @Test
    void deletingRemovesTheTargetAndEverythingAboutIt() throws Exception {
        long id = create("K2", shop.url("/k2"), ".price", "80.00");
        pollNow(id);

        assertThat(rest.exchange("/targets/{id}", HttpMethod.DELETE, null, Void.class, id).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(rest.getForEntity("/targets/{id}", JsonNode.class, id).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        for (String table : new String[] {"job", "poll", "alert_state", "outbox"}) {
            assertThat(jdbc.sql("SELECT count(*) FROM " + table + " WHERE target_id = :id").param("id", id)
                    .query(Long.class).single()).as(table).isZero();
        }
    }

    @Test
    void validationErrorsComeBackPerField() {
        Map<String, Object> body = new HashMap<>(target("x", shop.url("/k2"), ".price", "0"));
        ResponseEntity<JsonNode> res = rest.postForEntity("/targets", body, JsonNode.class);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(res.getBody().at("/errors/threshold").asString()).isEqualTo("The alert price must be more than zero");

        body.remove("intervalSeconds");
        assertThat(rest.postForEntity("/targets", body, JsonNode.class).getBody().at("/errors/intervalSeconds").asString())
                .isEqualTo("Check at most once a minute");
    }

    @Test
    void theChartHistoryIsOldestFirst() throws Exception {
        long id = create("K2", shop.url("/k2"), ".price", "80.00");
        pollNow(id);
        pollNow(id);

        JsonNode history = rest.getForObject("/targets/{id}/history?days=30", JsonNode.class, id);
        assertThat(history).hasSize(2);
        assertThat(history.get(0).get("id").asLong()).isLessThan(history.get(1).get("id").asLong());
    }

    // --- alerts and status ---

    @Test
    void aFailedAlertCanBeRetriedAndOnlyThen() throws Exception {
        long id = create("K2", shop.url("/k2"), ".price", "80.00");
        pollNow(id);
        JsonNode alert = rest.getForObject("/targets/{id}/alerts", JsonNode.class, id).get(0);
        assertThat(alert.get("status").asString()).isEqualTo("PENDING");
        assertThat(alert.get("price").decimalValue()).isEqualByComparingTo("77.49");
        String alertId = alert.get("id").asString();

        assertThat(rest.postForEntity("/alerts/{id}/retry", null, JsonNode.class, alertId).getStatusCode())
                .as("not failed: nothing to retry").isEqualTo(HttpStatus.CONFLICT);

        jdbc.sql("UPDATE outbox SET failed_at = now(), attempts = 10 WHERE target_id = :id").param("id", id).update();
        assertThat(rest.getForObject("/targets/{id}", JsonNode.class, id).get("failedAlerts").asInt()).isEqualTo(1);
        assertThat(rest.postForEntity("/alerts/{id}/retry", null, Void.class, alertId).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(rest.getForObject("/targets/{id}/alerts", JsonNode.class, id).get(0).get("status").asString()).isEqualTo("PENDING");
    }

    @Test
    void statusShowsJobsSitesAndTheOutbox() throws Exception {
        create("K2", shop.url("/k2"), ".price", "80.00");

        JsonNode status = rest.getForObject("/system", JsonNode.class);
        assertThat(status.get("thisInstance").asString()).isNotBlank();
        assertThat(status.at("/jobs/total").asLong()).isPositive();
        assertThat(status.get("sites").findValues("host")).extracting(JsonNode::asText).contains("127.0.0.1");
        assertThat(status.has("outbox")).isTrue();
    }

    // --- pages ---

    @Test
    void everyPageHasItsOwnAddress() {
        for (String path : new String[] {"/", "/add", "/watch/1", "/status"}) {
            ResponseEntity<String> page = rest.getForEntity(path, String.class);
            assertThat(page.getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
            assertThat(page.getBody()).as(path).contains("<!doctype html>");
        }
    }

    // --- helpers ---

    // --- shops that refuse automated requests ---

    @Test
    void aBlockedShopIsOfferedByHandButAMissingPageIsNot() {
        ResponseEntity<JsonNode> blocked = preview(Map.of("url", shop.url("/forbidden")));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(blocked.getBody().path("manual").asBoolean()).isTrue();
        assertThat(preview(Map.of("url", politeShop.url("/item"))).getBody().path("manual").asBoolean()).isTrue();
        assertThat(preview(Map.of("url", shop.url("/gone"))).getBody().has("manual")).isFalse();
    }

    @Test
    void pricesEnteredByHandMakeHistoryAndAlertOnceWithoutFetchingAnything() {
        Map<String, Object> body = Map.of("name", "Lego set", "url", shop.url("/forbidden"), "price", "60.00",
                "threshold", "50.00", "currency", "GBP", "intervalSeconds", 86400);
        ResponseEntity<JsonNode> created = rest.postForEntity("/targets/manual", body, JsonNode.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long id = created.getBody().path("id").asLong();

        assertThat(jdbc.sql("SELECT count(*) FROM job WHERE target_id = :id").param("id", id).query(Long.class).single()).isZero();
        assertThat(outbox(id)).isZero();

        assertThat(enter(id, "49.00").getStatusCode()).isEqualTo(HttpStatus.OK);
        enter(id, "48.00"); // still below: the same crossing, so no second alert
        assertThat(outbox(id)).isEqualTo(1);

        JsonNode view = rest.getForObject("/targets/" + id, JsonNode.class);
        assertThat(view.path("manual").asBoolean()).isTrue();
        assertThat(view.path("lastPrice").decimalValue()).isEqualByComparingTo("48.00");
        assertThat(view.path("recentPrices")).hasSize(3);
        assertThat(view.path("attention")).isEmpty();

        jdbc.sql("UPDATE poll SET polled_at = polled_at - interval '2 days' WHERE target_id = :id").param("id", id).update();
        assertThat(rest.getForObject("/targets/" + id, JsonNode.class).path("attention").path(0).asString())
                .contains("look up the price again");

        assertThat(enter(id, "0").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.postForEntity("/targets/" + id + "/poll", null, JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    /** Found in review: "Check now" answered as if it worked while checks were paused. */
    @Test
    void checkNowSaysSoWhenChecksArePaused() {
        long id = create("Paused", shop.url("/k2"), ".price", "50");
        rest.postForEntity("/system/pause", null, Void.class);
        try {
            ResponseEntity<JsonNode> res = rest.postForEntity("/targets/" + id + "/poll", null, JsonNode.class);
            assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(res.getBody().path("detail").asString()).contains("paused");
            assertThat(rest.getForObject("/system", JsonNode.class).path("paused").asBoolean()).isTrue();
        } finally {
            rest.postForEntity("/system/resume", null, Void.class);
        }
        assertThat(rest.postForEntity("/targets/" + id + "/poll", null, Void.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(rest.getForObject("/system", JsonNode.class).path("alertsGoTo").asString()).isNotBlank();
    }

    @Test
    void theSetupGuideKnowsWhatIsDone() {
        assertThat(rest.getForEntity("/setup", String.class).getBody()).contains("Set up Price Watch");
        JsonNode before = rest.getForObject("/system/setup", JsonNode.class);
        assertThat(before.path("finished").asBoolean()).isFalse();
        assertThat(before.path("phone").asBoolean()).isFalse();
        create("Setup", shop.url("/k2"), ".price", "50");
        rest.postForEntity("/system/setup/finish", null, Void.class);
        JsonNode after = rest.getForObject("/system/setup", JsonNode.class);
        assertThat(after.path("products").asLong()).isEqualTo(before.path("products").asLong() + 1);
        assertThat(after.path("finished").asBoolean()).isTrue();
    }

    @Test
    void aPriceCannotBeEnteredForAProductPriceWatchChecksItself() {
        long id = rest.postForEntity("/targets", Map.of("url", shop.url("/k2"), "selector", ".price", "threshold", "50",
                "currency", "GBP", "intervalSeconds", 900), JsonNode.class).getBody().path("id").asLong();
        assertThat(enter(id, "1.00").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(enter(999_999, "1.00").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private ResponseEntity<JsonNode> enter(long id, String price) {
        return rest.postForEntity("/targets/" + id + "/price", Map.of("price", price), JsonNode.class);
    }

    private long outbox(long id) {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE target_id = :id").param("id", id).query(Long.class).single();
    }

    private ResponseEntity<JsonNode> preview(Map<String, String> body) {
        return rest.postForEntity("/targets/preview", body, JsonNode.class);
    }

    private long create(String name, String url, String selector, String threshold) {
        ResponseEntity<JsonNode> res = rest.postForEntity("/targets", target(name, url, selector, threshold), JsonNode.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long id = res.getBody().get("id").asLong();
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day' WHERE target_id = :id").param("id", id).update();
        return id;
    }

    private static Map<String, Object> target(String name, String url, String selector, String threshold) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("url", url);
        body.put("selector", selector);
        body.put("threshold", new BigDecimal(threshold));
        body.put("currency", "GBP");
        body.put("intervalSeconds", 900);
        return body;
    }

    private void pollNow(long id) throws InterruptedException {
        rest.postForEntity("/targets/{id}/poll", null, Void.class, id);
        assertThat(scheduler.tick()).isEqualTo(1);
        assertThat(scheduler.awaitIdle(Duration.ofSeconds(30))).isTrue();
    }
}
