package dev.pricewatch.poll;

import dev.pricewatch.PriceWatchProperties;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

/**
 * Plain HTTP GET with an overall deadline and a size cap.
 *
 * <p>Why the deadline matters: a read timeout restarts on every byte, so a site sending one byte
 * every 9 seconds never times out. A fetch longer than the job's lease means another instance
 * takes the job over, this result is fenced out, and the same thing happens again: a livelock.
 *
 * <p>How it's enforced, and why this client. Two earlier versions failed in {@code ResilienceIT}:
 * <ul>
 *   <li>Spring's RestClient over HttpURLConnection: closing the response reads the rest of the body
 *       first (to reuse the connection), so a deadline that fired at 2s still waited for the whole
 *       dripping page, and would wait forever for an endless one.
 *   <li>HttpURLConnection with a watchdog calling {@code disconnect()}: that doesn't wake a read
 *       that's blocked on a silent socket, so a site that sends headers and then goes quiet held
 *       the worker until the read timeout.
 * </ul>
 * Here the whole exchange is one future, waited on with the deadline as a hard timeout, and
 * cancelled (which closes the connection) when it passes. The body is collected by a subscriber
 * that gives up as soon as it passes the size cap.
 */
@Component
public class PageFetcher {

    /**
     * @param retryAfter from the Retry-After header, or null
     * @param location from the Location header, or null; redirects are followed before a Page is returned
     */
    public record Page(int status, String body, Duration retryAfter, String location) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** The page was bigger than {@code pricewatch.http.max-body}. Our limit, not the site's fault. */
    public static class TooLargeException extends IOException {
        TooLargeException(long limit) {
            super("response larger than " + limit + " bytes");
        }
    }

    /** {@link UrlGuard} refused the address, or an address a redirect led to. Our rule, not the site's fault. */
    public static class BlockedException extends IOException {
        BlockedException(String message) {
            super(message);
        }
    }

    /** The whole fetch took longer than {@code pricewatch.http.deadline}. */
    public static class DeadlineExceededException extends IOException {
        DeadlineExceededException(Duration deadline) {
            super("fetch took longer than " + deadline);
        }
    }

    private static final int MAX_REDIRECTS = 5;
    /** However long a site asks us to wait, look again after a day. Also keeps the arithmetic in range. */
    static final Duration MAX_RETRY_AFTER = Duration.ofDays(1);

    private final HttpClient client;
    private final UrlGuard guard;
    private final String userAgent;
    private final Duration headersTimeout;
    private final Duration deadline;
    private final long maxBytes;
    private final Clock clock = Clock.systemUTC();

    public PageFetcher(PriceWatchProperties props, UrlGuard guard) {
        var http = props.http();
        this.guard = guard;
        this.client = HttpClient.newBuilder()
                .connectTimeout(http.connectTimeout())
                // Followed by hand, below, so every hop goes through the guard: a public page
                // must not be able to redirect us to an internal address.
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.userAgent = http.userAgent();
        this.headersTimeout = http.readTimeout(); // until the response headers arrive
        this.deadline = http.deadline();
        this.maxBytes = http.maxBody().toBytes();
    }

    /**
     * Returns the response whatever its status.
     *
     * @throws TooLargeException, {@link DeadlineExceededException} or {@link BlockedException} for our
     *     own limits; any other IOException for a network failure
     */
    public Page get(String url) throws IOException {
        long giveUpAt = System.nanoTime() + deadline.toNanos();
        URI current = URI.create(url);
        for (int hop = 0; ; hop++) {
            try {
                guard.check(current.toString());
            } catch (UrlGuard.UnknownSiteException e) {
                // Usually this computer is offline. As a refusal it would look like the address's
                // fault, and wouldn't be tried again soon.
                throw new UnknownHostException(current.getHost());
            } catch (UrlGuard.BlockedUrlException e) {
                throw new BlockedException(e.getMessage());
            }
            Page page = once(current, giveUpAt);
            String location = page.location();
            if (page.status() / 100 != 3 || location == null) {
                return page;
            }
            if (hop == MAX_REDIRECTS) {
                throw new IOException("more than " + MAX_REDIRECTS + " redirects");
            }
            try {
                // Shops send spaces in redirects, and browsers accept them.
                current = current.resolve(location.strip().replace(" ", "%20"));
            } catch (IllegalArgumentException e) {
                throw new IOException("the site redirected to an address that isn't valid");
            }
        }
    }

    private Page once(URI uri, long giveUpAtNanos) throws IOException {
        long remaining = giveUpAtNanos - System.nanoTime();
        if (remaining <= 0) {
            throw new DeadlineExceededException(deadline);
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(headersTimeout)
                .header("User-Agent", userAgent)
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> exchange =
                client.sendAsync(request, info -> new CappedBody(maxBytes));
        try {
            HttpResponse<String> res = exchange.get(remaining, TimeUnit.NANOSECONDS);
            return new Page(res.statusCode(), res.body(),
                    retryAfter(res.headers().firstValue("Retry-After").orElse(null)),
                    res.headers().firstValue("Location").orElse(null));
        } catch (TimeoutException e) {
            exchange.cancel(true); // closes the connection
            throw new DeadlineExceededException(deadline);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // HttpClient wraps the real cause (ConnectException and so on) one level down.
            while (cause instanceof IOException io && io.getMessage() == null && io.getCause() instanceof IOException inner) {
                cause = inner;
            }
            throw cause instanceof IOException io ? io : new IOException(cause);
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while fetching " + uri);
        }
    }

    /** Collects the body as UTF-8, failing as soon as it passes the cap rather than after reading it all. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<String> {

        private final long max;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private Flow.Subscription subscription;

        CappedBody(long max) {
            this.max = max;
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer b : buffers) {
                if (bytes.size() + b.remaining() > max) {
                    subscription.cancel();
                    result.completeExceptionally(new TooLargeException(max));
                    return;
                }
                byte[] chunk = new byte[b.remaining()];
                b.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toString(StandardCharsets.UTF_8));
        }
    }

    /**
     * A failure in words a person can act on. Java's network exceptions often have no message at
     * all (a refused connection is just "null"), which is what used to reach the UI.
     */
    public static String describe(IOException e) {
        String detail = e.getMessage() == null || e.getMessage().isBlank() ? null : e.getMessage();
        return switch (e) {
            case java.net.ConnectException c -> "the site refused the connection";
            case java.net.http.HttpConnectTimeoutException t -> "the site didn't answer in time";
            case java.net.http.HttpTimeoutException t -> "the site took too long to start answering";
            case java.net.UnknownHostException u -> "couldn't find a site with that name";
            case java.nio.channels.ClosedChannelException c -> "the connection closed before the page arrived";
            case java.io.EOFException eof -> "the connection closed before the page arrived";
            case javax.net.ssl.SSLException ssl -> "the site's secure connection failed" + (detail == null ? "" : " (" + detail + ")");
            default -> detail != null ? detail : e.getClass().getSimpleName();
        };
    }

    /** Retry-After is either whole seconds or an HTTP date. Anything unreadable is ignored. At most a day. */
    Duration retryAfter(String header) {
        Duration asked = readRetryAfter(header);
        return asked != null && asked.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : asked;
    }

    private Duration readRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.trim();
        try {
            long seconds = Long.parseLong(value);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException notSeconds) {
            try {
                Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration d = Duration.between(clock.instant(), at);
                return d.isNegative() ? Duration.ZERO : d;
            } catch (DateTimeParseException neither) {
                return null;
            }
        }
    }
}
