package dev.pricewatch.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.RawHttp;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/**
 * Plain local web mode (no desktop token): a web page open in your browser must not be able to use
 * this API. Its requests come from this same machine, so only the browser's own headers give it away.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "pricewatch.scheduler.enabled=false")
@Import(PostgresTestConfig.class)
class LocalAccessIT {

    @LocalServerPort
    int port;

    @Test
    void aPageOnAnotherSiteCannotChangeAnything() throws Exception {
        assertThat(RawHttp.send(port, "POST", "/system/pause", Map.of("Sec-Fetch-Site", "cross-site")).status()).isEqualTo(403);
        assertThat(RawHttp.send(port, "POST", "/system/pause", Map.of("Origin", "https://evil.example")).status()).isEqualTo(403);
        assertThat(RawHttp.send(port, "DELETE", "/targets/1", Map.of("Origin", "null")).status()).as("sandboxed frame").isEqualTo(403);
    }

    @Test
    void dnsRebindingIsRefusedByHost() throws Exception {
        assertThat(RawHttp.send(port, "GET", "/targets", Map.of("Host", "evil.example")).status()).isEqualTo(403);
        assertThat(RawHttp.send(port, "GET", "/targets", Map.of("Host", "evil.example:" + port)).status()).isEqualTo(403);
    }

    @Test
    void noOtherSiteCanFrameTheAppAndPicturesCannotPointBackAtThisComputer() throws Exception {
        for (String path : new String[] {"/", "/targets", "/no-such-page"}) {
            var headers = RawHttp.send(port, "GET", path, Map.of()).headers();
            assertThat(headers.get("content-security-policy")).as(path).contains("frame-ancestors 'none'")
                    .contains("img-src 'self' https: data:;");
            assertThat(headers.get("x-frame-options")).isEqualTo("DENY");
        }
    }

    @Test
    void theAppsOwnPagesAndLocalToolsStillWork() throws Exception {
        assertThat(RawHttp.send(port, "POST", "/system/pause", Map.of("Sec-Fetch-Site", "same-origin")).status()).isEqualTo(204);
        assertThat(RawHttp.send(port, "POST", "/system/resume", Map.of("Origin", "http://localhost:" + port)).status()).isEqualTo(204);
        assertThat(RawHttp.send(port, "GET", "/targets", Map.of("Host", "127.0.0.1:" + port)).status()).isEqualTo(200);
        assertThat(RawHttp.send(port, "GET", "/targets", Map.of()).status()).as("curl sends neither header").isEqualTo(200);
    }

    /** Otherwise the browser reuses the old styles for about a day after an update, with the new pages. */
    @Test
    void theBrowserAsksWhetherAPageOrStyleHasChangedBeforeReusingIt() throws Exception {
        for (String path : new String[] {"/", "/add", "/watch/1", "/css/app.css", "/js/common.js"}) {
            var first = RawHttp.send(port, "GET", path, Map.of());
            assertThat(first.status()).as(path).isEqualTo(200);
            assertThat(first.headers().get("cache-control")).as(path).isEqualTo("no-cache");
        }
        String changed = RawHttp.send(port, "GET", "/css/app.css", Map.of()).headers().get("last-modified");
        assertThat(RawHttp.send(port, "GET", "/css/app.css", Map.of("If-Modified-Since", changed)).status())
                .as("nothing is sent twice").isEqualTo(304);
    }
}
