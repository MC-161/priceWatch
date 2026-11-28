package dev.pricewatch.source;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.source.Breaker.State;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class BreakerTest {

    static final Duration BACKOFF = Duration.ofSeconds(40);
    static final Duration COOLDOWN = Duration.ofMinutes(10);

    @Test
    void staysClosedBelowTheThresholdButBacksOff() {
        Breaker.Next next = Breaker.onSourceFailure(State.CLOSED, 3, 5, BACKOFF, COOLDOWN);

        assertThat(next).isEqualTo(new Breaker.Next(State.CLOSED, 4, null, BACKOFF));
    }

    @Test
    void opensAtTheThreshold() {
        Breaker.Next next = Breaker.onSourceFailure(State.CLOSED, 4, 5, BACKOFF, COOLDOWN);

        assertThat(next.state()).isEqualTo(State.OPEN);
        assertThat(next.openFor()).isEqualTo(COOLDOWN);
    }

    @Test
    void aFailedProbeReopensAtOnce() {
        // One failure is enough in HALF_OPEN: the probe's whole job is to answer "is it back?"
        assertThat(Breaker.onSourceFailure(State.HALF_OPEN, 5, 5, BACKOFF, COOLDOWN).state()).isEqualTo(State.OPEN);
    }

    @Test
    void anyHealthyResultCloses() {
        assertThat(Breaker.onHealthy()).isEqualTo(new Breaker.Next(State.CLOSED, 0, null, Duration.ZERO));
    }
}
