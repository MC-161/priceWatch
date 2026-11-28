package dev.pricewatch.schedule;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pricewatch.PostgresTestConfig;
import dev.pricewatch.PriceWatchProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * Every other test turns the scheduler off, so none of them would notice if the heartbeat
 * couldn't start. This one leaves it on, as in production. It caught "tick: 1s", which
 * Spring 6.1's @Scheduled can't parse: the whole app refused to start.
 */
@SpringBootTest
@Import(PostgresTestConfig.class)
class HeartbeatIT {

    @Autowired
    ApplicationContext context;

    @Autowired
    PriceWatchProperties props;

    @Autowired
    Environment env;

    @Test
    void appStartsWithTheSchedulerOn() {
        assertThat(context.getBeanNamesForType(SchedulingConfig.class)).hasSize(1);
    }

    @Test
    void theInstanceIdIsTheSameWhereverItIsRead() {
        // With ${random.uuid} each of these was a different UUID (measured 2026-11-19), so the id
        // in the logs never matched the one in job claims.
        String id = props.instanceId();
        assertThat(env.getProperty("pricewatch.instance-id")).isEqualTo(id);
        assertThat(env.getProperty("pricewatch.instance-id")).isEqualTo(id);
        // The log pattern's placeholder, resolved the way Spring Boot resolves it. (Not the
        // CONSOLE_LOG_PATTERN system property: that's JVM-wide, and in a test run it belongs to
        // whichever Spring context started first.)
        assertThat(env.resolvePlaceholders("[${pricewatch.instance-id:-?}]")).isEqualTo("[" + id + "]");
    }
}
