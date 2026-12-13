package dev.pricewatch.desktop;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Shuts the backend down if the desktop app that started it has gone, for example after it crashed
 * or was force-quit. Without this the backend would be left running, still holding the database
 * open, and the next launch couldn't start its own.
 */
@Component
@Profile("desktop")
class ParentWatchdog {

    private static final Logger log = LoggerFactory.getLogger(ParentWatchdog.class);

    ParentWatchdog(ApplicationContext context) {
        Optional<ProcessHandle> parent = Optional.ofNullable(System.getenv("PRICEWATCH_PARENT_PID"))
                .flatMap(pid -> {
                    try {
                        return ProcessHandle.of(Long.parseLong(pid));
                    } catch (NumberFormatException e) {
                        return Optional.empty();
                    }
                });
        if (parent.isEmpty()) {
            return; // started by hand, not by the desktop app
        }
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "parent-watchdog");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            if (!parent.get().isAlive()) {
                log.warn("the desktop app has gone; shutting down");
                timer.shutdown();
                System.exit(SpringApplication.exit(context, () -> 0));
            }
        }, 3, 3, TimeUnit.SECONDS);
    }
}
