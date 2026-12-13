package dev.pricewatch.price;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the price in an element's text. Shops change what's inside a price element: a "-15%" badge
 * or "Save £20" can turn up before the number. An earlier version took the first digits it saw, so
 * "-15% £84.99" was read as £15 and fired a false alert.
 *
 * <p>When the text has a currency sign or code, only a number attached to one counts. Amounts that
 * are something other than the price are skipped: savings, old prices, "2 for £30", "£4 per month".
 * Without a currency there must be exactly one number and nothing that makes it a percentage. Text
 * in another currency than the one being watched gives nothing.
 */
final class PriceText {

    private static final String SPACE = "[\\s\\u00A0\\u2007\\u2009\\u202F]";
    private static final String NUMBER = "\\d[\\d.,]*";
    private static final String MARK = "(?:(?:US|CA|AU|NZ|HK|[ACS])?\\$|[£€¥]"
            + "|\\b(?:GBP|USD|EUR|CAD|AUD|NZD|HKD|SGD|JPY|CNY|CHF|SEK|NOK|DKK|PLN|CZK|HUF|INR|ZAR|AED)(?![A-Za-z]))";

    /** "£49.99" or "49.99 GBP". In "2 £30" the 2 isn't attached: the sign belongs to the 30. */
    private static final Pattern AMOUNT = Pattern.compile(
            "(?<before>" + MARK + ")" + SPACE + "*(?<n1>" + NUMBER + ")"
                    + "|(?<![\\d.,])(?<n2>" + NUMBER + ")" + SPACE + "*(?<after>" + MARK + ")(?!" + SPACE + "*\\d)");
    private static final Pattern ANY_NUMBER = Pattern.compile(NUMBER);

    /** The last of these before an amount says what it is. */
    private static final Pattern LEAD = Pattern.compile(
            "\\b(?:(?<not>(?:old|original|list|previous|usual|regular)\\s+price|was|rrp|srp|msrp|save|saving|savings|off"
                    + "|discount|cashback|voucher|deposit|before|previously)|(?<price>now|today|only|sale|price|pay))\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SEVERAL = Pattern.compile("\\d" + SPACE + "*(?:for|x|×)" + SPACE + "*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAIL_NOT_PRICE = Pattern.compile(
            "^" + SPACE + "*(?:(?:off|discount|savings?|cashback|less|cheaper|deposit|per|pm|monthly)\\b|(?:a|each|every)\\s+month|for\\s+\\d|/)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RANGE = Pattern.compile(SPACE + "*(?:[-–—]|to)" + SPACE + "*", Pattern.CASE_INSENSITIVE);

    /** The number carries on past where it seems to stop: "1 299", "1'299", "49 99" (small pence). */
    private static final Pattern CARRIES_ON = Pattern.compile("^(?:['’]\\d|" + SPACE + "\\d{2,3}(?!\\d))");
    private static final Pattern STARTED_EARLIER = Pattern.compile("\\d(?:['’]|" + SPACE + ")$");

    private static final Pattern PLAIN = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern COMMA_GROUPED = Pattern.compile("\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?");
    /** "1.299" is 1299 in Germany and 1.299 elsewhere. */
    private static final Pattern AMBIGUOUS = Pattern.compile("\\d{1,3}\\.\\d{3}");

    private static final Map<String, String> SIGNS = Map.ofEntries(Map.entry("£", "GBP"), Map.entry("€", "EUR"),
            Map.entry("US$", "USD"), Map.entry("C$", "CAD"), Map.entry("CA$", "CAD"), Map.entry("A$", "AUD"),
            Map.entry("AU$", "AUD"), Map.entry("NZ$", "NZD"), Map.entry("HK$", "HKD"), Map.entry("S$", "SGD"));
    /** "$" and "¥" alone could be any of these. */
    private static final Map<String, Set<String>> SHARED_SIGNS = Map.of(
            "$", Set.of("USD", "CAD", "AUD", "NZD", "HKD", "SGD", "MXN"), "¥", Set.of("JPY", "CNY"));

    private PriceText() {
    }

    static Optional<BigDecimal> read(String text, Currency wanted) {
        Matcher m = AMOUNT.matcher(text);
        boolean marked = false;
        int from = 0;
        while (m.find()) {
            marked = true;
            boolean signFirst = m.group("n1") != null;
            int start = m.start(signFirst ? "n1" : "n2");
            int end = m.end(signFirst ? "n1" : "n2");
            String lead = text.substring(from, m.start());
            String tail = text.substring(m.end());
            from = m.end();
            if (!matches(m.group(signFirst ? "before" : "after"), wanted) || isSomethingElse(lead, tail)) {
                continue;
            }
            if (isRange(tail) || carriesOn(text, start, end)) {
                return Optional.empty();
            }
            return number(text.substring(start, end));
        }
        return marked ? Optional.empty() : unmarked(text);
    }

    /** The currency the text is in, when it plainly isn't {@code wanted}: to explain a missing price. */
    static Optional<String> otherCurrency(String text, Currency wanted) {
        Matcher m = AMOUNT.matcher(text);
        String other = null;
        while (m.find()) {
            String mark = m.group("n1") != null ? m.group("before") : m.group("after");
            if (matches(mark, wanted)) {
                return Optional.empty();
            }
            other = SIGNS.getOrDefault(mark, mark);
        }
        return Optional.ofNullable(other);
    }

    private static boolean matches(String mark, Currency wanted) {
        Set<String> shared = SHARED_SIGNS.get(mark);
        return shared != null ? shared.contains(wanted.getCurrencyCode())
                : SIGNS.getOrDefault(mark, mark).equals(wanted.getCurrencyCode());
    }

    private static boolean isSomethingElse(String lead, String tail) {
        boolean not = false;
        for (Matcher w = LEAD.matcher(lead); w.find(); ) {
            not = w.group("not") != null;
        }
        return not || SEVERAL.matcher(lead).find() || TAIL_NOT_PRICE.matcher(tail).find();
    }

    private static boolean isRange(String tail) {
        Matcher next = AMOUNT.matcher(tail);
        return next.find() && RANGE.matcher(tail.substring(0, next.start())).matches();
    }

    private static boolean carriesOn(String text, int start, int end) {
        String token = text.substring(start, end);
        return token.chars().allMatch(Character::isDigit) && token.length() <= 3 && CARRIES_ON.matcher(text.substring(end)).find()
                || text.substring(end).matches("(?s)['’]\\d.*")
                || STARTED_EARLIER.matcher(text.substring(0, start)).find();
    }

    private static Optional<BigDecimal> unmarked(String text) {
        Matcher m = ANY_NUMBER.matcher(text);
        if (!m.find()) {
            return Optional.empty();
        }
        String token = m.group();
        String tail = text.substring(m.end());
        if (m.find() || tail.matches("(?s)" + SPACE + "*%.*") || isSomethingElse(text.substring(0, text.indexOf(token)), tail)) {
            return Optional.empty();
        }
        return number(token);
    }

    private static Optional<BigDecimal> number(String raw) {
        // A separator at the end is punctuation, as in "Now £49.99."
        String token = raw.replaceAll("[.,]+$", "");
        if (AMBIGUOUS.matcher(token).matches()) {
            return Optional.empty();
        }
        return PLAIN.matcher(token).matches() || COMMA_GROUPED.matcher(token).matches()
                ? Optional.of(new BigDecimal(token.replace(",", ""))) : Optional.empty();
    }
}
