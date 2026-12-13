package dev.pricewatch.alert;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Publishes to ntfy (https://ntfy.sh or a self-hosted server).
 *
 * <p>ntfy has no idempotency key: every publish is a new message on the server. What it has is a
 * sequence id. A publish with the same {@code X-Sequence-ID} replaces the earlier notification
 * on subscribed devices, so a retry shows up as one notification, not two. Limit: the server
 * still keeps both messages, and a notification already dismissed may show again. That
 * behaviour is from ntfy's documentation and hasn't been checked against a real phone here.
 *
 * <p>Headers carry the currency code rather than £, to keep them plain ASCII.
 */
public class NtfyNotifier implements Notifier {

    private final RestClient http;
    private final String topic;

    NtfyNotifier(RestClient http, String topic) {
        this.http = http;
        this.topic = topic;
    }

    static RestClient client(RestClient.Builder builder, String baseUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(java.time.Duration.ofSeconds(5));
        factory.setReadTimeout(java.time.Duration.ofSeconds(10));
        return builder.requestFactory(factory).baseUrl(baseUrl).build();
    }

    /** Carries nothing about what's being watched. */
    void sendTest() {
        http.post().uri("/{topic}", topic)
                .header("X-Title", "Price Watch is connected")
                .body("This is a test. Price alerts will arrive here.")
                .retrieve()
                .toBodilessEntity();
    }

    /** HTTP headers must be plain ASCII; a name like "Café lamp" loses its accents rather than the request failing. */
    private static String ascii(String s) {
        String plain = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("[^\\x20-\\x7E]", "");
        return plain.length() > 80 ? plain.substring(0, 77) + "..." : plain;
    }

    @Override
    public void send(Alert a) {
        http.post().uri("/{topic}", topic)
                .header("X-Sequence-ID", a.id().toString())
                .header("X-Title", ascii(a.name() == null ? "Price drop" : a.name()) + ": " + a.price())
                .header("X-Click", a.url())
                .body("Now " + a.price() + ", at or below your " + a.threshold() + " threshold.\n" + a.url())
                .retrieve()
                .toBodilessEntity(); // 4xx and 5xx throw, so the outbox retries
    }
}
