package dev.pricewatch.poll;

import dev.pricewatch.price.PriceParser;
import dev.pricewatch.source.RobotsPolicy;
import dev.pricewatch.target.Target;
import java.io.IOException;
import org.springframework.stereotype.Service;

/**
 * Fetch and parse: everything about a poll that happens off the database. Deliberately no
 * transaction and no writes. Saving the result is {@code JobClaimer.complete}, which first checks
 * this attempt still owns the job.
 */
@Service
public class PollService {

    private final PageFetcher fetcher;
    private final PriceParser parser;
    private final RobotsPolicy robots;
    private final PageRenderer renderer;

    public PollService(PageFetcher fetcher, PriceParser parser, RobotsPolicy robots, PageRenderer renderer) {
        this.fetcher = fetcher;
        this.parser = parser;
        this.robots = robots;
        this.renderer = renderer;
    }

    public PollOutcome fetchAndParse(Target target) {
        switch (robots.check(target.url())) {
            case RobotsPolicy.Verdict.Disallowed d -> {
                return PollOutcome.FetchFailure.refused("disallowed by robots.txt");
            }
            case RobotsPolicy.Verdict.Blocked b -> {
                return PollOutcome.FetchFailure.refused(b.reason());
            }
            case RobotsPolicy.Verdict.Unreachable u -> {
                return PollOutcome.FetchFailure.network(u.reason());
            }
            case RobotsPolicy.Verdict.Allowed a -> {
            }
        }

        PageFetcher.Page page;
        try {
            page = fetcher.get(target.url());
        } catch (PageFetcher.TooLargeException | PageFetcher.BlockedException e) {
            return PollOutcome.FetchFailure.refused(e.getMessage());
        } catch (IOException e) {
            return PollOutcome.FetchFailure.network(PageFetcher.describe(e));
        }
        if (!page.ok()) {
            return PollOutcome.FetchFailure.http(page.status(), page.body(), page.retryAfter());
        }
        var check = RobotCheck.in(page.body());
        if (check.isPresent()) {
            // Counts against the site: backing off is the polite answer to "are you a robot?"
            return new PollOutcome.FetchFailure(check.get(), page.status(), page.body(), null, true);
        }
        var price = parser.parse(page.body(), target.selector(), target.threshold().currency());
        if (price.isPresent()) {
            return new PollOutcome.Success(price.get(), page.status(), page.body());
        }
        String notFound = parser.otherCurrency(page.body(), target.selector(), target.threshold().currency())
                .map(c -> "the page shows its price in " + c + ", not " + target.threshold().currency())
                .orElse("no price at selector " + target.selector());
        if (!renderer.available()) {
            return new PollOutcome.ParseFailure(notFound, page.status(), page.body());
        }
        // The price may be drawn by JavaScript: the page as sent was fine, so look at it rendered.
        // The plain fetch above still did its job: status codes, Retry-After and robot checks.
        return rendered(target, page, notFound);
    }

    private PollOutcome rendered(Target target, PageFetcher.Page page, String notFound) {
        int status = page.status();
        String html;
        try {
            html = renderer.render(target.url());
        } catch (PageFetcher.TooLargeException | PageFetcher.BlockedException e) {
            return PollOutcome.FetchFailure.refused(e.getMessage());
        } catch (IOException e) {
            // Our browser's trouble, not the site's: no backoff, and the plain page's verdict stands.
            return new PollOutcome.ParseFailure(notFound + " (rendering failed: " + e.getMessage() + ")", status, page.body());
        }
        var check = RobotCheck.in(html);
        if (check.isPresent()) {
            return new PollOutcome.FetchFailure(check.get(), status, html, null, true);
        }
        return parser.parse(html, target.selector(), target.threshold().currency())
                .<PollOutcome>map(price -> new PollOutcome.Success(price, status, html))
                .orElseGet(() -> new PollOutcome.ParseFailure(notFound + ", even after rendering the page", status, html));
    }
}
