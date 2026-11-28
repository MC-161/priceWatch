package dev.pricewatch.alert;

import java.math.BigDecimal;

/**
 * The alert decision, with no database or clock, so every case is a one-line unit test.
 *
 * <p>Hysteresis: the level that fires differs from the level that re-arms, as with a
 * thermostat. Without the gap, a price bouncing £79.99, £80.00, £79.99 around an £80 threshold
 * would alert on every dip.
 */
public final class AlertRule {

    public enum State { ARMED, FIRED }

    public record Decision(State next, boolean fire) {
    }

    private AlertRule() {
    }

    /**
     * @param band fraction above the threshold the price must reach to re-arm, such as 0.05.
     *     Plain BigDecimal, not Money: threshold × 1.05 has more decimals than Money allows.
     */
    public static Decision evaluate(State state, BigDecimal price, BigDecimal threshold, BigDecimal band) {
        return switch (state) {
            case ARMED -> price.compareTo(threshold) <= 0
                    ? new Decision(State.FIRED, true)
                    : new Decision(State.ARMED, false);
            case FIRED -> price.compareTo(threshold.multiply(BigDecimal.ONE.add(band))) >= 0
                    ? new Decision(State.ARMED, false)
                    : new Decision(State.FIRED, false);
        };
    }
}
