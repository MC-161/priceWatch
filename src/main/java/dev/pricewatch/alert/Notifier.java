package dev.pricewatch.alert;

/** Delivers one alert. Behind an interface so tests can use a fake phone. */
public interface Notifier {

    /**
     * Must throw if delivery isn't confirmed. Returning normally marks the alert sent. A send
     * that times out may still have arrived, so the caller retries, and the receiver deduplicates.
     */
    void send(Alert alert);

    /**
     * What to use for one alert. Where alerts go can change while the app runs, and the place recorded
     * must be the place this alert was sent to.
     */
    default Notifier now() {
        return this;
    }

    /** Where it goes, so the app can say "Sent" only when someone could have seen it. */
    default String place() {
        return "phone";
    }
}
