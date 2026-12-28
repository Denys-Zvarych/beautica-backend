package com.beautica.config;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.web.RequestIdFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 753 (D7) — a pooled request thread serves one user after another, so nothing may stay on it. Tomcat runs with
 * exactly one thread here; after each request the test also reads that thread's security context and log context.
 */
@Import(RequestThreadReuseIT.ProbeConfig.class)
@TestPropertySource(properties = {
        "server.tomcat.threads.max=1",
        "server.tomcat.threads.min-spare=1"
})
@DisplayName("RequestThreadReuseIT — one Tomcat thread: nothing of one request is left for the next")
class RequestThreadReuseIT extends AbstractIntegrationTest {

    private static final String THROW_HEADER = "X-Test-Throw";
    private static final String ME = "/api/v1/users/me";

    /** Thread name of every request that reached the probe filter. */
    private static final List<String> REQUEST_THREADS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class ProbeConfig {

        /** Behind the security chain (order -100): records the thread and throws on demand. */
        @Bean
        FilterRegistrationBean<Filter> requestThreadProbeFilter() {
            var registration = new FilterRegistrationBean<Filter>((request, response, chain) -> {
                REQUEST_THREADS.add(Thread.currentThread().getName());
                if (((HttpServletRequest) request).getHeader(THROW_HEADER) != null) {
                    throw new ServletException("deliberate test failure");
                }
                chain.doFilter(request, response);
            });
            registration.setOrder(0);
            return registration;
        }
    }

    /** What the request thread still holds between two requests. */
    private record Leftover(String thread, Object authentication, String requestId, String appVersion) {
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ServletWebServerApplicationContext serverContext;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @BeforeEach
    void forgetRequests() {
        REQUEST_THREADS.clear();
    }

    private UUID seedClient() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, 'x-not-used', 'CLIENT', true, true)", userId, emailOf(userId));
        return userId;
    }

    private static String emailOf(UUID userId) {
        return "reuse-" + userId + "@beautica.test";
    }

    private HttpHeaders bearer(UUID userId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtTokenProvider.generateAccessToken(userId, emailOf(userId), Role.CLIENT));
        return headers;
    }

    private ResponseEntity<String> getMe(HttpHeaders headers) {
        return restTemplate.exchange(ME, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private String meId(HttpHeaders headers) throws Exception {
        ResponseEntity<String> response = getMe(headers);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return objectMapper.readTree(response.getBody()).at("/data/id").asText();
    }

    /** Runs on the one Tomcat thread, after whatever request it is still finishing. */
    private Leftover leftover() throws Exception {
        var task = new FutureTask<>(() -> new Leftover(Thread.currentThread().getName(),
                SecurityContextHolder.getContext().getAuthentication(),
                MDC.get(RequestIdFilter.MDC_KEY), MDC.get(RequestIdFilter.APP_VERSION_MDC_KEY)));
        ((TomcatWebServer) serverContext.getWebServer()).getTomcat().getConnector()
                .getProtocolHandler().getExecutor().execute(task);
        return task.get(5, TimeUnit.SECONDS);
    }

    private void assertNothingLeft() throws Exception {
        Leftover left = leftover();
        assertThat(left.authentication()).as("signed-in user left on the thread").isNull();
        assertThat(left.requestId()).as("request id left on the thread").isNull();
        assertThat(left.appVersion()).as("app version left on the thread").isNull();
        assertThat(REQUEST_THREADS).as("every request used the one thread").isNotEmpty()
                .containsOnly(left.thread());
    }

    @Test
    @DisplayName("user A gets A's id, no token gets 401, user B gets B's id")
    void should_answerEachCallerAsThemselves_when_oneThreadServesThemAll() throws Exception {
        UUID userA = seedClient();
        UUID userB = seedClient();

        assertThat(meId(bearer(userA))).isEqualTo(userA.toString());
        assertNothingLeft();
        assertThat(getMe(new HttpHeaders()).getStatusCode().value()).isEqualTo(401);
        assertThat(meId(bearer(userB))).isEqualTo(userB.toString());
        assertNothingLeft();
    }

    @Test
    @DisplayName("the same after a request that throws behind the security chain")
    void should_leaveNothing_when_previousRequestThrew() throws Exception {
        UUID userA = seedClient();
        UUID userB = seedClient();
        HttpHeaders throwing = bearer(userA);
        throwing.set(THROW_HEADER, "1");

        assertThat(getMe(throwing).getStatusCode().is2xxSuccessful()).isFalse();

        assertNothingLeft();
        assertThat(getMe(new HttpHeaders()).getStatusCode().value()).isEqualTo(401);
        assertThat(meId(bearer(userB))).isEqualTo(userB.toString());
        assertNothingLeft();
    }

    @Test
    @DisplayName("after a request with X-App-Version no version and no old request id is left for the next one")
    void should_leaveNoVersionAndNoRequestId_when_previousRequestSentAppVersion() throws Exception {
        UUID userA = seedClient();
        HttpHeaders versioned = bearer(userA);
        versioned.set(RequestIdFilter.APP_VERSION_HEADER, "1.17.1+23");

        String firstId = getMe(versioned).getHeaders().getFirst(RequestIdFilter.HEADER);
        assertThat(firstId).isNotBlank();
        assertNothingLeft();
        String secondId = getMe(new HttpHeaders()).getHeaders().getFirst(RequestIdFilter.HEADER);

        assertThat(secondId).isNotBlank().isNotEqualTo(firstId);
        assertNothingLeft();
    }
}
