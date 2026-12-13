package dev.pricewatch.price;

import java.math.BigDecimal;

/**
 * A price less than half or more than double the last one. Real drops that big happen, but so do
 * misread pages, and a misread price would send a false alert. So nobody is alerted on one sighting:
 * the scheduler checks again a few minutes later, and the browser extension asks the person.
 */
public final class BigChange {

    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private BigChange() {
    }

    public static boolean between(BigDecimal last, BigDecimal now) {
        return now.multiply(TWO).compareTo(last) < 0 || now.compareTo(last.multiply(TWO)) > 0;
    }
}
