package dev.pricewatch.alert;

import io.nayuki.qrcodegen.QrCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/** Phone alerts, on the Status page. */
@RestController
@RequestMapping("/alerts/phone")
class PhoneAlertsController {

    private static final Logger log = LoggerFactory.getLogger(PhoneAlertsController.class);

    /**
     * @param fixed set by NTFY_TOPIC, so the app can't change it
     * @param connected a test is known to have arrived
     * @param server the ntfy server, such as ntfy.sh
     */
    record PhoneView(boolean on, boolean fixed, boolean connected, String server, String topic, Qr androidQr) {
    }

    /** @param path an SVG path of the dark squares, one unit each, in a {@code size} by {@code size} box */
    record Qr(int size, String path) {
    }

    private final PhoneAlerts phone;

    PhoneAlertsController(PhoneAlerts phone) {
        this.phone = phone;
    }

    @GetMapping
    PhoneView view() {
        return phone.topic()
                .map(t -> new PhoneView(true, phone.isFixed(), phone.isConnected(), phone.server(), t, qr(phone.androidLink(t))))
                .orElseGet(() -> new PhoneView(false, false, false, phone.server(), null, null));
    }

    @PostMapping
    PhoneView turnOn() {
        phone.turnOn();
        return view();
    }

    @DeleteMapping
    ResponseEntity<Void> turnOff() {
        if (phone.isFixed()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "NTFY_TOPIC turns phone alerts on. Remove it and restart to turn them off.");
        }
        phone.turnOff();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/test")
    ResponseEntity<Void> test() {
        NtfyNotifier ntfy = phone.notifier().orElseThrow(
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "Phone alerts are off. Turn them on first."));
        try {
            ntfy.sendTest();
        } catch (RestClientException e) {
            log.warn("test alert not sent: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, switch (e) {
                case RestClientResponseException r when r.getStatusCode().value() == 429 ->
                        phone.server() + " says you've sent too many messages. Try again later.";
                case RestClientResponseException r -> phone.server() + " refused the test (HTTP " + r.getStatusCode().value() + ").";
                case ResourceAccessException r -> "Couldn't reach " + phone.server() + ". Check this computer is online.";
                default -> "Couldn't send the test. Try again in a minute.";
            });
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/confirm")
    ResponseEntity<Void> confirm() {
        phone.confirm();
        return ResponseEntity.noContent().build();
    }

    private static Qr qr(String text) {
        QrCode code = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < code.size; y++) {
            for (int x = 0; x < code.size; x++) {
                if (code.getModule(x, y)) {
                    path.append('M').append(x).append(' ').append(y).append("h1v1h-1z");
                }
            }
        }
        return new Qr(code.size, path.toString());
    }
}
