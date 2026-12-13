package dev.pricewatch.web;

import dev.pricewatch.poll.PageFetcher;
import dev.pricewatch.poll.PageRenderer;
import dev.pricewatch.poll.UrlGuard;
import dev.pricewatch.price.Money;
import dev.pricewatch.price.PriceDetector;
import dev.pricewatch.price.PriceParser;
import dev.pricewatch.source.RobotsPolicy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * "Find price": fetch a page once and say what's on it, without saving anything.
 *
 * <p>It goes through the same guard, robots.txt check, deadline and size cap as a real poll, so a
 * page that previews fine will poll fine, and the preview can't be used to reach internal
 * addresses (the SSRF guard runs on every redirect hop too).
 */
@RestController
class PreviewController {

    record PreviewRequest(
            @NotBlank(message = "Enter the page's address")
            @Pattern(regexp = "https?://.+", message = "The address must start with http:// or https://") String url,
            String selector,
            String currency) {
    }

    /**
     * @param selectorResult only when a selector was sent: what it finds
     * @param rendered the prices were only found once the page's JavaScript ran, in a browser
     * @param canRender a browser is available to render pages with
     */
    record PreviewResponse(String url, String title, String currency, BigDecimal structuredPrice, String imageUrl,
                           boolean unavailable, List<PriceDetector.Candidate> candidates, SelectorResult selectorResult,
                           boolean rendered, boolean canRender) {
    }

    record SelectorResult(String selector, BigDecimal price, String message) {
    }

    private final UrlGuard guard;
    private final RobotsPolicy robots;
    private final PageFetcher fetcher;
    private final PriceDetector detector;
    private final PriceParser parser;
    private final PageRenderer renderer;

    PreviewController(UrlGuard guard, RobotsPolicy robots, PageFetcher fetcher, PriceDetector detector, PriceParser parser,
                      PageRenderer renderer) {
        this.guard = guard;
        this.robots = robots;
        this.fetcher = fetcher;
        this.detector = detector;
        this.parser = parser;
        this.renderer = renderer;
    }

    @PostMapping("/targets/preview")
    PreviewResponse preview(@Valid @RequestBody PreviewRequest req) {
        try {
            guard.check(req.url());
        } catch (UrlGuard.BlockedUrlException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        switch (robots.check(req.url())) {
            case RobotsPolicy.Verdict.Disallowed d -> throw refusesTools(
                    "This site's robots.txt asks automated tools not to read that page, so Price Watch won't.");
            case RobotsPolicy.Verdict.Blocked b -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, b.reason());
            case RobotsPolicy.Verdict.Unreachable u -> throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Couldn't reach the site. Check the address, or try again in a minute.");
            case RobotsPolicy.Verdict.Allowed a -> {
            }
        }

        PageFetcher.Page page;
        try {
            page = fetcher.get(req.url());
        } catch (PageFetcher.TooLargeException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "That page is too large to watch.");
        } catch (PageFetcher.BlockedException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (PageFetcher.DeadlineExceededException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "The site took too long to answer. Try again in a minute.");
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Couldn't load the page. Check the address.");
        }
        if (page.status() == 401 || page.status() == 403) {
            throw refusesTools("This shop blocks automated price checks (HTTP " + page.status() + ").");
        }
        if (!page.ok()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, switch (page.status()) {
                case 404, 410 -> "The site says that page doesn't exist (HTTP " + page.status() + ").";
                case 429 -> "The site is asking for fewer requests. Try again later.";
                default -> "The site answered with an error (HTTP " + page.status() + ").";
            });
        }

        if (dev.pricewatch.poll.RobotCheck.in(page.body()).isPresent()) {
            throw refusesTools("This shop showed a robot check instead of the product page, and Price Watch doesn't get around those.");
        }
        String html = page.body();
        PriceDetector.Detection d = detector.detect(html, req.url());
        String currency = Optional.ofNullable(blankToNull(req.currency())).orElse(d.currency());
        String selector = blankToNull(req.selector()) == null ? null : req.selector().strip();
        boolean rendered = false;
        boolean missing = selector != null ? test(html, selector, currency).price() == null : !hasLikelyPrice(d);
        // An out-of-stock page has no price of its own to find, rendered or not.
        if (missing && !d.unavailable() && renderer.available()) {
            // Nothing usable as sent: the price may be drawn by JavaScript. Polls do the same.
            Optional<String> shown = render(req.url());
            if (shown.isPresent()) {
                PriceDetector.Detection r = detector.detect(shown.get(), req.url());
                if (selector != null || hasLikelyPrice(r)) {
                    html = shown.get();
                    d = r;
                    currency = Optional.ofNullable(blankToNull(req.currency())).orElse(d.currency());
                    rendered = true;
                }
            }
        }
        SelectorResult tested = selector == null ? null : test(html, selector, currency);
        return new PreviewResponse(req.url(), d.title(), d.currency(), d.structuredPrice(), guard.safePicture(d.imageUrl()), d.unavailable(),
                d.candidates(), tested, rendered, renderer.available());
    }

    /**
     * The shop doesn't want automated visitors. {@code manual: true} tells the UI to offer tracking
     * the product by hand instead of leaving the person at a dead end.
     */
    private static ResponseStatusException refusesTools(String reason) {
        var e = new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, reason);
        e.getBody().setProperty("manual", true);
        return e;
    }

    /** At least one candidate that isn't flagged as an old price or some other amount. */
    private static boolean hasLikelyPrice(PriceDetector.Detection d) {
        return d.candidates().stream().anyMatch(c -> !c.looksLikeOldPrice() && !c.looksLikeOtherAmount());
    }

    /** The rendered page, or empty to fall back to the page as sent: on any failure, or a robot check. */
    private Optional<String> render(String url) {
        try {
            String html = renderer.render(url);
            return dev.pricewatch.poll.RobotCheck.in(html).isPresent() ? Optional.empty() : Optional.of(html);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private SelectorResult test(String html, String selector, String currency) {
        try {
            PriceParser.validate(selector);
        } catch (IllegalArgumentException e) {
            return new SelectorResult(selector, null, "That isn't a valid CSS selector.");
        }
        Currency c;
        try {
            c = Currency.getInstance(currency == null ? "GBP" : currency);
        } catch (IllegalArgumentException e) {
            return new SelectorResult(selector, null, "Unknown currency: " + currency);
        }
        Optional<Money> price = parser.parse(html, selector, c);
        return price.map(m -> new SelectorResult(selector, m.amount(), null))
                .orElseGet(() -> new SelectorResult(selector, null,
                        "No price found there. Check the selector matches the element with the price in it."));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
