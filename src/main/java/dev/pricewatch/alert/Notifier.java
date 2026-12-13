package dev.pricewatch.alert;

/** Delivers one alert. Behind an interface so tests can use a fake phone. */
public interface Notifier {

    /**
     * Must throw if delivery isn't confirmed. Returning normally marks the alert sent. A send
     * that times out may still have arrived, so the caller retries, and the receiver deduplicates.
     */
    void send(Alert alert);

    /** Where it goes, so the app can say "Sent" only when someone could have seen it. */
    default String place() {
        return "phone";
    }
}
