package dev.pricewatch.schedule;

import dev.pricewatch.alert.AlertDispatcher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The heartbeats. @Scheduled holds no schedule of its own: each loop only wakes up and asks a
 * table what's due. Turned off in tests, which call {@link Scheduler#tick()} and
 * {@link AlertDispatcher#dispatch()} by hand.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "pricewatch.scheduler.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfig {

    private final Scheduler scheduler;
    private final AlertDispatcher dispatcher;
    private final Pause pause;

    SchedulingConfig(Scheduler scheduler, AlertDispatcher dispatcher, Pause pause) {
        this.scheduler = scheduler;
        this.dispatcher = dispatcher;
        this.pause = pause;
    }

    // fixedDelay waits for the previous run to finish, so runs can't overlap or pile up. The tick
    // only claims and hands out work, so it's quick; the polls run on the Scheduler's workers.
    @Scheduled(fixedDelayString = "${pricewatch.scheduler.tick}")
    void heartbeat() {
        if (!pause.isPaused()) {
            scheduler.tick();
        }
    }

    @Scheduled(fixedDelayString = "${pricewatch.alert.dispatch-tick}")
    void dispatchAlerts() {
        dispatcher.dispatch();
    }
}
