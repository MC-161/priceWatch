package dev.pricewatch.schedule;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.claim.ClaimedJob;
import dev.pricewatch.claim.JobClaimer;
import dev.pricewatch.poll.PollOutcome;
import dev.pricewatch.poll.PollService;
import dev.pricewatch.poll.UrlGuard;
import dev.pricewatch.price.PriceDetector;
import dev.pricewatch.source.HostLimiter;
import dev.pricewatch.target.Target;
import dev.pricewatch.target.TargetRepository;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * One tick: claim as many due jobs as there are free workers, and hand each to a worker. The
 * tick doesn't wait for the polls, so a slow site holds one worker, not the whole schedule.
 *
 * <p>Never claims more than it can start: a claimed job waiting in a queue is burning its lease.
 *
 * <p>Kept separate from the @Scheduled heartbeat so tests can call {@link #tick()} and
 * {@link #awaitIdle} directly instead of sleeping.
 */
@Service
public class Scheduler {

    private static final Logger log = LoggerFactory.getLogger(Scheduler.class);

    private final JobClaimer claimer;
    private final TargetRepository targets;
    private final PollService pollService;
    private final HostLimiter hosts;
    private final PriceDetector detector;
    private final UrlGuard guard;
    private final int batchSize;
    private final int workers;
    private final Semaphore freeWorkers;
    private final ExecutorService pool;

    public Scheduler(JobClaimer claimer, TargetRepository targets, PollService pollService, HostLimiter hosts,
            PriceDetector detector, UrlGuard guard, PriceWatchProperties props) {
        this.guard = guard;
        this.detector = detector;
        this.claimer = claimer;
        this.targets = targets;
        this.pollService = pollService;
        this.hosts = hosts;
        this.batchSize = props.scheduler().batchSize();
        this.workers = props.scheduler().workers();
        this.freeWorkers = new Semaphore(workers);
        AtomicInteger n = new AtomicInteger();
        this.pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "poll-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        requireLeaseOutlastsPoll(props);
    }

    /**
     * A poll that outlives its lease is fenced out, retried by another instance, fenced out again:
     * a livelock that looks like "lost lease" warnings and no saved polls. So refuse to start if
     * the worst-case poll could reach the lease. Worst case: robots.txt and then the page, each cut
     * off at the deadline (connect included), then a render (waiting for a slot, then running),
     * plus a margin for the database.
     */
    static void requireLeaseOutlastsPoll(PriceWatchProperties props) {
        Duration worst = props.http().deadline().multipliedBy(2).plusSeconds(10);
        if (props.render().enabled()) {
            worst = worst.plus(props.render().timeout().multipliedBy(2));
        }
        if (props.scheduler().lease().compareTo(worst) < 0) {
            throw new IllegalStateException("pricewatch.scheduler.lease " + props.scheduler().lease()
                    + " is shorter than the worst-case poll " + worst + "; results would be fenced out");
        }
    }

    /** @return how many polls were started */
    public int tick() {
        int room = Math.min(batchSize, freeWorkers.availablePermits());
        if (room == 0) {
            return 0;
        }
        int started = 0;
        for (ClaimedJob job : claimer.claim(room, hosts.saturated())) {
            Optional<Target> found = targets.findById(job.targetId());
            if (found.isEmpty()) {
                continue; // deleted since the claim; ON DELETE CASCADE removed the job with it
            }
            Target target = found.get();
            // Only this thread takes worker permits, so after claiming `room` jobs this can't fail.
            // Checked anyway rather than trusted.
            if (!hosts.tryAcquire(target.host())) {
                claimer.release(job); // this instance already has enough in flight to that host
                continue;
            }
            if (!freeWorkers.tryAcquire()) {
                hosts.release(target.host());
                claimer.release(job);
                continue;
            }
            pool.execute(() -> run(job, target));
            started++;
        }
        return started;
    }

    private void run(ClaimedJob job, Target target) {
        try {
            PollOutcome outcome = fetchAndParse(target);
            if (target.imageUrl() == null && outcome.rawResponse() != null) {
                // Targets added through the API, or before pictures existed, get one from their first good page.
                String image = pictureIn(outcome, target);
                if (image != null) {
                    targets.setImageIfMissing(target.id(), image);
                }
            }
            boolean kept = complete(job, outcome);
            log.info("polled target={} outcome={}{}", target.id(), outcome.getClass().getSimpleName(),
                    kept ? "" : " (discarded: lease lost)");
        } catch (RuntimeException e) {
            // Anything that goes wrong with the page is an outcome by now, so this is something else,
            // such as the database being down. Nothing is saved; the lease expires and
            // the job is claimed again, by this instance or another.
            log.error("poll failed unexpectedly for target={}", target.id(), e);
        } finally {
            hosts.release(target.host());
            freeWorkers.release();
        }
    }

    /**
     * Every check leaves a record. A page that trips a bug in reading it would otherwise save nothing:
     * the lease would expire, the check would run and fail again every two minutes, and the product
     * would look healthy all the while.
     */
    private PollOutcome fetchAndParse(Target target) {
        try {
            return pollService.fetchAndParse(target);
        } catch (RuntimeException | StackOverflowError e) {
            log.error("target={} has a page Price Watch can't handle", target.id(), e);
            return PollOutcome.FetchFailure.refused("Price Watch couldn't handle this page (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** The picture is a nicety: failing to find one never costs the price. */
    private String pictureIn(PollOutcome outcome, Target target) {
        try {
            return guard.safePicture(detector.imageOf(outcome.rawResponse(), target.url()));
        } catch (RuntimeException | StackOverflowError e) {
            log.warn("couldn't look for a picture for target={}", target.id(), e);
            return null;
        }
    }

    private boolean complete(ClaimedJob job, PollOutcome outcome) {
        try {
            return claimer.complete(job, outcome);
        } catch (DataIntegrityViolationException e) {
            // The database is up but won't take this result, and it wouldn't next time either.
            // complete() rolled back, so the claim is still ours to finish with a plain failure.
            log.error("target={}: the result couldn't be saved", job.targetId(), e);
            return claimer.complete(job, PollOutcome.FetchFailure.refused("Price Watch couldn't save this page"));
        }
    }

    /** For tests: wait until no polls are in flight. */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        if (freeWorkers.tryAcquire(workers, timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            freeWorkers.release(workers);
            return true;
        }
        return false;
    }

    /** Let in-flight polls finish; anything cut off is retried after its lease expires. */
    @PreDestroy
    void shutdown() throws InterruptedException {
        pool.shutdown();
        // 10 seconds, then interrupt: a check cut short saves nothing, and its job is claimed again
        // once its lease runs out. Waiting longer would make quitting the desktop app slow.
        if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
            pool.shutdownNow();
        }
    }
}
