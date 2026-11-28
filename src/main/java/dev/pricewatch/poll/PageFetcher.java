package dev.pricewatch.poll;

import dev.pricewatch.PriceWatchProperties;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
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

    /** @param retryAfter from the Retry-After header, or null */
    public record Page(int status, String body, Duration retryAfter) {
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

    /** The whole fetch took longer than {@code pricewatch.http.deadline}. */
    public static class DeadlineExceededException extends IOException {
        DeadlineExceededException(Duration deadline) {
            super("fetch took longer than " + deadline);
        }
    }

    private final HttpClient client;
    private final String userAgent;
    private final Duration headersTimeout;
    private final Duration deadline;
    private final long maxBytes;
    private final Clock clock = Clock.systemUTC();

    public PageFetcher(PriceWatchProperties props) {
        var http = props.http();
        this.client = HttpClient.newBuilder()
                .connectTimeout(http.connectTimeout())
                .followRedirects(HttpClient.Redirect.NORMAL)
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
     * @throws TooLargeException or {@link DeadlineExceededException} for our own limits; any other
     *     IOException for a network failure
     */
    public Page get(String url) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(headersTimeout)
                .header("User-Agent", userAgent)
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> exchange =
                client.sendAsync(request, info -> new CappedBody(maxBytes));
        try {
            HttpResponse<String> res = exchange.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
            return new Page(res.statusCode(), res.body(),
                    retryAfter(res.headers().firstValue("Retry-After").orElse(null)));
        } catch (TimeoutException e) {
            exchange.cancel(true); // closes the connection
            throw new DeadlineExceededException(deadline);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof IOException io ? io : new IOException(cause);
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while fetching " + url);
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

    /** Retry-After is either whole seconds or an HTTP date. Anything unreadable is ignored. */
    Duration retryAfter(String header) {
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
