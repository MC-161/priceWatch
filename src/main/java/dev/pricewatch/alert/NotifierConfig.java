package dev.pricewatch.alert;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.desktop.DesktopInbox;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Where alerts go: ntfy if phone alerts are on (see PhoneAlerts), the desktop app when running inside it, both when both,
 * and the log when neither.
 */
@Configuration(proxyBeanMethods = false)
class NotifierConfig {

    @Bean
    Notifier notifier(PhoneAlerts phone, PriceWatchProperties props, DesktopInbox desktop) {
        Notifier computer = props.desktop().tokenRequired() ? new OnThisComputer(desktop) : null;
        return new Current(phone, computer);
    }

    /** Worked out for each alert, because phone alerts can be turned on or off while the app runs. */
    record Current(PhoneAlerts phone, Notifier computer) implements Notifier {
        @Override
        public Notifier now() {
            List<Notifier> targets = new ArrayList<>();
            phone.notifier().ifPresent(targets::add);
            if (computer != null) {
                targets.add(computer);
            }
            return switch (targets.size()) {
                case 0 -> new LogNotifier();
                case 1 -> targets.getFirst();
                default -> new AllNotifiers(targets);
            };
        }

        @Override
        public void send(Alert alert) {
            now().send(alert);
        }

        @Override
        public String place() {
            return now().place();
        }
    }

    record OnThisComputer(DesktopInbox inbox) implements Notifier {
        @Override
        public void send(Alert alert) {
            inbox.deliver(alert);
        }

        @Override
        public String place() {
            return "computer";
        }
    }

    /**
     * Sends to every receiver; any failure throws, so the outbox retries. A retry reaches receivers
     * that already have it again, and each one deduplicates by the alert id (ntfy's sequence id,
     * the desktop app's shown list). So "all or retry" never shows anything twice.
     */
    record AllNotifiers(List<Notifier> targets) implements Notifier {
        @Override
        public String place() {
            return targets.stream().map(Notifier::place).sorted().collect(Collectors.joining("+"));
        }

        @Override
        public void send(Alert alert) {
            RuntimeException first = null;
            for (Notifier n : targets) {
                try {
                    n.send(alert);
                } catch (RuntimeException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }
}
