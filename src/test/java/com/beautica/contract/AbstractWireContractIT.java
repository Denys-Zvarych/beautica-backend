package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.TokensValidAfterCache;
import com.beautica.config.TestSecurityConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Phase 702 — shared context of the wire-baseline server tests: a pinned {@link Clock}, the error settings read from
 * {@code application-prod.yml}, and one deliberately failing filter. All four subclasses share ONE extra Spring context.
 */
@Import({TestSecurityConfig.class, AbstractWireContractIT.WireContractConfig.class})
@ExtendWith(WireGolden.FailAfterRewrite.class)
abstract class AbstractWireContractIT extends AbstractIntegrationTest {

    static final String FAILING_PATH = "/api/v1/wire-contract/failing-filter";
    static final AtomicInteger FAILING_FILTER_CALLS = new AtomicInteger();
    static final String REFRESH_PATH = "/api/v1/auth/refresh";
    static final String FAIL_REFRESH_HEADER = "X-Wire-Fail-Refresh";
    static final String ERROR_DETAIL_HEADER = "X-Wire-Error-Detail";
    static final String BINDING_SENTINEL = "wire-binding-sentinel";
    static final String MESSAGE_SENTINEL = "wire-message-sentinel";

    /** Declared here, not in one subclass, so the baseline classes keep sharing one context. */
    @MockitoSpyBean
    protected TokensValidAfterCache tokensValidAfterCache;

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected PasswordEncoder passwordEncoder;

    @DynamicPropertySource
    static void wireContractProperties(DynamicPropertyRegistry registry) throws IOException {
        List<PropertySource<?>> prod = new YamlPropertySourceLoader()
                .load("prod", new ClassPathResource("application-prod.yml"));
        for (String key : List.of("spring.web.error.include-stacktrace", "spring.web.error.include-message",
                "spring.web.error.include-binding-errors")) {
            Object value = prod.stream().map(source -> source.getProperty(key))
                    .filter(java.util.Objects::nonNull).findFirst()
                    .orElseThrow(() -> new IllegalStateException(key + " is gone from application-prod.yml"));
            registry.add(key, () -> value.toString());
        }
        // A configured support inbox (the mail itself is mocked), so an accepted contact form answers 2xx.
        registry.add("app.support.email", () -> "wire-support@beautica.test");
    }

    protected WireSeed seed() {
        return new WireSeed(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    protected static HttpHeaders json() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    protected static HttpHeaders bearer(String token) {
        HttpHeaders headers = json();
        headers.setBearerAuth(token);
        return headers;
    }

    /** Raw bytes, so no client-side converter can re-encode or re-order what the server wrote. */
    protected ResponseEntity<byte[]> call(HttpMethod method, String url, HttpHeaders headers, Object body) {
        Object payload = body instanceof String text ? text.getBytes(StandardCharsets.UTF_8) : body;
        URI uri = URI.create(restTemplate.getRootUri() + url);
        return restTemplate.exchange(uri, method, new HttpEntity<>(payload, headers), byte[].class);
    }

    protected ResponseEntity<byte[]> get(String url, String token) {
        return call(HttpMethod.GET, url, token == null ? new HttpHeaders() : bearer(token), null);
    }

    /** Status line, content type and the masked body. */
    protected static String wireText(ResponseEntity<byte[]> response, Map<String, Pattern> clockFields) {
        MediaType type = response.getHeaders().getContentType();
        String body = response.getBody() == null ? "" : new String(response.getBody(), StandardCharsets.UTF_8);
        return "HTTP " + response.getStatusCode().value()
                + "\nContent-Type: " + (type == null ? "" : type)
                + "\n\n" + WireMasker.mask(body, clockFields);
    }

    protected static void assertWire(String name, ResponseEntity<byte[]> response) {
        assertWire(name, response, Map.of());
    }

    protected static void assertWire(String name, ResponseEntity<byte[]> response, Map<String, Pattern> clockFields) {
        WireGolden.assertMatches(name, wireText(response, clockFields));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class WireContractConfig {

        /** Named {@code systemClock} so it replaces the production bean (see {@code ClockOverrideTest}). */
        @Bean
        Clock systemClock() {
            return Clock.fixed(Instant.parse("2035-03-05T08:00:00Z"), ZoneOffset.UTC);
        }

        @Bean
        FilterRegistrationBean<Filter> failingWireFilter() {
            Filter failing = (request, response, chain) -> {
                HttpServletRequest http = (HttpServletRequest) request;
                // The real refresh endpoint is shared with other tests, so it fails only on request.
                if (REFRESH_PATH.equals(http.getRequestURI()) && http.getHeader(FAIL_REFRESH_HEADER) == null) {
                    chain.doFilter(request, response);
                    return;
                }
                FAILING_FILTER_CALLS.incrementAndGet();
                throw new IllegalStateException("wire-contract-internal-detail");
            };
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(failing);
            registration.addUrlPatterns(FAILING_PATH, REFRESH_PATH);
            registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 20);
            return registration;
        }

        /**
         * Hands Boot's error page a failure WITH detail to disclose. Only on a direct (authenticated, after security)
         * {@code GET /error} carrying {@link #ERROR_DETAIL_HEADER}: registered for REQUEST only, so the ERROR dispatch of a
         * real failure never picks up this synthetic detail.
         */
        @Bean
        FilterRegistrationBean<Filter> errorDetailWireFilter() {
            Filter detail = (request, response, chain) -> {
                if (((HttpServletRequest) request).getHeader(ERROR_DETAIL_HEADER) != null) {
                    BindException failure = new BindException(new Object(), "wireTarget");
                    failure.addError(new FieldError("wireTarget", "wireField", BINDING_SENTINEL));
                    request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, failure);
                    request.setAttribute(RequestDispatcher.ERROR_MESSAGE, MESSAGE_SENTINEL);
                    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 400);
                }
                chain.doFilter(request, response);
            };
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(detail);
            registration.addUrlPatterns("/error");
            registration.setDispatcherTypes(DispatcherType.REQUEST);
            registration.setOrder(0);
            return registration;
        }
    }
}
