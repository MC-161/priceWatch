package dev.pricewatch.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.StubSite;
import dev.pricewatch.claim.ClaimedJob;
import dev.pricewatch.claim.JobClaimer;
import dev.pricewatch.poll.PollOutcome;
import dev.pricewatch.price.Money;
import dev.pricewatch.schedule.Scheduler;
import dev.pricewatch.target.Target;
import dev.pricewatch.target.TargetService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * M3 verify: one threshold crossing, one notification, through crashes and retries. Threshold
 * £80, re-arm band 5% (so £84). Polls are fed straight into claim and complete, as a scheduler
 * would after fetching; the end-to-end test at the bottom goes through a real fetch.
 */
@SpringBootTest(properties = {
        "pricewatch.scheduler.enabled=false",
        "pricewatch.alert.max-attempts=3",
        "spring.datasource.hikari.maximum-pool-size=20"})
@Import({PostgresTestConfig.class, FakePhone.Config.class})
class AlertIT {

    static final StubSite site = new StubSite()
            .respond("/cheap", 200, "<span class='price'>£77.49</span>");

    @Autowired
    JobClaimer claimer;

    @Autowired
    AlertDispatcher dispatcher;

    @Autowired
    TargetService targetService;

    @Autowired
    Scheduler scheduler;

    @Autowired
    FakePhone phone;

    @Autowired
    JdbcClient jdbc;

    @AfterAll
    static void stop() {
        site.close();
    }

    @BeforeEach
    void isolate() {
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day'").update();
        jdbc.sql("UPDATE outbox SET sent_at = now() WHERE sent_at IS NULL AND failed_at IS NULL").update();
        phone.reset();
        clearBackoff();
    }

    // --- deciding ---

    @Test
    void aCrossingWritesOneOutboxRowWithThePoll() {
        Target t = target();

        poll(t, "79.00");

        assertThat(outboxRows(t)).isEqualTo(1);
        assertThat(pollRows(t)).isEqualTo(1);
        assertThat(state(t)).isEqualTo("FIRED");
    }

    @Test
    void aPriceBouncingAroundTheThresholdAlertsOnce() {
        Target t = target();

        for (String p : List.of("79.99", "80.01", "79.99", "80.01", "79.99")) {
            poll(t, p);
        }

        assertThat(outboxRows(t)).isEqualTo(1);
    }

    @Test
    void aRealRecoveryRearmsSoTheNextDropAlertsAgain() {
        Target t = target();

        for (String p : List.of("79.00", "85.00", "79.00")) {
            poll(t, p);
        }

        assertThat(outboxRows(t)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT crossing_no FROM outbox WHERE target_id = :id ORDER BY crossing_no")
                .param("id", t.id()).query(Long.class).list()).containsExactly(1L, 2L);
    }

    @Test
    void aFailedPollLeavesTheAlertStateAlone() {
        Target t = target();
        poll(t, "79.00");

        complete(t, PollOutcome.FetchFailure.network("connection refused"));
        clearBackoff(); // a network failure backs the host off (M4); not what this test is about
        complete(t, new PollOutcome.ParseFailure("no price", 200, "<html></html>"));

        assertThat(state(t)).isEqualTo("FIRED");
        poll(t, "78.00");
        assertThat(outboxRows(t)).as("still fired: no new alert").isEqualTo(1);
    }

    /** Found in review: the check decided with the copy of the target it read before the fetch. */
    @Test
    void aThresholdChangedDuringACheckIsTheOneThatCounts() {
        Target t = target();
        makeDue(t);
        ClaimedJob inFlight = claimer.claim(10).getFirst();
        targetService.update(t.id(), null, new java.math.BigDecimal("50"), 3600);

        claimer.complete(inFlight, success("70.00"));

        assertThat(outboxRows(t)).as("70 is above the new 50").isZero();
        assertThat(jdbc.sql("SELECT next_due_at < now() + interval '61 minutes' FROM job WHERE target_id = :id")
                .param("id", t.id()).query(Boolean.class).single()).as("the new interval").isTrue();
        poll(t, "49.00");
        assertThat(outboxRows(t)).as("the real drop still alerts").isEqualTo(1);
        assertThat(jdbc.sql("SELECT payload ->> 'threshold' FROM outbox WHERE target_id = :id").param("id", t.id())
                .query(String.class).single()).isEqualTo("50 GBP");
    }

    @Test
    void editsAndDeletesDuringChecksNeverDeadlock() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 60; i++) {
                Target t = target();
                makeDue(t);
                ClaimedJob job = claimer.claim(10).getFirst();
                CyclicBarrier start = new CyclicBarrier(2);
                boolean delete = i % 3 == 0;
                Future<?> edit = pool.submit(() -> {
                    start.await();
                    if (delete) {
                        targetService.delete(t.id());
                    } else {
                        targetService.update(t.id(), "x", new java.math.BigDecimal("60"), 600);
                    }
                    return null;
                });
                Future<?> check = pool.submit(() -> {
                    start.await();
                    claimer.complete(job, success("79.00"));
                    return null;
                });
                edit.get();
                check.get();
                targetService.delete(t.id());
            }
        }
    }

    @Test
    void aBigChangeIsCheckedAgainBeforeAnyoneIsTold() {
        Target t = target();
        poll(t, "99.99");
        poll(t, "15.00");
        assertThat(outboxRows(t)).as("one sighting isn't enough").isZero();
        assertThat(jdbc.sql("SELECT next_due_at < now() + interval '6 minutes' FROM job WHERE target_id = :id")
                .param("id", t.id()).query(Boolean.class).single()).as("looks again soon").isTrue();

        poll(t, "99.99"); // it was a misread
        poll(t, "99.99");
        assertThat(outboxRows(t)).isZero();

        poll(t, "30.00");
        poll(t, "30.00"); // a real sale
        assertThat(outboxRows(t)).isEqualTo(1);
    }

    @Test
    void aZombiesResultCannotAlert() {
        Target t = target();
        makeDue(t);
        ClaimedJob zombie = claimer.claim(10).getFirst();
        jdbc.sql("UPDATE job SET lease_expires_at = now() - interval '1 second' WHERE target_id = :id")
                .param("id", t.id()).update();
        ClaimedJob current = claimer.claim(10).getFirst();

        assertThat(claimer.complete(zombie, success("10.00"))).isFalse();
        assertThat(outboxRows(t)).isZero();
        assertThat(state(t)).as("the zombie can't move the state either").isEqualTo("ARMED");

        assertThat(claimer.complete(current, success("85.00"))).isTrue();
    }

    @Test
    void aFailureAfterTheOutboxInsertRollsEverythingBack() {
        // The last write in complete() is the source's health. Make the database refuse it, for
        // this host only: a real failure, after the poll and the outbox row were written.
        Target t = targetService.create("http://rollback.invalid/a", ".price", Money.of("80.00", "GBP"), 900);
        jdbc.sql("UPDATE source SET consecutive_failures = 1 WHERE host = 'rollback.invalid'").update(); // forces that write
        jdbc.sql("""
                CREATE OR REPLACE FUNCTION refuse() RETURNS trigger AS $$
                BEGIN RAISE EXCEPTION 'database went away'; END $$ LANGUAGE plpgsql""").update();
        jdbc.sql("""
                CREATE TRIGGER refuse_rollback_host BEFORE UPDATE ON source
                FOR EACH ROW WHEN (NEW.host = 'rollback.invalid') EXECUTE FUNCTION refuse()""").update();
        try {
            makeDue(t);
            ClaimedJob job = claimer.claim(10).getFirst();

            assertThatThrownBy(() -> claimer.complete(job, success("79.00"))).hasMessageContaining("database went away");

            assertThat(pollRows(t)).isZero();
            assertThat(outboxRows(t)).isZero();
            assertThat(state(t)).isEqualTo("ARMED");
            assertThat(jdbc.sql("SELECT claim_token FROM job WHERE target_id = :id").param("id", t.id())
                    .query(UUID.class).single())
                    .as("still claimed, so the lease expires and the poll is redone").isEqualTo(job.token());
        } finally {
            jdbc.sql("DROP TRIGGER refuse_rollback_host ON source").update();
        }
    }

    // --- sending ---

    @Test
    void anAlertIsSentOnceAndMarkedSent() {
        Target t = target();
        poll(t, "79.00");

        assertThat(dispatcher.dispatch()).isEqualTo(1);
        assertThat(dispatcher.dispatch()).isZero();

        assertThat(phone.attempts).hasSize(1);
        assertThat(phone.received.getFirst().price()).isEqualTo("79 GBP");
        assertThat(sentAt(t)).isNotNull();
        assertThat(jdbc.sql("SELECT sent_to FROM outbox WHERE target_id = :id").param("id", t.id()).query(String.class).single())
                .isEqualTo("phone");
    }

    @Test
    void aCrashAfterSendingButBeforeMarkingResendsAndThePhoneShowsOne() {
        Target t = target();
        poll(t, "79.00");
        phone.arriveThenFail.set(1); // delivered, but we never hear back

        assertThat(dispatcher.dispatch()).isZero();
        retryNow();
        assertThat(dispatcher.dispatch()).isEqualTo(1);

        assertThat(phone.attempts).as("at least once").hasSize(2);
        assertThat(phone.shown).as("deduplicated by the outbox id").hasSize(1);
    }

    @Test
    void anAlertThatKeepsFailingIsGivenUpOnAndFlagged() {
        Target t = target();
        poll(t, "79.00");
        phone.failWithoutArriving.set(100);

        for (int i = 0; i < 3; i++) { // max-attempts=3
            dispatcher.dispatch();
            retryNow();
        }
        assertThat(dispatcher.dispatch()).isZero();

        var row = jdbc.sql("SELECT attempts, failed_at IS NOT NULL AS failed, last_error FROM outbox WHERE target_id = :id")
                .param("id", t.id()).query().singleRow();
        assertThat(row).containsEntry("attempts", 3).containsEntry("failed", true);
        assertThat((String) row.get("last_error")).contains("unreachable");
        assertThat(phone.shown).isEmpty();
    }

    @Test
    void dispatchersRunningAtOnceSendEachAlertOnce() throws Exception {
        Target t = target();
        for (int n = 1; n <= 200; n++) {
            jdbc.sql("INSERT INTO outbox (target_id, crossing_no, payload) VALUES (:id, :n, '{\"price\":\"1 GBP\"}')")
                    .param("id", t.id()).param("n", n).update();
        }
        int threads = 6;
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Future<?>> workers = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                workers.add(pool.submit(() -> {
                    start.await();
                    while (dispatcher.dispatch() > 0) {
                        // keep going until this dispatcher finds nothing
                    }
                    return null;
                }));
            }
            for (Future<?> w : workers) {
                w.get();
            }
        }

        Map<UUID, AtomicInteger> perAlert = new ConcurrentHashMap<>();
        phone.attempts.forEach(id -> perAlert.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet());
        assertThat(perAlert).hasSize(200);
        assertThat(perAlert.values()).allMatch(c -> c.get() == 1);
    }

    @Test
    void endToEndACheapPageBecomesOneNotification() throws InterruptedException {
        Target t = targetService.create(site.url("/cheap"), ".price", Money.of("80.00", "GBP"), 900);

        assertThat(scheduler.tick()).isEqualTo(1);
        assertThat(scheduler.awaitIdle(Duration.ofSeconds(30))).isTrue();
        dispatcher.dispatch();

        assertThat(phone.received).singleElement().satisfies(a -> {
            assertThat(a.targetId()).isEqualTo(t.id());
            assertThat(a.price()).isEqualTo("77.49 GBP");
            assertThat(a.threshold()).isEqualTo("80 GBP");
        });
    }

    // --- helpers ---

    private Target target() {
        Target t = targetService.create("http://stub.invalid/alert", ".price", Money.of("80.00", "GBP"), 900);
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day' WHERE target_id = :id").param("id", t.id()).update();
        return t;
    }

    private void poll(Target t, String price) {
        complete(t, success(price));
    }

    private void complete(Target t, PollOutcome outcome) {
        makeDue(t);
        List<ClaimedJob> claimed = claimer.claim(10);
        assertThat(claimed).extracting(ClaimedJob::targetId).containsExactly(t.id());
        assertThat(claimer.complete(claimed.getFirst(), outcome)).isTrue();
    }

    private static PollOutcome success(String price) {
        return new PollOutcome.Success(Money.of(price, "GBP"), 200, "<html></html>");
    }

    private void makeDue(Target t) {
        jdbc.sql("UPDATE job SET next_due_at = now() - interval '1 second' WHERE target_id = :id")
                .param("id", t.id()).update();
    }

    private void clearBackoff() {
        jdbc.sql("UPDATE source SET breaker = 'CLOSED', consecutive_failures = 0, open_until = NULL, next_allowed_at = now()")
                .update();
    }

    private void retryNow() {
        jdbc.sql("UPDATE outbox SET next_attempt_at = now() WHERE sent_at IS NULL AND failed_at IS NULL").update();
    }

    private long outboxRows(Target t) {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE target_id = :id").param("id", t.id()).query(Long.class).single();
    }

    private long pollRows(Target t) {
        return jdbc.sql("SELECT count(*) FROM poll WHERE target_id = :id").param("id", t.id()).query(Long.class).single();
    }

    private String state(Target t) {
        return jdbc.sql("SELECT state FROM alert_state WHERE target_id = :id").param("id", t.id())
                .query(String.class).optional().orElse("ARMED");
    }

    private Object sentAt(Target t) {
        return jdbc.sql("SELECT sent_at FROM outbox WHERE target_id = :id").param("id", t.id()).query().singleValue();
    }
}
