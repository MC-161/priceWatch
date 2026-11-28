package dev.pricewatch.schedule;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.StubSite;
import dev.pricewatch.price.Money;
import dev.pricewatch.target.Target;
import dev.pricewatch.target.TargetService;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * M1 verify. The heartbeat is off: tests move due times with SQL and call tick() by hand,
 * because intervals are at least 60s and sleeping would make the tests slow and flaky. Since M4
 * the polls run on worker threads, so each tick is followed by waiting for them to finish.
 */
@SpringBootTest(properties = {
        "pricewatch.scheduler.enabled=false",
        // All these targets share one host (the stub). Room for a whole batch at once.
        "pricewatch.scheduler.workers=10",
        "pricewatch.source.max-concurrent-per-host=10"})
@Import(PostgresTestConfig.class)
class SchedulerIT {

    static final StubSite site = new StubSite()
            .respond("/item", 200, "<span class='price'>£42.50</span>");

    @Autowired
    Scheduler scheduler;

    @Autowired
    TargetService targetService;

    @Autowired
    JdbcClient jdbc;

    @AfterAll
    static void stop() {
        site.close();
    }

    @BeforeEach
    void parkEveryOtherJob() {
        // Tests share one database. Push earlier tests' jobs out of the way so each test
        // only sees the jobs it made due.
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day'").update();
    }

    @Test
    void creatingATargetCreatesAJobDueNow() {
        Target t = create(900);

        assertThat(dueAt(t)).isBeforeOrEqualTo(dbNow());
    }

    @Test
    void dueTargetIsPolledOnceThenRescheduledByItsInterval() {
        Target t = create(900);
        makeDue(t, "1 minute");

        assertThat(tick()).isEqualTo(1);
        assertThat(pollCount(t)).isEqualTo(1);
        assertThat(Duration.between(dbNow(), dueAt(t))).isBetween(Duration.ofSeconds(890), Duration.ofSeconds(900));

        assertThat(tick()).isZero(); // not due again yet
        assertThat(pollCount(t)).isEqualTo(1);
    }

    @Test
    void targetsWithDifferentIntervalsKeepTheirOwnSchedule() {
        Target fast = create(60);
        Target slow = create(3600);
        makeDue(fast, "1 second");
        makeDue(slow, "1 second");

        assertThat(tick()).isEqualTo(2);

        assertThat(Duration.between(dbNow(), dueAt(fast))).isLessThanOrEqualTo(Duration.ofSeconds(60));
        assertThat(Duration.between(dbNow(), dueAt(slow))).isGreaterThan(Duration.ofSeconds(3500));
    }

    @Test
    void afterLongDowntimeEachTargetPollsOnceNotOncePerMissedInterval() {
        // Ten hours down with a 60s interval is 600 missed polls. They are skipped, not replayed.
        Target a = create(60);
        Target b = create(60);
        Target c = create(60);
        for (Target t : new Target[] {a, b, c}) {
            makeDue(t, "10 hours");
        }

        tick();
        tick();
        tick();

        assertThat(pollCount(a)).isEqualTo(1);
        assertThat(pollCount(b)).isEqualTo(1);
        assertThat(pollCount(c)).isEqualTo(1);
    }

    @Test
    void oneTickHandlesAtMostOneBatch() {
        for (int i = 0; i < 12; i++) {
            makeDue(create(900), "1 minute");
        }

        assertThat(tick()).isEqualTo(10); // pricewatch.scheduler.batch-size (and 10 free workers)
        assertThat(tick()).isEqualTo(2);
    }

    /** One tick, then wait for its polls, so the test sees their results. */
    private int tick() {
        int started = scheduler.tick();
        try {
            assertThat(scheduler.awaitIdle(Duration.ofSeconds(30))).as("polls finished").isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        return started;
    }

    private Target create(int intervalSeconds) {
        return targetService.create(site.url("/item"), ".price", Money.of("40.00", "GBP"), intervalSeconds);
    }

    private void makeDue(Target t, String ago) {
        jdbc.sql("UPDATE job SET next_due_at = now() - CAST(:ago AS interval) WHERE target_id = :id")
                .param("ago", ago).param("id", t.id()).update();
    }

    private Instant dueAt(Target t) {
        return jdbc.sql("SELECT next_due_at FROM job WHERE target_id = :id").param("id", t.id())
                .query(java.sql.Timestamp.class).single().toInstant();
    }

    private Instant dbNow() {
        // Compare against the database clock, the same one the scheduler uses.
        return jdbc.sql("SELECT now()").query(java.sql.Timestamp.class).single().toInstant();
    }

    private long pollCount(Target t) {
        return jdbc.sql("SELECT count(*) FROM poll WHERE target_id = :id").param("id", t.id())
                .query(Long.class).single();
    }
}
