package dev.pricewatch.alert;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.desktop.DesktopInbox;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Where alerts go: ntfy if a topic is set, the desktop app when running inside it, both when both,
 * and the log when neither.
 */
@Configuration(proxyBeanMethods = false)
class NotifierConfig {

    @Bean
    Notifier notifier(RestClient.Builder builder, PriceWatchProperties props, DesktopInbox desktop) {
        var ntfy = props.alert().ntfy();
        List<Notifier> targets = new ArrayList<>();
        if (ntfy.topic() != null && !ntfy.topic().isBlank()) {
            targets.add(new NtfyNotifier(builder, ntfy.baseUrl(), ntfy.topic()));
        }
        if (props.desktop().tokenRequired()) {
            targets.add(new OnThisComputer(desktop));
        }
        return switch (targets.size()) {
            case 0 -> new LogNotifier();
            case 1 -> targets.getFirst();
            default -> new AllNotifiers(targets);
        };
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
