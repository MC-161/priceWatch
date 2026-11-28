package dev.pricewatch.claim;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.poll.PollOutcome;
import dev.pricewatch.price.Money;
import dev.pricewatch.target.Target;
import dev.pricewatch.target.TargetService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * M2 verify. Run just this class with:
 *
 * <pre>./mvnw -Dtest=NoSuch -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ClaimIT verify</pre>
 *
 * Threads stand in for instances: each claim runs on its own database connection, and that's
 * all the race needs. The pool is sized above THREADS so threads never wait for a connection.
 */
@SpringBootTest(properties = {
        "pricewatch.scheduler.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=20"})
@Import(PostgresTestConfig.class)
class ClaimIT {

    static final int THREADS = 8;
    static final int JOBS = 1000;

    @Autowired
    JobClaimer claimer;

    @Autowired
    TargetService targetService;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void parkEveryOtherJob() {
        jdbc.sql("UPDATE job SET next_due_at = now() + interval '1 day'").update();
    }

    @Test
    void eachDueJobIsClaimedExactlyOnceUnderContention() throws Exception {
        List<Long> ids = insertDueJobs(JOBS);
        Map<Long, AtomicInteger> claims = new ConcurrentHashMap<>();
        CyclicBarrier start = new CyclicBarrier(THREADS);
        List<Future<?>> workers = new ArrayList<>();

        long began = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(THREADS)) {
            for (int i = 0; i < THREADS; i++) {
                workers.add(pool.submit(() -> {
                    start.await(); // all threads begin together, to maximise the overlap
                    List<ClaimedJob> got;
                    while (!(got = claimer.claim(10)).isEmpty()) {
                        got.forEach(j -> claims.computeIfAbsent(j.targetId(), k -> new AtomicInteger()).incrementAndGet());
                    }
                    return null;
                }));
            }
            for (Future<?> w : workers) {
                w.get(); // rethrows anything a worker threw; without this, a crash would pass silently
            }
        }
        long ms = (System.nanoTime() - began) / 1_000_000;

        int total = claims.values().stream().mapToInt(AtomicInteger::get).sum();
        long doubled = claims.values().stream().filter(c -> c.get() > 1).count();
        System.out.printf("%n=== claim load test: %d threads, %d jobs, %d ms%n"
                        + "    total claims: %d, distinct jobs: %d, claimed more than once: %d%n%n",
                THREADS, JOBS, ms, total, claims.size(), doubled);

        assertThat(claims.keySet()).containsExactlyInAnyOrderElementsOf(ids);
        assertThat(doubled).as("jobs claimed more than once").isZero();
    }

    @Test
    void aLiveClaimIsNotTakenByAnotherInstance() {
        Target t = dueTarget();

        assertThat(claimer.claim(10)).extracting(ClaimedJob::targetId).containsExactly(t.id());
        assertThat(claimer.claim(10)).as("claimed again while the lease is still live").isEmpty();
    }

    @Test
    void aDeadInstancesJobIsClaimedAgainAfterItsLeaseExpires() {
        Target t = dueTarget();
        ClaimedJob first = claimer.claim(10).getFirst();
        // The owner "dies": it never calls complete(). Expire its lease instead of waiting.
        expireLease(t);

        List<ClaimedJob> again = claimer.claim(10);

        assertThat(again).extracting(ClaimedJob::targetId).containsExactly(t.id());
        assertThat(again.getFirst().token()).isNotEqualTo(first.token());
    }

    @Test
    void completingSavesThePollAndSchedulesTheNextOne() {
        Target t = dueTarget();
        ClaimedJob job = claimer.claim(10).getFirst();

        assertThat(claimer.complete(job, t, someOutcome())).isTrue();

        assertThat(pollCount(t)).isEqualTo(1);
        assertThat(claimer.claim(10)).as("due again straight after completing").isEmpty();
    }

    @Test
    void aLateResultFromAnExpiredClaimIsDiscarded() {
        Target t = dueTarget();
        ClaimedJob zombie = claimer.claim(10).getFirst(); // A claims, then stalls (a long GC pause)
        expireLease(t);
        ClaimedJob current = claimer.claim(10).getFirst(); // B takes over

        assertThat(claimer.complete(zombie, t, someOutcome())).as("A wakes up and tries to save").isFalse();
        assertThat(pollCount(t)).isZero();

        assertThat(claimer.complete(current, t, someOutcome())).isTrue();
        assertThat(pollCount(t)).isEqualTo(1);
    }

    private List<Long> insertDueJobs(int n) {
        return jdbc.sql("""
                        WITH t AS (
                            INSERT INTO target (url, host, selector, currency, threshold, interval_seconds)
                            SELECT 'http://stub.invalid/' || g, 'stub.invalid', '.price', 'GBP', 40, 900
                            FROM generate_series(1, :n) g
                            RETURNING id
                        ), j AS (
                            INSERT INTO job (target_id, next_due_at)
                            SELECT id, now() - interval '1 minute' FROM t
                        )
                        SELECT id FROM t""")
                .param("n", n).query(Long.class).list();
    }

    private Target dueTarget() {
        Target t = targetService.create("http://stub.invalid/one", ".price", Money.of("40.00", "GBP"), 900);
        jdbc.sql("UPDATE job SET next_due_at = now() - interval '1 minute' WHERE target_id = :id")
                .param("id", t.id()).update();
        return t;
    }

    private void expireLease(Target t) {
        jdbc.sql("UPDATE job SET lease_expires_at = now() - interval '1 second' WHERE target_id = :id")
                .param("id", t.id()).update();
    }

    private long pollCount(Target t) {
        return jdbc.sql("SELECT count(*) FROM poll WHERE target_id = :id").param("id", t.id())
                .query(Long.class).single();
    }

    private static PollOutcome someOutcome() {
        return new PollOutcome.ParseFailure("test outcome", 200, "<html></html>");
    }
}
