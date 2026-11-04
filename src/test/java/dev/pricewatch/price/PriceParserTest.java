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
            "$ 49.00    | 49",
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

    @Test
    void invalidSelectorIsEmptyRatherThanAnException() {
        assertThat(parser.parse("<span>£5</span>", "[[", GBP)).isEmpty();
    }

    private Optional<Money> parse(String text) {
        return parser.parse("<span class='price'>" + text + "</span>", ".price", GBP);
    }
}
