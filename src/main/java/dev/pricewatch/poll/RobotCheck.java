package dev.pricewatch.poll;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Recognises a "prove you're human" page served in place of the product: a CAPTCHA, Cloudflare's
 * "Just a moment", or Amazon's "Click the button below to continue shopping" (seen when testing
 * against real Amazon pages: a 3.8KB page with HTTP 200 and no product on it).
 *
 * <p>Price Watch never tries to get past one. It records the check as a failure of the site, so
 * backoff and the breaker leave the site alone for a while, and tells the person why, instead of a
 * misleading "price not found".
 */
public final class RobotCheck {

    private static final int SMALL_PAGE = 30_000;
    private static final List<Pattern> SIGNS = List.of(
            Pattern.compile("captcha"),
            Pattern.compile("robot check"),
            Pattern.compile("are you a (human|robot)"),
            Pattern.compile("verify (that )?you are (a )?human"),
            Pattern.compile("unusual traffic"),
            Pattern.compile("automated access"),
            Pattern.compile("pardon our interruption"),
            Pattern.compile("just a moment\\.\\.\\."),
            Pattern.compile("checking your browser"),
            Pattern.compile("click the button below to continue shopping"),
            Pattern.compile("access denied"));

    private RobotCheck() {
    }

    /** @return a reason for the person if this looks like a robot check rather than the page */
    public static Optional<String> in(String body) {
        if (body == null || body.length() > SMALL_PAGE) {
            return Optional.empty(); // real product pages are big; checks are small
        }
        String text = body.toLowerCase(Locale.ROOT);
        return SIGNS.stream().anyMatch(p -> p.matcher(text).find())
                ? Optional.of("the shop showed a robot check instead of the page")
                : Optional.empty();
    }
}
