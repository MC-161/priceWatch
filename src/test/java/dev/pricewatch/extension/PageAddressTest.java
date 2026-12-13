package dev.pricewatch.extension;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.price.BigChange;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class PageAddressTest {

    @Test
    void trackingDoesNotMakeItADifferentPage() {
        assertThat(PageAddress.same("https://www.argos.co.uk/product/7694402?clickPR=plp:2:61",
                "https://WWW.argos.co.uk/product/7694402/#reviews")).isTrue();
        assertThat(PageAddress.same("http://shop.example/p?b=2&a=1&utm_source=x", "https://shop.example/p?a=1&b=2")).isTrue();
    }

    @Test
    void anythingThatCouldPickAnotherProductDoes() {
        assertThat(PageAddress.same("https://shop.example/p?variant=red", "https://shop.example/p?variant=blue")).isFalse();
        assertThat(PageAddress.same("https://shop.example/p?variant=red", "https://shop.example/p")).isFalse();
        assertThat(PageAddress.same("https://shop.example/p/1", "https://shop.example/p/12")).isFalse();
        assertThat(PageAddress.same("https://shop.example/P1", "https://shop.example/p1")).as("paths are case-sensitive").isFalse();
        assertThat(PageAddress.same("https://a.example/p", "https://b.example/p")).isFalse();
    }

    @Test
    void cleaningKeepsEverythingElse() {
        assertThat(PageAddress.clean("https://shop.example/p?sku=9&gclid=abc&size=M#top")).isEqualTo("https://shop.example/p?sku=9&size=M");
        assertThat(PageAddress.clean("https://shop.example/p?utm_medium=mail")).isEqualTo("https://shop.example/p");
    }

    @Test
    void bigChangesNeedALook() {
        assertThat(far("60", "29.99")).isTrue();
        assertThat(far("60", "30")).isFalse();
        assertThat(far("60", "120")).isFalse();
        assertThat(far("60", "5999")).isTrue();
    }

    private static boolean far(String last, String now) {
        return BigChange.between(new BigDecimal(last), new BigDecimal(now));
    }
}
