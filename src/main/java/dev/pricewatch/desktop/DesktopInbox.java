package dev.pricewatch.desktop;

import dev.pricewatch.alert.Alert;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Alerts on their way to the desktop app, which is one more place alerts are delivered, next to
 * ntfy. NotifierConfig wraps {@link #deliver} as a Notifier.
 *
 * <p>The outbox already gives at-least-once delivery, so this only has to hold to the same
 * contract as any notifier: return when delivery is confirmed, throw when it isn't. The desktop
 * app collects pending alerts with a long poll, shows each one, and confirms it. If it doesn't
 * confirm within {@link #CONFIRM_WITHIN}, {@link #deliver} throws and the outbox retries later. The
 * app deduplicates by alert id, so a retry never shows the same notification twice: the same idea as
 * ntfy's sequence id.
 */
@Component
public class DesktopInbox implements SmartLifecycle {

    static final Duration CONFIRM_WITHIN = Duration.ofSeconds(10);

    private record Pending(Alert alert, CompletableFuture<Void> confirmed) {
    }

    private final Object lock = new Object();
    private final Map<UUID, Pending> pending = new LinkedHashMap<>(); // guarded by lock
    private boolean running; // guarded by lock

    public void deliver(Alert a) {
        Pending p;
        synchronized (lock) {
            p = pending.computeIfAbsent(a.id(), id -> new Pending(a, new CompletableFuture<>()));
            lock.notifyAll();
        }
        try {
            p.confirmed().get(CONFIRM_WITHIN.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // Not confirmed: forget it here. The outbox owns retrying, and will deliver it again.
            synchronized (lock) {
                pending.remove(a.id(), p);
            }
            throw new IllegalStateException("the desktop app didn't confirm the notification");
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for the desktop app");
        }
    }

    /** Alerts waiting to be shown, waiting up to {@code max} for one to arrive (a long poll). */
    public List<Alert> await(Duration max) throws InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        synchronized (lock) {
            while (pending.isEmpty() && running) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return List.of();
                }
                TimeUnit.NANOSECONDS.timedWait(lock, left);
            }
            List<Alert> out = new ArrayList<>();
            pending.values().forEach(p -> out.add(p.alert()));
            return out;
        }
    }

    // On shutdown, end any open long poll at once. Without this, graceful shutdown waited the full
    // shutdown timeout for it on every quit (found in review: quitting took 11 seconds).
    // Stops early: before the web server's graceful shutdown, which waits for open requests.

    @Override
    public void start() {
        synchronized (lock) {
            running = true;
        }
    }

    @Override
    public void stop() {
        synchronized (lock) {
            running = false;
            lock.notifyAll();
        }
    }

    @Override
    public boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    /** The desktop app has shown it. */
    public void confirm(UUID id) {
        Pending p;
        synchronized (lock) {
            p = pending.remove(id);
        }
        if (p != null) {
            p.confirmed().complete(null);
        }
    }
}
