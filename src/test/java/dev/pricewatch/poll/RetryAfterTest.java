package dev.pricewatch.poll;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.TestProps;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.junit.jupiter.api.Test;

class RetryAfterTest {

    final PageFetcher fetcher = new PageFetcher(TestProps.defaults());

    @Test
    void seconds() {
        assertThat(fetcher.retryAfter("120")).isEqualTo(Duration.ofSeconds(120));
    }

    @Test
    void anHttpDate() {
        String inFiveMinutes = ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(5).format(DateTimeFormatter.RFC_1123_DATE_TIME);
        assertThat(fetcher.retryAfter(inFiveMinutes)).isBetween(Duration.ofSeconds(295), Duration.ofSeconds(300));
    }

    @Test
    void aDateInThePastMeansNow() {
        assertThat(fetcher.retryAfter("Wed, 21 Oct 2015 07:28:00 GMT")).isEqualTo(Duration.ZERO);
    }

    @Test
    void junkIsIgnored() {
        assertThat(fetcher.retryAfter(null)).isNull();
        assertThat(fetcher.retryAfter("soon")).isNull();
        assertThat(fetcher.retryAfter("-5")).isNull();
    }
}
