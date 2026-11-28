package dev.pricewatch.alert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Used when no ntfy topic is configured: the alert goes to the log, and still counts as sent. */
public class LogNotifier implements Notifier {

    private static final Logger log = LoggerFactory.getLogger(LogNotifier.class);

    @Override
    public void send(Alert a) {
        log.info("ALERT {} target={} price={} threshold={} {}", a.id(), a.targetId(), a.price(), a.threshold(), a.url());
    }
}
