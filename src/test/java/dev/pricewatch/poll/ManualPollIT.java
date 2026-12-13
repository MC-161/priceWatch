package dev.pricewatch.poll;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.StubSite;
import dev.pricewatch.schedule.Scheduler;
import dev.pricewatch.target.Target;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * M0 verify, through the API: one target polled on request, stored, history readable; a broken
 * selector is an error, not zero.
 *
 * <p>Since M2 a manual poll doesn't poll in the request. It makes the job due and returns 202;
 * the scheduler claims it like any other job, so it can't run alongside a scheduled poll.
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pricewatch.scheduler.enabled=false") // these tests count polls exactly
@Import(PostgresTestConfig.class)
class ManualPollIT {

    static final StubSite site = new StubSite()
            .respond("/item", 200, "<html><span class='price'>£42.50</span></html>")
            .respond("/blocked", 429, "slow down")
            .respond("/no-comma", 200, "<span class='price'>£1299.99</span>")
            .respond("/free", 200, "<span class='price'>£0.00</span>")
            .respond("/too-precise", 200, "<span class='price'>1.23456</span>")
            .respond("/scripted", 200, PageRendererTest.SCRIPTED);

    @Autowired
    TestRestTemplate rest;

    @Autowired
    Scheduler scheduler;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PageRenderer renderer;

    @AfterAll
    static void stop() {
        site.close();
    }

    @BeforeEach
    void isolate() {
        // Only this test's job may be due, and a 429 in one test mustn't back off the stub for the next.
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day'").update();
        jdbc.sql("UPDATE source SET breaker = 'CLOSED', consecutive_failures = 0, open_until = NULL, next_allowed_at = now()")
                .update();
    }

    @Test
    void aPriceDrawnByJavaScriptIsPolledFromTheRenderedPage() {
        org.junit.jupiter.api.Assumptions.assumeTrue(renderer.available(), "no Chrome-family browser on this machine");
        long id = createTarget(site.url("/scripted"), ".price");

        rest.postForEntity("/targets/{id}/poll", null, Void.class, id);

        PollRecord polled = pollAndRead(id);
        assertThat(polled.status()).isEqualTo("OK");
        assertThat(polled.price()).isEqualByComparingTo("42.50");
    }

    @Test
    void pollRequestIsAcceptedAndThePriceAppearsInHistory() {
        long id = createTarget(site.url("/item"), ".price");

        var response = rest.postForEntity("/targets/{id}/poll", null, Void.class, id);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getHeaders().getLocation()).hasToString("/targets/" + id + "/history");

        PollRecord polled = pollAndRead(id);
        assertThat(polled.status()).isEqualTo("OK");
        assertThat(polled.price()).isEqualByComparingTo("42.50");
        assertThat(history(id)).hasSize(1);

        // The watchlist carries recent prices for each card's sparkline.
        var list = rest.exchange("/targets", HttpMethod.GET, null,
                new ParameterizedTypeReference<List<Map<String, Object>>>() { }).getBody();
        var mine = list.stream().filter(t -> ((Number) t.get("id")).longValue() == id).findFirst().orElseThrow();
        assertThat((List<?>) mine.get("recentPrices")).singleElement()
                .satisfies(p -> assertThat(new BigDecimal(p.toString())).isEqualByComparingTo("42.50"));
    }

    @Test
    void pollingAnUnknownTargetIs404() {
        assertThat(rest.postForEntity("/targets/999999/poll", null, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void negativeHistoryLimitIs400NotA500() {
        long id = createTarget(site.url("/item"), ".price");

        assertThat(rest.getForEntity("/targets/{id}/history?limit=-1", String.class, id).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void brokenSelectorIsAnErrorNotZero() {
        PollRecord polled = pollAndRead(createTarget(site.url("/item"), ".no-such-element"));

        assertThat(polled.status()).isEqualTo("PARSE_ERROR");
        assertThat(polled.price()).isNull();
    }

    @Test
    void rateLimitedResponseIsAFetchError() {
        PollRecord polled = pollAndRead(createTarget(site.url("/blocked"), ".price"));

        assertThat(polled.status()).isEqualTo("FETCH_ERROR");
        assertThat(polled.httpStatus()).isEqualTo(429);
        assertThat(polled.price()).isNull();
    }

    @Test
    void priceWithoutThousandsSeparatorIsReadInFull() {
        PollRecord polled = pollAndRead(createTarget(site.url("/no-comma"), ".price"));

        assertThat(polled.price()).isEqualByComparingTo("1299.99");
    }

    @Test
    void zeroPriceIsAnError() {
        PollRecord polled = pollAndRead(createTarget(site.url("/free"), ".price"));

        assertThat(polled.status()).isEqualTo("PARSE_ERROR");
        assertThat(polled.price()).isNull();
    }

    @Test
    void unstorablePriceIsRecordedAsAnErrorNotA500() {
        long id = createTarget(site.url("/too-precise"), ".price");

        assertThat(pollAndRead(id).status()).isEqualTo("PARSE_ERROR");
        assertThat(history(id)).hasSize(1);
    }

    /** Ask for a poll, run one scheduler tick as the heartbeat would, and read the newest poll. */
    private PollRecord pollAndRead(long id) {
        rest.postForEntity("/targets/{id}/poll", null, Void.class, id);
        assertThat(scheduler.tick()).isEqualTo(1);
        try {
            assertThat(scheduler.awaitIdle(Duration.ofSeconds(30))).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        return history(id).getFirst();
    }

    private long createTarget(String url, String selector) {
        var body = Map.of("url", url, "selector", selector, "threshold", new BigDecimal("40.00"),
                "currency", "GBP", "intervalSeconds", 900);
        long id = rest.postForObject("/targets", body, Target.class).id();
        // New jobs are due at once; park it so only an explicit poll request makes it due.
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day' WHERE target_id = :id").param("id", id).update();
        return id;
    }

    private List<PollRecord> history(long id) {
        return rest.exchange("/targets/{id}/history", HttpMethod.GET, null,
                new ParameterizedTypeReference<List<PollRecord>>() {}, id).getBody();
    }
}
