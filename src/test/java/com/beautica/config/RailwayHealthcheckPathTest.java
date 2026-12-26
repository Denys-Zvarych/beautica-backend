package com.beautica.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Railway healthcheck path vs SecurityConfig (phase 668)")
class RailwayHealthcheckPathTest {

    private static final String DEPLOY_HEALTH_PATH = "/actuator/health/deploy";

    @Test
    @DisplayName("healthcheckPath is the deploy group path SecurityConfig permits")
    void should_matchPermittedDeployPath_when_railwaySettingRead() throws Exception {
        String path = RailwayDeploySettings.HEALTHCHECK_PATH;
        String securityConfig = Files.readString(
                Path.of("src/main/java/com/beautica/config/SecurityConfig.java"));

        assertThat(path).isEqualTo(DEPLOY_HEALTH_PATH);
        assertThat(securityConfig).contains("requestMatchers(HttpMethod.GET, \"" + path + "\").permitAll()");
    }
}
