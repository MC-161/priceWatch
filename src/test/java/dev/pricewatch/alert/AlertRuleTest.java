package dev.pricewatch.alert;

import static dev.pricewatch.alert.AlertRule.State.ARMED;
import static dev.pricewatch.alert.AlertRule.State.FIRED;
import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.alert.AlertRule.Decision;
import dev.pricewatch.alert.AlertRule.State;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Threshold £80, re-arm band 5%: fires at £80 or below, re-arms at £84 or above. */
class AlertRuleTest {

    static final BigDecimal THRESHOLD = new BigDecimal("80.00");
    static final BigDecimal BAND = new BigDecimal("0.05");

    @ParameterizedTest
    @CsvSource({
            "ARMED, 80.01, ARMED, false", // above: nothing
            "ARMED, 80.00, FIRED, true",  // at the threshold counts ("at or below")
            "ARMED, 12.00, FIRED, true",
            "FIRED, 79.00, FIRED, false", // still low: already told them
            "FIRED, 83.99, FIRED, false", // back above the threshold but inside the band: no re-arm
            "FIRED, 84.00, ARMED, false", // past the band: re-armed, but re-arming never fires
    })
    void decisions(State state, String price, State next, boolean fire) {
        assertThat(AlertRule.evaluate(state, new BigDecimal(price), THRESHOLD, BAND)).isEqualTo(new Decision(next, fire));
    }

    @Test
    void aPriceBouncingAroundTheThresholdFiresOnce() {
        assertThat(fires("79.99", "80.01", "79.99", "80.01", "79.99")).isEqualTo(1);
    }

    @Test
    void aRealRecoveryThenANewDropFiresAgain() {
        assertThat(fires("79.00", "85.00", "79.00")).isEqualTo(2);
    }

    @Test
    void scaleDoesNotMatter() {
        // compareTo, not equals: 80.0000 from the database and 80 typed by a user are the same price.
        assertThat(AlertRule.evaluate(ARMED, new BigDecimal("80"), new BigDecimal("80.0000"), BAND).fire()).isTrue();
    }

    private static int fires(String... prices) {
        State state = ARMED;
        List<Boolean> fired = new ArrayList<>();
        for (String p : prices) {
            Decision d = AlertRule.evaluate(state, new BigDecimal(p), THRESHOLD, BAND);
            fired.add(d.fire());
            state = d.next();
        }
        return (int) fired.stream().filter(f -> f).count();
    }
}
