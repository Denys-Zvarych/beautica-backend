package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;

/**
 * Phase 703 — ONE extra Spring context shared by the access matrix and the actuator surface: the access probe, the
 * Telegram webhook switched on (so its controller is mapped), and health details as {@code application.yml} sets them
 * instead of the widened test value.
 */
@Import(AccessProbeConfig.class)
@TestPropertySource(properties = {
        "app.telegram.enabled=true",
        "app.telegram.mode=capture",
        "app.telegram.webhook-secret=it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz"})
@ExtendWith(WireGolden.FailAfterRewrite.class)
abstract class AbstractBaselineSurfaceIT extends AbstractIntegrationTest {

    @DynamicPropertySource
    static void productionHealthDetails(DynamicPropertyRegistry registry) throws IOException {
        Object value = new YamlPropertySourceLoader()
                .load("base", new ClassPathResource("application.yml")).stream()
                .map((PropertySource<?> source) -> source.getProperty("management.endpoint.health.show-details"))
                .filter(java.util.Objects::nonNull).findFirst()
                .orElseThrow(() -> new IllegalStateException("show-details is gone from application.yml"));
        registry.add("management.endpoint.health.show-details", value::toString);
    }
}
