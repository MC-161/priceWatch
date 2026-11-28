package dev.pricewatch.source;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

class BackoffTest {

    static final Duration BASE = Duration.ofSeconds(30);
    static final Duration CAP = Duration.ofHours(1);

    @Test
    void ceilingDoublesThenStopsAtTheCap() {
        assertThat(Backoff.ceiling(1, BASE, CAP)).isEqualTo(Duration.ofSeconds(30));
        assertThat(Backoff.ceiling(2, BASE, CAP)).isEqualTo(Duration.ofSeconds(60));
        assertThat(Backoff.ceiling(5, BASE, CAP)).isEqualTo(Duration.ofSeconds(480));
        assertThat(Backoff.ceiling(8, BASE, CAP)).isEqualTo(CAP); // 3840s would pass the 3600s cap
        assertThat(Backoff.ceiling(1000, BASE, CAP)).as("no overflow").isEqualTo(CAP);
    }

    @Test
    void jitteredDelayStaysWithinZeroAndTheCeiling() {
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        for (int i = 0; i < 1000; i++) {
            Duration d = Backoff.delay(3, BASE, CAP, null, random);
            assertThat(d).isBetween(Duration.ZERO, Duration.ofSeconds(120));
        }
    }

    @Test
    void jitterSpreadsRetriesOut() {
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        long distinct = java.util.stream.IntStream.range(0, 100)
                .mapToObj(i -> Backoff.delay(4, BASE, CAP, null, random)).distinct().count();
        assertThat(distinct).as("without jitter every client would retry at the same moment").isGreaterThan(90);
    }

    @Test
    void retryAfterIsAFloor() {
        RandomGenerator alwaysZero = new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0;
            }

            @Override
            public long nextLong(long bound) {
                return 0;
            }
        };
        assertThat(Backoff.delay(1, BASE, CAP, Duration.ofMinutes(5), alwaysZero)).isEqualTo(Duration.ofMinutes(5));
        assertThat(Backoff.delay(1, BASE, CAP, null, alwaysZero)).isEqualTo(Duration.ZERO);
    }
}
