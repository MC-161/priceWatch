package dev.pricewatch.poll;

import dev.pricewatch.PriceWatchProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Shows a page in the computer's own Chrome-family browser, headless, and returns the page as it
 * stands once its scripts have run: for shops that draw the price with JavaScript.
 *
 * <p>Only a fallback. Reading the HTML as sent is faster and lighter, and most JavaScript shops put
 * the price in their product data anyway (see {@link dev.pricewatch.price.StructuredData}). So it
 * runs only when that finds nothing.
 *
 * <p>The browser is honest about what it is: its own headless user agent, no disguises, and
 * robots.txt has already been checked. A robot check it's shown is treated like any other.
 *
 * <p>Known limit: the SSRF guard checks the address before the browser opens it, but redirects
 * inside the browser aren't checked hop by hop as {@link PageFetcher} does. The browser's own
 * private-network protections still apply to what a page loads, and the server only listens on
 * this machine. Turn rendering off ({@code PRICEWATCH_RENDER=false}) where that matters.
 */
@Component
public class PageRenderer {

    private static final Logger log = LoggerFactory.getLogger(PageRenderer.class);

    /** The browser started but gave nothing usable back, or took too long. */
    public static class RenderException extends IOException {
        RenderException(String message) {
            super(message);
        }
    }

    private final PriceWatchProperties.Render settings;
    private final UrlGuard guard;
    private final long maxBody;
    private final Semaphore slots;
    private final Optional<Path> browser;

    public PageRenderer(PriceWatchProperties props, UrlGuard guard) {
        this.settings = props.render();
        this.guard = guard;
        this.maxBody = props.http().maxBody().toBytes();
        this.slots = new Semaphore(settings.maxConcurrent());
        this.browser = settings.enabled() ? findBrowser(settings.browser()) : Optional.empty();
        if (settings.enabled()) {
            log.info(browser.map(b -> "pages drawn by JavaScript will be rendered with " + b)
                    .orElse("no Chrome, Edge, Chromium or Brave found: pages drawn by JavaScript can't be rendered"));
        }
    }

    public boolean available() {
        return browser.isPresent();
    }

    /**
     * @return the page's HTML after its scripts have run
     * @throws RenderException if no browser, no free slot in time, a timeout, or an empty result
     */
    public String render(String url) throws IOException {
        if (browser.isEmpty()) {
            throw new RenderException("no browser to render with");
        }
        try {
            guard.check(url);
        } catch (UrlGuard.BlockedUrlException e) {
            throw new PageFetcher.BlockedException(e.getMessage());
        }
        long timeoutMs = settings.timeout().toMillis();
        try {
            if (!slots.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new RenderException("too many pages rendering at once");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RenderException("interrupted");
        }
        Path profile = Files.createTempDirectory("pricewatch-render");
        Process process = null;
        try {
            process = new ProcessBuilder(command(browser.get(), profile, url, timeoutMs))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.getOutputStream().close();
            InputStream out = process.getInputStream();
            CompletableFuture<byte[]> dom = CompletableFuture.supplyAsync(() -> readCapped(out), r -> Thread.ofVirtual().start(r));
            byte[] body = dom.get(timeoutMs, TimeUnit.MILLISECONDS);
            String html = new String(body, StandardCharsets.UTF_8);
            if (html.isBlank()) {
                throw new RenderException("the browser returned an empty page");
            }
            return html;
        } catch (TimeoutException e) {
            throw new RenderException("rendering took longer than " + settings.timeout().toSeconds() + "s");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof UncheckedIOException io && io.getCause() instanceof PageFetcher.TooLargeException big) {
                throw big;
            }
            throw new RenderException("couldn't read the rendered page");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RenderException("interrupted");
        } finally {
            if (process != null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                try {
                    process.waitFor(5, TimeUnit.SECONDS); // so the profile isn't in use while it's deleted
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            slots.release();
            deleteQuietly(profile);
        }
    }

    private static List<String> command(Path browser, Path profile, String url, long timeoutMs) {
        List<String> cmd = new ArrayList<>(List.of(
                browser.toString(),
                "--headless=new",
                "--disable-gpu",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-extensions",
                "--disable-sync",
                "--disable-background-networking",
                "--disable-component-update",
                "--mute-audio",
                "--user-data-dir=" + profile, // a fresh, empty profile: none of the person's cookies or logins
                // Run the page's timers ahead, so a page that fills in its price after a delay is
                // dumped once it has. Leaves time for the browser to start and the page to load.
                "--virtual-time-budget=" + Math.max(1000, timeoutMs / 2),
                "--dump-dom"));
        cmd.add(url);
        return cmd;
    }

    private byte[] readCapped(InputStream in) {
        try (in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            int n;
            while ((n = in.read(chunk)) != -1) {
                if (buf.size() + n > maxBody) {
                    throw new UncheckedIOException(new PageFetcher.TooLargeException(maxBody));
                }
                buf.write(chunk, 0, n);
            }
            return buf.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Optional<Path> findBrowser(String configured) {
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured);
            return Files.isExecutable(p) ? Optional.of(p) : Optional.empty();
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<String> places = new ArrayList<>();
        if (os.contains("mac")) {
            for (String app : List.of("Google Chrome", "Chromium", "Microsoft Edge", "Brave Browser")) {
                places.add("/Applications/" + app + ".app/Contents/MacOS/" + app);
                places.add(System.getProperty("user.home") + "/Applications/" + app + ".app/Contents/MacOS/" + app);
            }
        } else if (os.contains("win")) {
            for (String root : Stream.of(System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)"), System.getenv("LOCALAPPDATA"))
                    .filter(r -> r != null && !r.isBlank()).toList()) {
                places.add(root + "\\Google\\Chrome\\Application\\chrome.exe");
                places.add(root + "\\Microsoft\\Edge\\Application\\msedge.exe"); // on every Windows 10 and 11
                places.add(root + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
            }
        } else {
            String path = Optional.ofNullable(System.getenv("PATH")).orElse("/usr/bin:/usr/local/bin");
            for (String name : List.of("google-chrome", "google-chrome-stable", "chromium", "chromium-browser",
                    "microsoft-edge", "brave-browser")) {
                for (String dir : path.split(java.io.File.pathSeparator)) {
                    places.add(dir + "/" + name);
                }
            }
        }
        return places.stream().map(Path::of).filter(Files::isExecutable).findFirst();
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | UncheckedIOException ignored) {
            // a temp directory; the OS clears it eventually
        }
    }
}
