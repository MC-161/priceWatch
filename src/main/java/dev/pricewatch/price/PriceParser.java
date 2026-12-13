package dev.pricewatch.price;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Locale;
import java.util.Optional;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Selector;
import org.springframework.stereotype.Component;

/**
 * Extracts a price from HTML with a CSS selector, or a {@code json-ld:} path into the page's
 * product data (see {@link StructuredData}).
 * Returns empty when the selector matches nothing or the text isn't a price;
 * callers must treat empty as an error, not as zero.
 *
 * <p>A wrong price is worse than no price, because it can fire a false alert.
 * So anything that isn't certainly a price is refused rather than guessed at:
 * zero, ambiguous formats, another currency, and values the schema can't store. {@link PriceText} has
 * the rules for text.
 */
@Component
public class PriceParser {

    /** Matches NUMERIC(19,4) in the schema. */
    private static final int MAX_WHOLE_DIGITS = 15;

    public Optional<Money> parse(String html, String selector, Currency currency) {
        Document doc = Jsoup.parse(html);
        if (StructuredData.isSelector(selector)) {
            if (StructuredData.currencyAt(doc, selector).filter(c -> !c.equals(currency.getCurrencyCode())).isPresent()) {
                return Optional.empty();
            }
            return StructuredData.read(doc, selector)
                    .flatMap(text -> PriceText.read(text, currency))
                    .flatMap(amount -> toMoney(amount, currency));
        }
        Element el = select(doc, selector);
        if (el == null || markupCurrency(doc, el).filter(c -> !c.equals(currency.getCurrencyCode())).isPresent()) {
            return Optional.empty();
        }
        return PriceText.read(textOf(el), currency).flatMap(amount -> toMoney(amount, currency));
    }

    /**
     * Checks a selector is one {@link #parse} can use: CSS, or a {@code json-ld:} path into the
     * page's product data.
     *
     * @throws IllegalArgumentException with what's wrong
     */
    public static void validate(String selector) {
        if (StructuredData.isSelector(selector)) {
            StructuredData.validate(selector);
            return;
        }
        try {
            org.jsoup.select.QueryParser.parse(selector);
        } catch (Selector.SelectorParseException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * Why there's no price, when the reason is that the page now shows another currency: shops switch
     * by location, and reading $85 as £85 could send a false alert.
     */
    public Optional<String> otherCurrency(String html, String selector, Currency wanted) {
        Document doc = Jsoup.parse(html);
        if (StructuredData.isSelector(selector)) {
            return StructuredData.currencyAt(doc, selector).filter(c -> !c.equals(wanted.getCurrencyCode()));
        }
        Element el = select(doc, selector);
        return el == null ? Optional.empty()
                : markupCurrency(doc, el).filter(c -> !c.equals(wanted.getCurrencyCode()))
                        .or(() -> PriceText.otherCurrency(textOf(el), wanted));
    }

    private static Element select(Document doc, String selector) {
        try {
            return doc.selectFirst(selector);
        } catch (Selector.SelectorParseException e) {
            return null;
        }
    }

    private static String textOf(Element el) {
        return el.hasAttr("content") ? el.attr("content") : el.text();
    }

    /** The currency given next to a price in microdata or price meta tags, which hold a bare number. */
    private static Optional<String> markupCurrency(Document doc, Element el) {
        Element currency = null;
        if (el.attr("property").endsWith("price:amount")) {
            currency = doc.selectFirst("meta[property=" + el.attr("property").replace("amount", "currency") + "]");
        } else if (el.attr("itemprop").equals("price")) {
            Element scope = el.closest("[itemscope]");
            currency = scope == null ? null : scope.selectFirst("[itemprop=priceCurrency]");
        }
        return Optional.ofNullable(currency).map(c -> textOf(c).strip().toUpperCase(Locale.ROOT)).filter(c -> c.matches("[A-Z]{3}"));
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
