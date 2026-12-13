package dev.pricewatch;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/**
 * Everything under {@code pricewatch.*}. Validated at startup: a misspelled key binds as null or
 * 0 rather than failing, so the constraints turn "silently polls nothing" into "won't start".
 */
@Validated
@ConfigurationProperties(prefix = "pricewatch")
public record PriceWatchProperties(
        @NotBlank String instanceId,
        @Valid @NotNull Http http,
        @Valid @NotNull Render render,
        @Valid @NotNull Scheduler scheduler,
        @Valid @NotNull Source source,
        @Valid @NotNull Alert alert,
        @Valid @NotNull Web web,
        @Valid @NotNull Desktop desktop) {

    /**
     * @param allowedHosts Host header values accepted besides localhost, 127.0.0.1 and [::1], for
     *     when the server is reached by another name. Any other Host is refused: that stops a web page
     *     on another domain using DNS rebinding to reach this API through the browser.
     */
    public record Web(@NotNull List<String> allowedHosts) {
    }

    /**
     * Settings for running inside the desktop app, which sets them when it starts the backend.
     *
     * @param token a secret made fresh at each launch. When set, every API call must carry it, so no
     *     other program or web page on this computer can use the API. Empty outside the desktop app.
     * @param readyProof another secret, made fresh at each launch. The backend shows it to anyone who asks,
     *     once it's running. The desktop app checks it before sending the token, so a program that took
     *     the port first, and so never knew it, isn't given the token.
     * @param dataDir where the embedded database keeps its files
     */
    public record Desktop(String token, String dataDir, String readyProof) {
        public boolean tokenRequired() {
            return token != null && !token.isBlank();
        }
    }

    /**
     * @param deadline the whole fetch, connect to last byte. The read timeout alone isn't one:
     *     it restarts on every byte, so a site that drips slowly could outlast the lease.
     * @param maxBody responses larger than this are refused rather than read into memory
     * @param allowPrivateAddresses turns off the SSRF address check; for tests against local stubs only
     */
    public record Http(@NotBlank String userAgent, @NotNull Duration connectTimeout, @NotNull Duration readTimeout,
                       @NotNull Duration deadline, @NotNull DataSize maxBody, boolean allowPrivateAddresses) {
    }

    /**
     * Showing a page in a real browser, for shops that draw the price with JavaScript and don't put
     * it in the page's product data either. Uses the computer's own Chrome, Edge, Chromium or Brave.
     *
     * @param enabled off: pages are only ever read as the server sends them
     * @param browser path to the browser to use; empty: look in the usual places
     * @param timeout the whole render, start to page dump. Waiting for a free slot gets the same again.
     * @param maxConcurrent renders at once on this instance; each is a browser process
     */
    public record Render(boolean enabled, String browser, @NotNull Duration timeout, @Min(1) int maxConcurrent) {
    }

    /**
     * @param batchSize most jobs claimed per tick
     * @param workers poll threads. A tick never claims more jobs than there are free workers,
     *     because a claimed job waiting in a queue is burning its lease.
     * @param lease how long a claim lasts. Must outlast the longest possible poll: checked in
     *     {@link dev.pricewatch.schedule.Scheduler}.
     */
    public record Scheduler(boolean enabled, @NotNull Duration tick, @Min(1) int batchSize, @Min(1) int workers,
                            @NotNull Duration lease) {
    }

    /**
     * @param maxConcurrentPerHost polls in flight to one host from this instance
     * @param breakerThreshold consecutive source failures that open the breaker
     */
    public record Source(@Min(1) int maxConcurrentPerHost, @Min(1) int breakerThreshold,
                         @NotNull Duration backoffBase, @NotNull Duration backoffCap,
                         @NotNull Duration breakerCooldown, @NotNull Duration robotsCacheFor) {
    }

    /**
     * @param rearmBand once fired, the price must rise this fraction above the threshold to re-arm
     * @param maxAttempts sends before an outbox row is given up on and flagged
     */
    public record Alert(@NotNull @DecimalMin("0") BigDecimal rearmBand, @NotNull Duration dispatchTick,
                        @Min(1) int dispatchBatch, @Min(1) int maxAttempts, @NotNull Duration sendLease,
                        @Valid @NotNull Ntfy ntfy) {
    }

    /** {@code topic} empty means alerts are logged, not sent. */
    public record Ntfy(@NotBlank String baseUrl, String topic) {
    }
}
