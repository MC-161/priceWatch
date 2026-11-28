package dev.pricewatch.schedule;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Creating and nudging jobs. Claiming and rescheduling moved to
 * {@link dev.pricewatch.claim.JobClaimer} in M2, because with more than one instance they have
 * to be one operation with the claim, not separate reads and writes.
 */
@Repository
public class JobRepository {

    private final JdbcClient jdbc;

    public JobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** New jobs are due immediately, so a target gets its first price without waiting a whole interval. */
    public void insert(long targetId) {
        jdbc.sql("INSERT INTO job (target_id) VALUES (:id)").param("id", targetId).update();
    }

    /**
     * Make a job due now, for a manual poll. It goes through the normal claim, so it can't run
     * alongside a scheduled poll of the same target. A job already claimed is left alone: it's
     * being polled.
     *
     * @return false if there's no such job
     */
    public boolean dueNow(long targetId) {
        return jdbc.sql("UPDATE job SET next_due_at = LEAST(next_due_at, now()) WHERE target_id = :id")
                .param("id", targetId).update() > 0;
    }
}
