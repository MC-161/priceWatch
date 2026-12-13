package dev.pricewatch.target;

import dev.pricewatch.alert.AlertService;
import dev.pricewatch.poll.PollRecord;
import dev.pricewatch.poll.PollRepository;
import dev.pricewatch.price.Money;
import dev.pricewatch.schedule.JobRepository;
import dev.pricewatch.source.SourceHealth;
import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TargetService {

    private final TargetRepository targets;
    private final JobRepository jobs;
    private final SourceHealth sources;
    private final PollRepository polls;
    private final AlertService alerts;
    private final JdbcClient jdbc;

    public TargetService(TargetRepository targets, JobRepository jobs, SourceHealth sources,
            PollRepository polls, AlertService alerts, JdbcClient jdbc) {
        this.targets = targets;
        this.jobs = jobs;
        this.sources = sources;
        this.polls = polls;
        this.alerts = alerts;
        this.jdbc = jdbc;
    }

    public Target create(String url, String selector, Money threshold, int intervalSeconds) {
        return create(null, url, selector, threshold, intervalSeconds, null);
    }

    /** Target and job commit together. Half of this would be a target that never polls. */
    @Transactional
    public Target create(String name, String url, String selector, Money threshold, int intervalSeconds, String imageUrl) {
        Target t = targets.insert(name, url, selector, threshold, intervalSeconds, imageUrl, false);
        jobs.insert(t.id());
        sources.register(t.host());
        return t;
    }

    /**
     * A target whose prices the person enters, for a shop that refuses automated requests. It gets
     * no job and no source, so nothing ever fetches it. Its first price is saved with it.
     */
    @Transactional
    public Target createManual(String name, String url, Money threshold, int remindSeconds, Money price, String imageUrl) {
        Target t = targets.insert(name, url, Target.NO_SELECTOR, threshold, remindSeconds, imageUrl, true);
        save(t, price);
        return t;
    }

    /**
     * Save a price the person read off the page. It goes through the same alert rule as a polled
     * price, in the same transaction.
     *
     * @return empty if there's no such target
     * @throws IllegalStateException if Price Watch checks this target itself
     */
    @Transactional
    public Optional<PollRecord> enterPrice(long id, BigDecimal price) {
        return targets.findByIdForUpdate(id).map(t -> {
            if (!t.manual()) {
                throw new IllegalStateException("target " + id + " is not manual");
            }
            return save(t, new Money(price, t.threshold().currency()));
        });
    }

    private PollRecord save(Target t, Money price) {
        PollRecord saved = polls.insertEntered(t.id(), price);
        alerts.onPrice(t, price);
        return saved;
    }

    /**
     * Change the name, threshold or interval; nulls are left alone.
     *
     * <p>A new threshold re-arms the alert: "tell me when it reaches my new number" should hold even if
     * the old one had already fired. A shorter interval takes effect now rather than after the next
     * poll, which could be a day away.
     *
     * <p>Locks the job row first, in the same order as {@code JobClaimer.complete}: a check finishing
     * at the same moment waits for this edit, or this waits for it, and neither can deadlock.
     */
    @Transactional
    public void update(long id, String name, BigDecimal threshold, Integer intervalSeconds) {
        lockJob(id);
        targets.update(id, name, threshold, intervalSeconds);
        if (threshold != null) {
            jdbc.sql("UPDATE alert_state SET state = 'ARMED' WHERE target_id = :id").param("id", id).update();
        }
        if (intervalSeconds != null) {
            jdbc.sql("""
                            UPDATE job SET next_due_at = LEAST(next_due_at, now() + :s * interval '1 second')
                            WHERE target_id = :id""")
                    .param("s", intervalSeconds).param("id", id).update();
        }
    }

    /**
     * A hard delete. A poll in flight for it finds its job gone when it completes, and its result is
     * discarded by the same fencing that handles an expired lease.
     */
    @Transactional
    public boolean delete(long id) {
        lockJob(id);
        return targets.delete(id);
    }

    private void lockJob(long id) {
        jdbc.sql("SELECT 1 FROM job WHERE target_id = :id FOR UPDATE").param("id", id).query(Integer.class).optional();
    }
}
