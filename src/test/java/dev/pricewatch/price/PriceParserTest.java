package dev.pricewatch.price;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Currency;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PriceParserTest {

    private static final Currency GBP = Currency.getInstance("GBP");
    private final PriceParser parser = new PriceParser();

    @Test
    void parsesFormattedPrice() {
        String html = "<span class='price'>£1,299.99</span>";
        assertThat(parser.parse(html, ".price", GBP)).contains(Money.of("1299.99", "GBP"));
    }

    @Test
    void prefersContentAttribute() {
        String html = "<meta itemprop='price' content='49.00'><span>was £60</span>";
        assertThat(parser.parse(html, "[itemprop=price]", GBP)).contains(Money.of("49", "GBP"));
    }

    @Test
    void readsThePageProductDataWithAJsonLdSelector() {
        String html = "<script type='application/ld+json'>{\"@type\":\"Product\",\"offers\":{\"price\":\"77.49\"}}</script><div id=app></div>";
        assertThat(parser.parse(html, "json-ld:[@type=Product]/offers/price", GBP)).contains(Money.of("77.49", "GBP"));
        assertThat(parser.parse(html, "json-ld:[@type=Offer]/price", GBP)).isEmpty();
    }

    @Test
    void zeroOrTextInProductDataIsRefusedLikeAnyOtherBadPrice() {
        String html = "<script type='application/ld+json'>[{\"name\":\"a\",\"price\":0},{\"name\":\"b\",\"price\":\"call us\"}]</script>";
        assertThat(parser.parse(html, "json-ld:[name=a]/price", GBP)).isEmpty();
        assertThat(parser.parse(html, "json-ld:[name=b]/price", GBP)).isEmpty();
    }

    @Test
    void brokenSelectorIsEmptyNotZero() {
        String html = "<span class='price'>£49.99</span>";
        assertThat(parser.parse(html, ".does-not-exist", GBP)).isEmpty();
    }

    @Test
    void nonNumericTextIsEmptyNotZero() {
        String html = "<span class='price'>Out of stock</span>";
        assertThat(parser.parse(html, ".price", GBP)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "£1299.99   | 1299.99",
            "£4999      | 4999",
            "£1000      | 1000",
            "12345.00   | 12345",
            "£1,299.99  | 1299.99",
            "£1,234,567 | 1234567",
            "£1,299     | 1299",
            "49.99      | 49.99",
            "£5         | 5",
            "49.99 GBP  | 49.99",
            "Now £49.99.| 49.99",
            "£49.99 was £60 | 49.99",
            "1.50000    | 1.5",
    })
    void readsTheWholeNumber(String text, String expected) {
        assertThat(parse(text)).contains(Money.of(expected, "GBP"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1.299,99",     // European: would otherwise read as £1.30
            "1.299",        // could be 1299 or 1.299, so refuse to guess
            "1 299,99",     // French: would otherwise read as £1
            "1\u00A0299",   // the same, with a non-breaking space
            "1,29",         // decimal comma
            "12,34,567",    // malformed grouping
            "£0",
            "£0.00",
            "1.23456",      // more decimals than NUMERIC(19,4) holds
            "1234567890123456", // more whole digits than NUMERIC(19,4) holds
    })
    void refusesAnythingItCantReadWithCertainty(String text) {
        assertThat(parse(text)).isEmpty();
    }

    /** Found in review: the first digits used to win, so "-15% £84.99" was £15 and sent a false alert. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "-15% £84.99              | 84.99",
            "Save £20 Now £79         | 79",
            "Save 20% - now £79.00    | 79",
            "Was £120.00 Now £84.99   | 84.99",
            "£84.99 (save 15%)        | 84.99",
            "£84.99 inc 20% VAT       | 84.99",
            "£78.49£78 49             | 78.49",
            "4 in stock £84.99        | 84.99",
            "84.99 GBP RRP 99.99 GBP  | 84.99",
            "£24.99 £2.50 per 100ml   | 24.99",
    })
    void badgesAndOtherAmountsAreNotThePrice(String text, String expected) {
        assertThat(parse(text)).contains(Money.of(expected, "GBP"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "15%", "Save 15%", "£5 off", "Save £20", "Was £99.99", "2 for £30", "3 x £10", "£10 per month", "£4.99/month",
            "£10 - £20",            // a range isn't a price
            "£49 99",               // small pence beside the pounds
            "£1\u202F299.99", "£1'299.00", "1\u202F299.99 GBP",
            "49.99 3 reviews",      // two numbers and nothing to say which
    })
    void refusesAmountsThatAreNotTheWholePrice(String text) {
        assertThat(parse(text)).isEmpty();
    }

    @Test
    void anotherCurrencyIsRefusedAndExplained() {
        for (String text : java.util.List.of("$84.99", "US$84.99", "€84.99", "84.99 EUR")) {
            assertThat(parse(text)).as(text).isEmpty();
        }
        assertThat(parser.otherCurrency("<b>€84.99</b>", "b", GBP)).contains("EUR");
        assertThat(parser.otherCurrency("<b>£84.99</b>", "b", GBP)).isEmpty();
        assertThat(parser.parse("<b>$84.99</b>", "b", Currency.getInstance("AUD"))).contains(Money.of("84.99", "AUD"));

        String data = "<script type='application/ld+json'>{\"@type\":\"Product\",\"offers\":{\"priceCurrency\":\"USD\",\"price\":\"84.99\"}}</script>";
        assertThat(parser.parse(data, "json-ld:[@type=Product]/offers/price", GBP)).isEmpty();
        assertThat(parser.otherCurrency(data, "json-ld:[@type=Product]/offers/price", GBP)).contains("USD");
        String microdata = "<p itemscope><meta itemprop=priceCurrency content=USD><b itemprop=price content=84.99></b></p>";
        assertThat(parser.parse(microdata, "[itemprop=price]", GBP)).isEmpty();
    }

    @Test
    void invalidSelectorIsEmptyRatherThanAnException() {
        assertThat(parser.parse("<span>£5</span>", "[[", GBP)).isEmpty();
    }

    private Optional<Money> parse(String text) {
        return parser.parse("<span class='price'>" + text + "</span>", ".price", GBP);
    }
}
