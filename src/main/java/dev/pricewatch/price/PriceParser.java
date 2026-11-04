package dev.pricewatch.price;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.select.Selector;
import org.springframework.stereotype.Component;

/**
 * Extracts a price from HTML with a CSS selector.
 * Returns empty when the selector matches nothing or the text isn't a price;
 * callers must treat empty as an error, not as zero.
 *
 * <p>A wrong price is worse than no price, because it can fire a false alert.
 * So anything that isn't certainly a price is refused rather than guessed at:
 * zero, ambiguous formats, and values the schema can't store.
 */
@Component
public class PriceParser {

    // The first run of digits and separators, validated as a whole below.
    private static final Pattern TOKEN = Pattern.compile("\\d[\\d.,]*");

    // "1299.99"
    private static final Pattern PLAIN = Pattern.compile("\\d+(?:\\.\\d+)?");

    // "1,299.99"
    private static final Pattern COMMA_GROUPED = Pattern.compile("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?");

    // "1.299" is 1299 in Germany and 1.299 elsewhere.
    private static final Pattern AMBIGUOUS = Pattern.compile("\\d{1,3}\\.\\d{3}");

    // "1 299,99": TOKEN alone would stop at the space and read this as 1.
    private static final Pattern SPACE_GROUPED = Pattern.compile("\\d{1,3}[\\s\\u00A0]\\d{3}(?!\\d)");

    /** Matches NUMERIC(19,4) in the schema. */
    private static final int MAX_WHOLE_DIGITS = 15;

    public Optional<Money> parse(String html, String selector, Currency currency) {
        Element el;
        try {
            el = Jsoup.parse(html).selectFirst(selector);
        } catch (Selector.SelectorParseException e) {
            return Optional.empty();
        }
        if (el == null) {
            return Optional.empty();
        }
        String text = el.hasAttr("content") ? el.attr("content") : el.text();
        return readAmount(text).flatMap(amount -> toMoney(amount, currency));
    }

    private static Optional<BigDecimal> readAmount(String text) {
        Matcher m = TOKEN.matcher(text);
        if (!m.find()) {
            return Optional.empty();
        }
        if (SPACE_GROUPED.matcher(text).region(m.start(), text.length()).lookingAt()) {
            return Optional.empty();
        }
        // A separator at the end is punctuation, as in "Now £49.99."
        String token = m.group().replaceAll("[.,]+$", "");
        if (AMBIGUOUS.matcher(token).matches()) {
            return Optional.empty();
        }
        if (PLAIN.matcher(token).matches() || COMMA_GROUPED.matcher(token).matches()) {
            return Optional.of(new BigDecimal(token.replace(",", "")));
        }
        return Optional.empty();
    }

    private static Optional<Money> toMoney(BigDecimal amount, Currency currency) {
        if (amount.signum() <= 0 || amount.precision() - amount.scale() > MAX_WHOLE_DIGITS) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Money(amount, currency));
        } catch (ArithmeticException tooManyDecimals) {
            return Optional.empty();
        }
    }
}
