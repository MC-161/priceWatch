package dev.pricewatch.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Used when no ntfy topic is configured: the alert goes to the log. It counts as sent, so it isn't
 * retried forever, but it's recorded as {@link #PLACE} and the app says nobody was told. */
public class LogNotifier implements Notifier {

    public static final String PLACE = "log";

    private static final Logger log = LoggerFactory.getLogger(LogNotifier.class);

    @Override
    public String place() {
        return PLACE;
    }

    @Override
    public void send(Alert a) {
        log.info("ALERT {} target={} price={} threshold={} {}", a.id(), a.targetId(), a.price(), a.threshold(), a.url());
    }
}
