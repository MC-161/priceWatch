package dev.pricewatch;

import java.util.Map;
import java.util.UUID;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Fixes the instance id once, before anything reads it.
 *
 * <p>{@code ${random.uuid}} is not a value: it's a source that makes a new UUID on every read.
 * So the log pattern, the properties record and any direct lookup each got a different id, and
 * the id in the logs never matched the one written into job claims. Measured on 2026-11-19.
 *
 * <p>This runs before logging is set up, so the log pattern sees the same value too.
 * Registered in {@code META-INF/spring.factories}.
 */
public class InstanceIdEnvironmentPostProcessor implements EnvironmentPostProcessor {

    static final String KEY = "pricewatch.instance-id";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        String configured = env.getProperty("INSTANCE_ID");
        String id = configured == null || configured.isBlank() ? UUID.randomUUID().toString() : configured;
        env.getPropertySources().addFirst(new MapPropertySource("pricewatchInstanceId", Map.of(KEY, id)));
    }
}
