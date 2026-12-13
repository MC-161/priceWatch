package dev.pricewatch.desktop;

import dev.pricewatch.PriceWatchProperties;
import dev.pricewatch.alert.Alert;
import dev.pricewatch.schedule.Pause;
import dev.pricewatch.target.TargetViews;
import dev.pricewatch.target.TargetViews.TargetView;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * What the desktop app's shell needs from the backend: a summary for the tray, alerts to show as
 * notifications, and a clean way to quit. Only exists when the backend was started by the desktop
 * app (a launch token is set); every call needs that token (see LocalAccessFilter).
 */
@RestController
@RequestMapping("/desktop")
class DesktopController {

    private static final Logger log = LoggerFactory.getLogger(DesktopController.class);

    record Summary(int total, int atYourPrice, int needsALook, boolean paused) {
    }

    /** @param path the page to open when the notification is clicked */
    record Notification(UUID id, String title, String body, String path) {
    }

    private final boolean enabled;
    private final String readyProof;
    private final TargetViews views;
    private final Pause pause;
    private final DesktopInbox notifier;
    private final ApplicationContext context;

    DesktopController(PriceWatchProperties props, TargetViews views, Pause pause, DesktopInbox notifier,
            ApplicationContext context) {
        this.enabled = props.desktop().tokenRequired();
        this.readyProof = props.desktop().readyProof();
        this.views = views;
        this.pause = pause;
        this.notifier = notifier;
        this.context = context;
    }

    /** Needs no token: the desktop app asks this before it sends the token (see PriceWatchProperties.Desktop). */
    @GetMapping(value = "/ready", produces = "text/plain")
    String ready() {
        requireDesktop();
        return readyProof == null ? "" : readyProof;
    }

    @GetMapping("/summary")
    Summary summary() {
        requireDesktop();
        List<TargetView> all = views.all();
        int at = (int) all.stream().filter(t -> t.lastPrice() != null && t.lastPrice().compareTo(t.threshold()) <= 0).count();
        int look = (int) all.stream().filter(t -> !t.attention().isEmpty()).count();
        return new Summary(all.size(), at, look, pause.isPaused());
    }

    /** Long poll: returns as soon as there's something to show, or empty after 25 seconds. */
    @GetMapping("/notifications")
    List<Notification> notifications() throws InterruptedException {
        requireDesktop();
        return notifier.await(Duration.ofSeconds(25)).stream().map(DesktopController::toNotification).toList();
    }

    @PostMapping("/notifications/{id}/shown")
    ResponseEntity<Void> shown(@PathVariable UUID id) {
        requireDesktop();
        notifier.confirm(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * Shut down cleanly, so the embedded database closes properly. The desktop app calls this on
     * Quit, and only falls back to killing the process if this doesn't finish in time.
     */
    @PostMapping("/quit")
    ResponseEntity<Void> quit() {
        requireDesktop();
        log.info("desktop app asked to quit");
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(200); // let this response go out first
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            System.exit(SpringApplication.exit(context, () -> 0));
        }, "desktop-quit");
        t.setDaemon(false);
        t.start();
        return ResponseEntity.accepted().build();
    }

    private static Notification toNotification(Alert a) {
        String name = a.name() == null ? "A product you watch" : a.name();
        return new Notification(a.id(), name + " is at your price",
                "Now " + a.price() + ". Your price was " + a.threshold() + ".", "/watch/" + a.targetId());
    }

    private void requireDesktop() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
