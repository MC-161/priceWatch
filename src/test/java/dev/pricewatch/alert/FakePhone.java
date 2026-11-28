package dev.pricewatch.alert;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Behaves like ntfy plus a phone: every send is an attempt, and a resend with the same id
 * replaces the notification rather than adding one. So {@code shown} is what the user sees.
 */
public class FakePhone implements Notifier {

    public final List<UUID> attempts = new CopyOnWriteArrayList<>();
    public final Set<UUID> shown = ConcurrentHashMap.newKeySet();
    public final List<Alert> received = new CopyOnWriteArrayList<>();
    /** Sends left that arrive but then fail, like a timeout after delivery. */
    public final AtomicInteger arriveThenFail = new AtomicInteger();
    /** Sends left that fail without arriving, like ntfy being down. */
    public final AtomicInteger failWithoutArriving = new AtomicInteger();

    @Override
    public void send(Alert a) {
        if (failWithoutArriving.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("ntfy unreachable");
        }
        attempts.add(a.id());
        shown.add(a.id());
        received.add(a);
        if (arriveThenFail.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("timed out waiting for ntfy's response");
        }
    }

    public void reset() {
        attempts.clear();
        shown.clear();
        received.clear();
        arriveThenFail.set(0);
        failWithoutArriving.set(0);
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {
        @Bean
        @Primary
        FakePhone fakePhone() {
            return new FakePhone();
        }
    }
}
