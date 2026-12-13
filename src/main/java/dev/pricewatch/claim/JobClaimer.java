package dev.pricewatch.claim;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.alert.AlertService;
import dev.pricewatch.poll.PollOutcome;
import dev.pricewatch.poll.PollRepository;
import dev.pricewatch.price.BigChange;
import dev.pricewatch.source.SourceHealth;
import dev.pricewatch.target.Target;
import dev.pricewatch.target.TargetRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Who polls what. Every poll is three steps, and only the first and last touch the database:
 *
 * <pre>claim (one statement) → fetch and parse (no transaction) → complete (one short transaction)</pre>
 *
 * <p>The row lock ({@code FOR UPDATE SKIP LOCKED}) decides who wins a claim, and lasts
 * milliseconds. The lease ({@code lease_expires_at}) records who owns the job during the slow
 * fetch, when no transaction is open, and expires on its own if that instance dies. Neither
 * works alone: the lock can't be held across a network call, and two instances could both read
 * the same expired lease without one.
 *
 * <p>A job can still be <em>attempted</em> twice: A stalls past its lease, B takes over, A wakes
 * up. What's guaranteed is that only one attempt's result counts. That's the claim token: complete
 * only succeeds for the token the row currently holds (fencing).
 *
 * <p>A separate bean from the Scheduler on purpose: {@code @Transactional} works through a proxy,
 * so a call from inside the same bean would silently run without a transaction.
 */
@Service
public class JobClaimer {

    private static final Logger log = LoggerFactory.getLogger(JobClaimer.class);

    /** How soon a price that changed a lot is checked again. */
    static final Duration CONFIRM_AFTER = Duration.ofMinutes(5);

    /**
     * When to try again after a failure that may be brief, by how many came before it; the last one
     * repeats. Without this a ten-second network drop cost a product with a daily check a whole day.
     */
    static final List<Duration> RETRY_AFTER = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(15), Duration.ofHours(1));

    private final JdbcClient jdbc;
    private final TargetRepository targets;
    private final PollRepository polls;
    private final AlertService alerts;
    private final SourceHealth sources;
    private final String instanceId;
    private final long leaseSeconds;

    public JobClaimer(JdbcClient jdbc, TargetRepository targets, PollRepository polls, AlertService alerts, SourceHealth sources,
            PriceWatchProperties props) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.polls = polls;
        this.alerts = alerts;
        this.sources = sources;
        this.instanceId = props.instanceId();
        this.leaseSeconds = props.scheduler().lease().toSeconds();
    }

    /**
     * Claim up to {@code n} due jobs for this instance. Two instances calling this at the same
     * moment never get the same job, and a job whose owner died becomes claimable once its lease
     * expires. Nothing has to detect the death.
     *
     * <p>First, any host whose breaker cooldown has passed gets one probe job. Then ordinary jobs,
     * skipping hosts that are backing off or whose breaker isn't closed.
     */
    public List<ClaimedJob> claim(int n) {
        return claim(n, Set.of());
    }

    /**
     * @param skipHosts hosts this instance has no room for right now. Without this, a slow host's
     *     jobs, given back unpolled, would still be the oldest due and be claimed again every tick,
     *     starving every other host.
     */
    public List<ClaimedJob> claim(int n, Set<String> skipHosts) {
        List<ClaimedJob> claimed = new ArrayList<>();
        for (String host : sources.takeProbes(n)) {
            List<ClaimedJob> probe = claimDue(1, host, Set.of());
            if (!probe.isEmpty()) {
                log.info("probing source {} with target={}", host, probe.getFirst().targetId());
            }
            claimed.addAll(probe);
        }
        claimed.addAll(claimDue(n - claimed.size(), null, skipHosts));
        return claimed;
    }

    /**
     * One statement: atomic on its own, so it needs no @Transactional and the lock is never held
     * past it. {@code SKIP LOCKED} makes concurrent claimers take different rows instead of
     * queueing behind each other. {@code now()} is the database's clock, so clock differences
     * between instances can't break leases.
     *
     * @param probeHost claim only from this host, ignoring its breaker (it's the probe); or null
     * @param skipHosts ignored for a probe
     */
    private List<ClaimedJob> claimDue(int n, String probeHost, Set<String> skipHosts) {
        if (n <= 0) {
            return List.of();
        }
        String hostFilter = probeHost != null
                ? "AND t.host = :host"
                : """
                  AND NOT EXISTS (
                      SELECT 1 FROM source s
                      WHERE s.host = t.host AND (s.breaker <> 'CLOSED' OR s.next_allowed_at > now()))"""
                  + (skipHosts.isEmpty() ? "" : "\n  AND t.host NOT IN (:skip)");
        var stmt = jdbc.sql("""
                        WITH due AS (
                            SELECT j.target_id FROM job j
                            JOIN target t ON t.id = j.target_id
                            WHERE j.next_due_at <= now()
                              AND (j.lease_expires_at IS NULL OR j.lease_expires_at < now())
                              %s
                            ORDER BY j.next_due_at
                            LIMIT :n
                            FOR UPDATE OF j SKIP LOCKED
                        )
                        UPDATE job j
                        SET claimed_by = :me,
                            claim_token = gen_random_uuid(),
                            lease_expires_at = now() + :lease * interval '1 second'
                        FROM due
                        WHERE j.target_id = due.target_id
                        RETURNING j.target_id, j.claim_token""".formatted(hostFilter))
                .param("n", n)
                .param("me", instanceId)
                .param("lease", leaseSeconds);
        if (probeHost != null) {
            stmt = stmt.param("host", probeHost);
        } else if (!skipHosts.isEmpty()) {
            stmt = stmt.param("skip", List.copyOf(skipHosts)); // expands to a list; never empty here, "IN ()" isn't SQL
        }
        return stmt.query((rs, row) -> new ClaimedJob(rs.getLong("target_id"), rs.getObject("claim_token", UUID.class)))
                .list();
    }

    /**
     * Save the result and schedule the next poll, but only if {@code job} still owns its claim.
     * The fenced lock comes first: if it matches nothing, the claim was lost and nothing else in
     * this transaction runs. If it matches, the poll, the alert decision and the source's health
     * all commit with it, or none of them do.
     *
     * <p>The target is read again here, after the job row is locked. Fencing protects against other
     * workers, not against the person: they may have changed the threshold or interval during the
     * fetch, and deciding with the copy read before it sent an alert for their old number, then
     * missed the drop to their new one. {@link dev.pricewatch.target.TargetService#update} locks the
     * job row too, so an edit is either wholly before this decision or wholly after it.
     *
     * @return false if the claim was lost (the lease expired and someone else took over), in
     *     which case nothing is saved
     */
    @Transactional
    public boolean complete(ClaimedJob job, PollOutcome outcome) {
        boolean owned = jdbc.sql("SELECT 1 FROM job WHERE target_id = :id AND claim_token = :token FOR UPDATE")
                .param("id", job.targetId())
                .param("token", job.token())
                .query(Integer.class).optional().isPresent();
        if (!owned) {
            log.warn("lost lease on job {} (token {}), discarding result", job.targetId(), job.token());
            return false;
        }
        Target target = targets.findById(job.targetId()).orElseThrow(); // the job row references it

        boolean confirm = outcome instanceof PollOutcome.Success s
                && polls.lastPrice(target.id()).filter(last -> BigChange.between(last, s.price().amount())).isPresent();
        Duration soon = confirm ? CONFIRM_AFTER
                : outcome instanceof PollOutcome.FetchFailure f && f.maybeBrief()
                        ? RETRY_AFTER.get(polls.fetchFailuresInARow(target.id(), RETRY_AFTER.size() - 1)) : null;
        polls.insert(target.id(), outcome);
        if (confirm) {
            // Saved, but nobody is told on one sighting. If the next check sees much the same price,
            // that's no longer a big change, and it's decided then.
            log.info("target={} changed a lot: checking again before any alert", target.id());
        } else if (outcome instanceof PollOutcome.Success s && alerts.onPrice(target, s.price())) {
            log.info("target={} crossed its threshold at {}: alert queued", target.id(), s.price());
        }
        // Sooner than usual, never later. The site's own backoff still applies on top: a claim skips
        // hosts that are resting.
        long wait = soon == null ? target.intervalSeconds() : Math.min(target.intervalSeconds(), soon.toSeconds());
        jdbc.sql("""
                        UPDATE job
                        SET next_due_at = now() + :seconds * interval '1 second',
                            claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL
                        WHERE target_id = :id""")
                .param("seconds", wait)
                .param("id", job.targetId())
                .update();
        sources.record(target.host(), outcome);
        return true;
    }

    /**
     * Give a claim back without polling, for example when this instance has no room for its host
     * right now. The job stays due, so the next claim picks it up. Fenced like complete().
     */
    public void release(ClaimedJob job) {
        jdbc.sql("""
                        UPDATE job SET claimed_by = NULL, claim_token = NULL, lease_expires_at = NULL
                        WHERE target_id = :id AND claim_token = :token""")
                .param("id", job.targetId())
                .param("token", job.token())
                .update();
    }
}
