package com.beautica.contract;

import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.observability.WatchState;
import com.beautica.dashboard.ops.DailyMailState;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.registry.HealthContributorRegistry;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

/** Phase 703 — what the actuator shows, to whom, and which health parts the deploy group holds. */
@DisplayName("Phase 703 — the actuator surface is frozen before the Boot upgrades")
class ActuatorSurfaceIT extends AbstractBaselineSurfaceIT {

    private static final List<String> PATHS = List.of("/actuator", "/actuator/health", "/actuator/health/deploy",
            "/actuator/health/daily", "/actuator/health/liveness", "/actuator/health/readiness", "/actuator/health/db", "/actuator/env",
            "/actuator/metrics", "/actuator/info", "/actuator/loggers", "/actuator/heapdump");

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private HealthContributorRegistry contributors;

    @Autowired
    private HealthEndpointGroups groups;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private DailyMailState dailyMailState;

    @Test
    @DisplayName("should show only health and deploy status when actuator paths are asked")
    void should_showOnlyStatus_when_actuatorPathsAreAsked() {
        String email = "actuator-client@beautica.test";
        UUID userId = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder)
                .createUser(email, Role.CLIENT.name(), null);
        String token = jwtTokenProvider.generateAccessToken(userId, email, Role.CLIENT);
        List<String> lines = new ArrayList<>();
        // Phase 795: "daily" is UP only after an accepted mail; give it one so the recording does not depend on age.
        new WatchState(jdbcTemplate, new SyncTaskExecutor()).countOk("daily-mail", Instant.now());
        dailyMailState.refresh();

        for (String path : PATHS) {
            lines.add("GET " + path + " anonymous -> " + answer(path, null));
            lines.add("GET " + path + " signed-in -> " + answer(path, token));
        }

        WireGolden.assertMatches("actuator-surface", String.join("\n", lines));
    }

    @Test
    @DisplayName("should keep the parts of the health groups when the context starts")
    void should_keepHealthGroupMembers_when_contextStarts() {
        List<String> parts = StreamSupport.stream(contributors.spliterator(), false)
                .map(named -> named.name()).sorted().toList();
        HealthEndpointGroup deploy = groups.get("deploy");

        WireGolden.assertMatches("actuator-health-groups",
                "groups: " + groups.getNames().stream().sorted().toList()
                        + "\nall parts: " + parts
                        + "\ndeploy: " + parts.stream().filter(deploy::isMember).toList());
    }

    private String answer(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        ResponseEntity<String> response =
                restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        String body = response.getBody() == null ? "" : response.getBody();
        // The discovery page lists its links in no fixed order: only the sorted names are pinned.
        String masked = "/actuator".equals(path) && response.getStatusCode().value() == 200
                ? "links " + linkNames(body)
                : WireMasker.mask(body, Map.of());
        return response.getStatusCode().value() + " " + masked;
    }

    private List<String> linkNames(String body) {
        List<String> names = new ArrayList<>();
        objectMapper.readTree(body).path("_links").propertyNames().iterator().forEachRemaining(names::add);
        return names.stream().sorted().toList();
    }
}
