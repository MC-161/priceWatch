package dev.pricewatch;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process HTTP server standing in for a retailer. Tests set what each path returns, and can
 * count how often each path was asked for.
 *
 * <p>Reachable as both {@code 127.0.0.1} and {@code localhost}: to the poller those are two
 * different hosts, which is how the resilience tests get two "sites" from one server.
 */
public class StubSite implements AutoCloseable {

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException, InterruptedException;
    }

    private final HttpServer server;
    private final Map<String, Handler> routes = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    public StubSite() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool()); // slow routes mustn't block the others
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
            try {
                routes.getOrDefault(path, ex -> send(ex, 404, "not found", Map.of())).handle(exchange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    public StubSite respond(String path, int status, String body) {
        return respond(path, status, body, Map.of());
    }

    public StubSite respond(String path, int status, String body, Map<String, String> headers) {
        routes.put(path, ex -> send(ex, status, body, headers));
        return this;
    }

    /** A 200 that sends {@code chunks} bytes, one every {@code gapMillis}: never silent long enough to time out. */
    public StubSite drip(String path, int chunks, long gapMillis) {
        routes.put(path, ex -> {
            ex.sendResponseHeaders(200, 0); // 0 = chunked, length unknown
            OutputStream out = ex.getResponseBody();
            for (int i = 0; i < chunks; i++) {
                out.write('.');
                out.flush();
                Thread.sleep(gapMillis);
            }
        });
        return this;
    }

    /** Sends the headers and one byte, then says nothing for {@code silentMillis}. */
    public StubSite stall(String path, long silentMillis) {
        routes.put(path, ex -> {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write('.');
            ex.getResponseBody().flush();
            Thread.sleep(silentMillis);
        });
        return this;
    }

    public int hits(String path) {
        AtomicInteger n = hits.get(path);
        return n == null ? 0 : n.get();
    }

    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    /** The same server, under a different host name. */
    public String otherHostUrl(String path) {
        return "http://localhost:" + server.getAddress().getPort() + path;
    }

    private static void send(HttpExchange ex, int status, String body, Map<String, String> headers) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        headers.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
