package dev.pricewatch.poll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pricewatch.TestProps;
import java.net.InetAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** The SSRF guard, with the address check on, as in production. */
class UrlGuardTest {

    final UrlGuard guard = new UrlGuard(TestProps.strict());

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1/",            // this machine
            "http://localhost:5432/",       // the database
            "http://169.254.169.254/latest/meta-data/", // cloud credentials
            "http://10.0.0.1/", "http://172.16.5.4/", "http://192.168.1.1/", // home and office networks
            "http://100.64.0.1/",           // carrier-grade NAT
            "http://0.0.0.0/",
            "http://[::1]/", "http://[fd00::1]/", "http://[::ffff:127.0.0.1]/",
    })
    void internalAddressesAreRefused(String url) {
        assertThatThrownBy(() -> guard.check(url)).isInstanceOf(UrlGuard.BlockedUrlException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///etc/passwd", "ftp://example.com/", "gopher://x/", "http://user:pw@example.com/"})
    void otherSchemesAndCredentialsAreRefused(String url) {
        assertThatThrownBy(() -> guard.check(url)).isInstanceOf(UrlGuard.BlockedUrlException.class);
    }

    /** Found in review: a shop's picture address pointing at this computer made the browser send the app's cookie there. */
    @Test
    void aPictureOnAPrivateAddressIsDropped() {
        assertThat(guard.safePicture("http://127.0.0.1:47810/x.png")).isNull();
        assertThat(guard.safePicture("https://192.168.1.1/x.png")).isNull();
        assertThat(guard.safePicture("javascript:alert(1)")).isNull();
        assertThat(guard.safePicture(" ")).isNull();
        assertThat(guard.safePicture(null)).isNull();
        assertThat(guard.safePicture("https://93.184.215.14/x.png")).isEqualTo("https://93.184.215.14/x.png");
    }

    /** Offline, this is what every check hits. As a refusal it was never tried again until the next interval. */
    @Test
    void aNameThatCannotBeLookedUpIsANetworkFailureNotARefusal() {
        assertThatThrownBy(() -> new PageFetcher(TestProps.strict(), guard).get("https://shop.invalid/a"))
                .isInstanceOf(java.net.UnknownHostException.class);
    }

    @Test
    void publicAddressesPass() throws Exception {
        assertThat(UrlGuard.isInternal(InetAddress.getByName("93.184.215.14"))).isFalse();
        assertThat(UrlGuard.isInternal(InetAddress.getByName("2606:4700::1111"))).isFalse();
    }

    @Test
    void theTestSwitchOnlySkipsTheAddressCheck() {
        UrlGuard testGuard = new UrlGuard(TestProps.defaults());
        assertThatCode(() -> testGuard.check("http://127.0.0.1:8080/x")).doesNotThrowAnyException();
        assertThatThrownBy(() -> testGuard.check("file:///etc/passwd")).isInstanceOf(UrlGuard.BlockedUrlException.class);
    }
}
