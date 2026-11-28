package dev.pricewatch.schedule;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pricewatch.TestProps;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A lease shorter than the worst-case poll is a livelock waiting to happen, so the app won't start. */
class LeaseCheckTest {

    @Test
    void theDefaultsPass() {
        assertThatCode(() -> Scheduler.requireLeaseOutlastsPoll(TestProps.defaults())).doesNotThrowAnyException();
    }

    @Test
    void aLeaseShorterThanTheWorstCasePollIsRefused() {
        // robots.txt + page at 30s each + 10s margin = 70s
        assertThatThrownBy(() -> Scheduler.requireLeaseOutlastsPoll(
                TestProps.with(Duration.ofSeconds(30), Duration.ofSeconds(60))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fenced out");
    }
}
