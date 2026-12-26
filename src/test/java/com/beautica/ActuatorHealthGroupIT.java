package com.beautica;

import com.beautica.notification.service.OutboxBacklogState;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 668 D1/D8 — {@code /actuator/health} (UptimeRobot) includes {@code outboxBacklog}; the {@code deploy} group
 * (Railway) does not. The monitor is disabled in the test profile; the snapshot is written directly.
 */
@DisplayName("Actuator health groups — outbox backlog (phase 668)")
class ActuatorHealthGroupIT extends AbstractIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private OutboxBacklogState state;

    @Autowired
    private Clock clock;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void resetSnapshot() {
        state.set(null);
    }

    @Test
    @DisplayName("deploy group is UP and public without credentials")
    void should_returnUp_when_deployGroupRequestedAnonymously() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health/deploy", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(response.getBody()).at("/status").asText()).isEqualTo("UP");
    }

    @Test
    @DisplayName("STUCK snapshot: root health is 503, deploy group stays 200")
    void should_return503OnRootAnd200OnDeploy_when_backlogStuck() {
        state.set(new OutboxBacklogState.Snapshot(clock.instant(), Duration.ofMinutes(20), true));

        ResponseEntity<String> root = restTemplate.getForEntity("/actuator/health", String.class);
        ResponseEntity<String> deploy = restTemplate.getForEntity("/actuator/health/deploy", String.class);

        assertThat(root.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(deploy.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the outboxBacklog component path is not publicly reachable")
    void should_denyOutboxBacklogPath_when_requestedAnonymously() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health/outboxBacklog", String.class);

        assertThat(response.getStatusCode().value()).isIn(401, 403, 404);
    }
}
