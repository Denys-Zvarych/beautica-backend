package com.beautica;

import com.beautica.notification.service.OutboxBacklogState;
import com.fasterxml.jackson.databind.JsonNode;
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

/** Phase 668 D4/D8 — dead-man switch and body shape over real HTTP (monitor disabled, snapshot written directly). */
@DisplayName("Outbox backlog health — stale snapshot and response bodies (phase 668)")
class OutboxBacklogHealthStaleIT extends AbstractIntegrationTest {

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
    @DisplayName("stale OK snapshot (monitor not run for > 5 min): root 503, deploy 200")
    void should_return503OnRootAnd200OnDeploy_when_snapshotStale() {
        state.set(new OutboxBacklogState.Snapshot(clock.instant().minus(Duration.ofMinutes(6)), null, false));

        ResponseEntity<String> root = restTemplate.getForEntity("/actuator/health", String.class);
        ResponseEntity<String> deploy = restTemplate.getForEntity("/actuator/health/deploy", String.class);

        assertThat(root.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(deploy.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("fresh OK snapshot: root 200")
    void should_return200OnRoot_when_snapshotFreshAndOk() {
        state.set(new OutboxBacklogState.Snapshot(clock.instant().minusSeconds(30), null, false));

        ResponseEntity<String> root = restTemplate.getForEntity("/actuator/health", String.class);

        assertThat(root.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("STUCK: outboxBacklog component is DOWN and carries no details (no outbox numbers)")
    void should_exposeNoDetails_when_backlogStuck() throws Exception {
        state.set(new OutboxBacklogState.Snapshot(clock.instant(), Duration.ofMinutes(47), true));

        ResponseEntity<String> root = restTemplate.getForEntity("/actuator/health", String.class);

        JsonNode component = objectMapper.readTree(root.getBody()).at("/components/outboxBacklog");
        assertThat(component.at("/status").asText()).isEqualTo("DOWN");
        assertThat(component.has("details")).isFalse();
    }

    @Test
    @DisplayName("deploy group does not contain the outboxBacklog component even while stuck")
    void should_omitOutboxComponent_when_deployGroupQueriedWhileStuck() throws Exception {
        state.set(new OutboxBacklogState.Snapshot(clock.instant(), Duration.ofMinutes(47), true));

        ResponseEntity<String> deploy = restTemplate.getForEntity("/actuator/health/deploy", String.class);

        JsonNode body = objectMapper.readTree(deploy.getBody());
        assertThat(body.at("/status").asText()).isEqualTo("UP");
        assertThat(body.at("/components/outboxBacklog").isMissingNode()).isTrue();
    }
}
