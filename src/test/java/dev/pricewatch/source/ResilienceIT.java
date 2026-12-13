package dev.pricewatch.source;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.StubSite;
import dev.pricewatch.claim.JobClaimer;
import dev.pricewatch.price.Money;
import dev.pricewatch.schedule.Scheduler;
import dev.pricewatch.target.Target;
import dev.pricewatch.target.TargetService;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * M4 verify: one bad site never delays or blocks the others. The stub answers as two hosts,
 * {@code 127.0.0.1} and {@code localhost}, which to the poller are two separate sites.
 */
@SpringBootTest(properties = {
        "pricewatch.scheduler.enabled=false",
        "pricewatch.scheduler.workers=4",
        "pricewatch.source.max-concurrent-per-host=2",
        "pricewatch.source.breaker-threshold=3",
        "pricewatch.http.deadline=2s",
        "pricewatch.http.max-body=4KB"})
@Import(PostgresTestConfig.class)
class ResilienceIT {

    static final String PRICE = "<span class='price'>£42.50</span>";

    static final StubSite site = new StubSite()
            .respond("/item", 200, PRICE)
            .respond("/limited", 429, "slow down", Map.of("Retry-After", "120"))
            .respond("/huge", 200, "<span class='price'>£1.00</span>" + "x".repeat(10_000))
            .respond("/bad-redirect", 302, "", Map.of("Location", "https://["))
            .respond("/spaced-redirect", 302, "", Map.of("Location", "/new item"))
            .respond("/new item", 200, PRICE)
            .respond("/wait-forever", 429, "", Map.of("Retry-After", "9223372036854775807"))
            .respond("/nul", 200, "\0<span class='price'>£42.50</span>\0")
            .respond("/broken", 503, "back soon")
            .drip("/drip", 40, 250) // 10s in all, but never silent for long enough to hit the read timeout
            .drip("/slow", 6, 250) // 1.5s: slow, but inside the 2s deadline
            .stall("/silent", 8_000); // silent for 8s: under the 10s read timeout, over the 2s deadline

    static final StubSite robotsSite = new StubSite()
            .respond("/robots.txt", 200, "User-agent: *\nDisallow: /private\n")
            .respond("/private/item", 200, PRICE)
            .respond("/public/item", 200, PRICE);

    @Autowired
    Scheduler scheduler;

    @Autowired
    JobClaimer claimer;

    @Autowired
    TargetService targetService;

    @Autowired
    RobotsPolicy robots;

    @Autowired
    JdbcClient jdbc;

    @AfterAll
    static void stop() {
        site.close();
        robotsSite.close();
    }

    @BeforeEach
    void isolate() {
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day'").update();
        jdbc.sql("UPDATE source SET breaker = 'CLOSED', consecutive_failures = 0, open_until = NULL, next_allowed_at = now()")
                .update();
    }

    @Test
    void aRateLimitedSiteBacksOffWhileAnotherSiteKeepsPolling() throws Exception {
        Target limited = create(site.url("/limited"));
        Target healthy = create(site.otherHostUrl("/item"));

        makeDue(limited, healthy);
        assertThat(tickAndWait()).isEqualTo(2);

        assertThat(failures("127.0.0.1")).isEqualTo(1);
        assertThat(secondsUntilAllowed("127.0.0.1")).as("at least Retry-After").isBetween(118L, 121L);

        makeDue(limited, healthy);
        assertThat(tickAndWait()).isEqualTo(1);
        assertThat(polls(healthy)).isEqualTo(2);
        assertThat(polls(limited)).as("left alone while backing off").isEqualTo(1);
    }

    @Test
    void theBreakerOpensAfterRepeatedFailuresThenOneProbeClosesIt() throws Exception {
        site.respond("/flaky", 503, "unavailable");
        Target a = create(site.url("/flaky"));
        Target b = create(site.url("/flaky"));

        for (int i = 0; i < 3; i++) { // breaker-threshold=3
            skipBackoff("127.0.0.1");
            makeDue(a);
            assertThat(tickAndWait()).isEqualTo(1);
        }
        assertThat(breaker("127.0.0.1")).isEqualTo("OPEN");

        skipBackoff("127.0.0.1");
        makeDue(a, b);
        assertThat(tickAndWait()).as("open: nothing is sent to the site").isZero();
        assertThat(site.hits("/flaky")).isEqualTo(3);

        site.respond("/flaky", 200, PRICE); // the site recovers
        jdbc.sql("UPDATE source SET open_until = now() - interval '1 second' WHERE host = '127.0.0.1'").update(); // cooldown over
        assertThat(tickAndWait()).as("one probe, not both due jobs").isEqualTo(1);
        assertThat(breaker("127.0.0.1")).isEqualTo("CLOSED");
        assertThat(failures("127.0.0.1")).isZero();

        assertThat(tickAndWait()).as("closed again: the other job polls").isEqualTo(1);
        assertThat(polls(a) + polls(b)).isEqualTo(5);
    }

    @Test
    void aProbeWhoseInstanceDiedFreesTheHostAfterItsDeadline() {
        Target a = create("http://probe.invalid/a");
        jdbc.sql("UPDATE source SET breaker = 'OPEN', open_until = now() - interval '1 second' WHERE host = 'probe.invalid'")
                .update();
        makeDue(a);

        assertThat(claimer.claim(10)).extracting(j -> j.targetId()).containsExactly(a.id()); // the probe
        assertThat(breaker("probe.invalid")).isEqualTo("HALF_OPEN");
        // Its instance dies: no complete(). While the probe's deadline is live, nobody else gets the host.
        jdbc.sql("UPDATE job SET lease_expires_at = now() - interval '1 second' WHERE target_id = :id").param("id", a.id()).update();
        assertThat(claimer.claim(10)).isEmpty();

        jdbc.sql("UPDATE source SET open_until = now() - interval '1 second' WHERE host = 'probe.invalid'").update();
        assertThat(claimer.claim(10)).as("a new probe").extracting(j -> j.targetId()).containsExactly(a.id());
    }

    /** Found in review: each of these threw, saved nothing, and ran again every time the lease expired. */
    @Test
    void everyCheckLeavesARecord() throws Exception {
        assertThat(checkOnce("/bad-redirect")).containsEntry("status", "FETCH_ERROR")
                .containsEntry("error", "the site redirected to an address that isn't valid");
        assertThat(checkOnce("/spaced-redirect")).containsEntry("status", "OK");
        assertThat(checkOnce("/nul")).containsEntry("status", "OK");
        assertThat(checkOnce("/wait-forever")).containsEntry("http_status", 429);
        assertThat(jdbc.sql("SELECT next_allowed_at < now() + interval '25 hours' FROM source WHERE host = '127.0.0.1'")
                .query(Boolean.class).single()).as("a site can't put us off for ever").isTrue();
    }

    /** Found in review: one brief drop cost a product with a daily check the whole day. */
    @Test
    void aBriefFailureIsRetriedSoonThenLessOften() throws Exception {
        Target t = targetService.create(site.url("/broken"), ".price", Money.of("10", "GBP"), 86_400);
        for (int minutes : new int[] {1, 5, 15, 60, 60}) {
            isolate(); // let the host's own backoff pass
            jdbc.sql("UPDATE job SET next_due_at = now() WHERE target_id = :id").param("id", t.id()).update();
            scheduler.tick();
            assertThat(scheduler.awaitIdle(Duration.ofSeconds(20))).isTrue();
            assertThat(minutesUntilDue(t)).as("retry in").isBetween(minutes - 0.5, minutes + 0.1);
        }
        targetService.delete(t.id());

        checkOnce("/limited");
        assertThat(lastWait).as("a site asking for fewer requests isn't asked again sooner").isGreaterThan(1400);
    }

    private double lastWait;

    private java.util.Map<String, Object> checkOnce(String path) throws Exception {
        isolate();
        Target t = targetService.create(site.url(path), ".price", Money.of("10", "GBP"), 86_400);
        scheduler.tick();
        assertThat(scheduler.awaitIdle(Duration.ofSeconds(20))).isTrue();
        var row = jdbc.sql("SELECT status, error, http_status FROM poll WHERE target_id = :id").param("id", t.id()).query().singleRow();
        lastWait = minutesUntilDue(t);
        targetService.delete(t.id());
        return row;
    }

    private double minutesUntilDue(Target t) {
        return jdbc.sql("SELECT extract(epoch FROM next_due_at - now()) / 60 FROM job WHERE target_id = :id")
                .param("id", t.id()).query(Double.class).single();
    }

    @Test
    void aSiteThatDripsBytesIsCutOffAtTheDeadline() throws Exception {
        Target t = create(site.url("/drip"));
        makeDue(t);

        long began = System.nanoTime();
        tickAndWait();
        long seconds = Duration.ofNanos(System.nanoTime() - began).toSeconds();

        assertThat(lastPoll(t)).containsEntry("status", "FETCH_ERROR");
        assertThat((String) lastPoll(t).get("error")).contains("longer than");
        assertThat(seconds).as("2s deadline, not the 10s the site would take").isLessThan(4);
        assertThat(failures("127.0.0.1")).as("a timeout counts against the site").isEqualTo(1);
    }

    @Test
    void aSiteThatGoesSilentIsCutOffAtTheDeadline() throws Exception {
        Target t = create(site.url("/silent"));
        makeDue(t);

        long began = System.nanoTime();
        tickAndWait();
        long seconds = Duration.ofNanos(System.nanoTime() - began).toSeconds();

        assertThat(lastPoll(t)).containsEntry("status", "FETCH_ERROR");
        assertThat((String) lastPoll(t).get("error")).contains("longer than");
        assertThat(seconds).as("2s deadline, not the 8s of silence").isLessThan(4);
    }

    @Test
    void anOversizedPageIsRefusedAndDoesNotCountAgainstTheSite() throws Exception {
        Target t = create(site.url("/huge"));
        makeDue(t);

        tickAndWait();

        assertThat(lastPoll(t)).containsEntry("status", "FETCH_ERROR");
        assertThat((String) lastPoll(t).get("error")).contains("larger than");
        assertThat(failures("127.0.0.1")).isZero();
    }

    @Test
    void robotsTxtIsRespected() throws Exception {
        robots.forget();
        Target disallowed = create(robotsSite.url("/private/item"));
        Target allowed = create(robotsSite.url("/public/item"));
        makeDue(disallowed, allowed);

        tickAndWait();

        assertThat(lastPoll(disallowed)).containsEntry("status", "FETCH_ERROR");
        assertThat((String) lastPoll(disallowed).get("error")).contains("robots.txt");
        assertThat(robotsSite.hits("/private/item")).as("never fetched").isZero();
        assertThat(lastPoll(allowed)).containsEntry("status", "OK");
        assertThat(robotsSite.hits("/robots.txt")).as("fetched once, then cached").isEqualTo(1);
        assertThat(failures("127.0.0.1")).as("our choice, not the site's fault").isZero();
    }

    @Test
    void aSlowSiteCannotTakeEveryWorker() throws Exception {
        // 1.5s per poll on the slow site. 4 workers, at most 2 per host.
        Target slow1 = create(site.url("/slow"));
        Target slow2 = create(site.url("/slow"));
        Target slow3 = create(site.url("/slow"));
        Target fast = create(site.otherHostUrl("/item"));
        makeDue(slow1, slow2, slow3); // due first, so they're claimed first
        jdbc.sql("UPDATE job SET next_due_at = now() WHERE target_id = :id").param("id", fast.id()).update();

        assertThat(scheduler.tick()).as("2 slow (the host's limit) and the fast one; the 3rd slow is given back").isEqualTo(3);

        long began = System.nanoTime();
        while (polls(fast) == 0 && System.nanoTime() - began < Duration.ofSeconds(1).toNanos()) {
            Thread.sleep(20);
        }
        assertThat(polls(fast)).as("the fast site polled while the slow one was still busy").isEqualTo(1);
        assertThat(polls(slow1) + polls(slow2) + polls(slow3)).isZero();

        assertThat(scheduler.awaitIdle(Duration.ofSeconds(30))).isTrue();
        assertThat(tickAndWait()).as("the job that was given back").isEqualTo(1);
        assertThat(polls(slow1) + polls(slow2) + polls(slow3)).isEqualTo(3);
    }

    // --- helpers ---

    private Target create(String url) {
        Target t = targetService.create(url, ".price", Money.of("40.00", "GBP"), 900);
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day' WHERE target_id = :id").param("id", t.id()).update();
        return t;
    }

    private int tickAndWait() throws InterruptedException {
        int started = scheduler.tick();
        assertThat(scheduler.awaitIdle(Duration.ofSeconds(30))).isTrue();
        return started;
    }

    private void makeDue(Target... targets) {
        for (Target t : targets) {
            jdbc.sql("UPDATE job SET next_due_at = now() - interval '1 minute' WHERE target_id = :id")
                    .param("id", t.id()).update();
        }
    }

    private void skipBackoff(String host) {
        jdbc.sql("UPDATE source SET next_allowed_at = now() WHERE host = :h").param("h", host).update();
    }

    private long polls(Target t) {
        return jdbc.sql("SELECT count(*) FROM poll WHERE target_id = :id").param("id", t.id()).query(Long.class).single();
    }

    private Map<String, Object> lastPoll(Target t) {
        return jdbc.sql("SELECT status, error FROM poll WHERE target_id = :id ORDER BY id DESC LIMIT 1")
                .param("id", t.id()).query().singleRow();
    }

    private int failures(String host) {
        return jdbc.sql("SELECT consecutive_failures FROM source WHERE host = :h").param("h", host).query(Integer.class).single();
    }

    private String breaker(String host) {
        return jdbc.sql("SELECT breaker FROM source WHERE host = :h").param("h", host).query(String.class).single();
    }

    private long secondsUntilAllowed(String host) {
        return jdbc.sql("SELECT EXTRACT(EPOCH FROM next_allowed_at - now())::bigint FROM source WHERE host = :h")
                .param("h", host).query(Long.class).single();
    }
}
