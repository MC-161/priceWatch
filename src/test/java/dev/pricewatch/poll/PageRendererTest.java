package dev.pricewatch.poll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.pricewatch.StubSite;
import dev.pricewatch.TestProps;
import dev.pricewatch.price.Money;
import dev.pricewatch.price.PriceParser;
import java.time.Duration;
import java.util.Currency;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Runs a real browser when this machine has one; skipped otherwise (as on a bare CI runner). */
class PageRendererTest {

    // The price isn't in the HTML: a script fills it in after a delay, as single-page shops do.
    static final String SCRIPTED = """
            <html><body><h1>Kettle</h1><span class="price"></span>
            <script>setTimeout(() => document.querySelector('.price').textContent = '£42.50', 500)</script>
            </body></html>""";

    final StubSite site = new StubSite();

    @AfterEach
    void stop() {
        site.close();
    }

    private static PageRenderer renderer(Duration timeout) {
        var props = TestProps.rendering("", timeout);
        return new PageRenderer(props, new UrlGuard(props));
    }

    @Test
    void aPriceDrawnByJavaScriptIsThereOnceThePageIsRendered() throws Exception {
        PageRenderer renderer = renderer(Duration.ofSeconds(20));
        assumeTrue(renderer.available(), "no Chrome-family browser on this machine");
        site.respond("/kettle", 200, SCRIPTED);
        PriceParser parser = new PriceParser();
        Currency gbp = Currency.getInstance("GBP");

        assertThat(parser.parse(SCRIPTED, ".price", gbp)).as("as sent, there's nothing to read").isEmpty();
        String html = renderer.render(site.url("/kettle"));
        assertThat(parser.parse(html, ".price", gbp)).contains(Money.of("42.50", "GBP"));
    }

    @Test
    void aPageThatNeverFinishesIsCutOffAtTheTimeout() {
        PageRenderer renderer = renderer(Duration.ofSeconds(4));
        assumeTrue(renderer.available(), "no Chrome-family browser on this machine");
        site.respond("/spin", 200, "<html><body><script>while (true) {}</script></body></html>");

        long start = System.nanoTime();
        assertThatThrownBy(() -> renderer.render(site.url("/spin"))).isInstanceOf(PageRenderer.RenderException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(12));
    }

    @Test
    void withoutABrowserRenderingIsUnavailableAndSaysSo() {
        var props = TestProps.rendering("/nonexistent/chrome", Duration.ofSeconds(5));
        PageRenderer renderer = new PageRenderer(props, new UrlGuard(props));

        assertThat(renderer.available()).isFalse();
        assertThatThrownBy(() -> renderer.render("https://shop.example/x")).isInstanceOf(PageRenderer.RenderException.class);
    }

    @Test
    void theAddressIsCheckedBeforeTheBrowserOpensIt() {
        var props = TestProps.strict();
        var strict = new dev.pricewatch.PriceWatchProperties(props.instanceId(), props.http(),
                new dev.pricewatch.PriceWatchProperties.Render(true, "", Duration.ofSeconds(5), 1),
                props.scheduler(), props.source(), props.alert(), props.web(), props.desktop());
        PageRenderer renderer = new PageRenderer(strict, new UrlGuard(strict));
        assumeTrue(renderer.available(), "no Chrome-family browser on this machine");

        assertThatThrownBy(() -> renderer.render("http://127.0.0.1:9/admin")).isInstanceOf(PageFetcher.BlockedException.class);
    }
}
