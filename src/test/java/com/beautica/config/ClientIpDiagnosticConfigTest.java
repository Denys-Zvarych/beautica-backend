package com.beautica.config;

import com.beautica.auth.filter.ClientIpDiagnosticFilter;
import com.beautica.auth.filter.ClientIpResolver;
import com.github.benmanes.caffeine.cache.LoadingCache;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ClientIpDiagnosticConfigTest {

    private static final String KEY = "app.rate-limit.debug-client-ip";
    private static final String VALID_CODE = "abc123def456";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ClientIpDiagnosticConfig.class)
            .withBean(ClientIpProperties.class, ClientIpProperties::trustingForwardedHeaders)
            .withBean(ClientIpResolver.class,
                    () -> new ClientIpResolver(ClientIpProperties.trustingForwardedHeaders()))
            .withBean("catalogueBrowseBuckets", LoadingCache.class, () -> mock(LoadingCache.class));

    /** A raw property source: {@code withPropertyValues} would trim the trailing line break away. */
    private ApplicationContextRunner with(String environment, String code) {
        Map<String, Object> props = new HashMap<>();
        if (environment != null) {
            props.put("beautica.environment", environment);
        }
        if (code != null) {
            props.put(KEY, code);
        }
        return runner.withInitializer(c -> c.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("test", props)));
    }

    private static FilterRegistrationBean<?> registration(
            org.springframework.context.ApplicationContext context) {
        return context.getBean(FilterRegistrationBean.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {VALID_CODE, "abcdefgh12345678"})
    @DisplayName("staging with a valid code enables the registration")
    void should_enableRegistration_when_stagingAndValidCode(String code) {
        with("staging", code).run(context -> {
            FilterRegistrationBean<?> bean = registration(context);
            assertThat(bean.isEnabled()).isTrue();
            assertThat(bean.getFilter()).isInstanceOf(ClientIpDiagnosticFilter.class);
            assertThat(bean.getUrlPatterns()).containsExactly("/api/v1/app/config");
            assertThat(bean.getOrder()).isEqualTo(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 12);
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"prod", "local"})
    @DisplayName("no bean outside staging")
    void should_haveNoBean_when_environmentNotStaging(String environment) {
        with(environment, VALID_CODE).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(FilterRegistrationBean.class);
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "true", "abc123def45", "abc123def456ghij7", "ABC123DEF456",
            VALID_CODE + "\n"})
    @DisplayName("an absent or malformed code leaves it disabled")
    void should_disableRegistration_when_codeAbsentOrMalformed(String code) {
        with("staging", code).run(context -> assertThat(registration(context).isEnabled()).isFalse());
    }

    @Test
    @DisplayName("only the staging yml has the key, blank by default")
    void should_haveBlankDefaultInStagingYmlOnly_when_mainYmlFilesRead() throws IOException {
        assertThat(yml("application-staging.yml")).isEqualTo("${APP_RATE_LIMIT_DEBUG_CLIENT_IP:}");
        for (String other : List.of("application.yml", "application-prod.yml", "application-local.yml")) {
            assertThat(yml(other)).as(other).isNull();
        }
    }

    private static Object yml(String file) throws IOException {
        return new YamlPropertySourceLoader().load(file, new ClassPathResource(file)).stream()
                .map(source -> source.getProperty(KEY))
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
    }
}
