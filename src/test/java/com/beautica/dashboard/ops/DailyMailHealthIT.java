package com.beautica.dashboard.ops;

import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.WatchState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Phase 795 (D6, REL-45) — {@code /actuator/health/daily} over real HTTP, and the two other addresses beside it. */
@DisplayName("Daily mail health — group daily answers 503 alone (phase 795)")
class DailyMailHealthIT extends AbstractIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private DailyMailState state;

    @Autowired
    private Clock clock;

    private Object realWatchState;
    private Object realView;

    @BeforeEach
    void remember() {
        realWatchState = ReflectionTestUtils.getField(state, "watchState");
        realView = ReflectionTestUtils.getField(state, "view");
        Object initial = ((java.util.concurrent.atomic.AtomicReference<?>) realView).get();
        ReflectionTestUtils.setField(state, "view", new java.util.concurrent.atomic.AtomicReference<>(initial));
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(state, "watchState", realWatchState);
        ReflectionTestUtils.setField(state, "view", realView);
    }

    private ResponseEntity<String> get(String path) {
        return restTemplate.getForEntity(path, String.class);
    }

    private void storeAccepted(Duration ago) {
        new WatchState(jdbcTemplate, new SyncTaskExecutor()).countOk(DailyMailState.ROW, clock.instant().minus(ago));
        state.refresh();
    }

    private void assertOthersUp() {
        for (String path : new String[] {"/actuator/health", "/actuator/health/deploy"}) {
            ResponseEntity<String> response = get(path);
            assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).as(path).contains("\"status\":\"UP\"");
        }
    }

    @Test
    @DisplayName("a mail 27 h old: daily 200 UP without credentials")
    void should_returnUp_when_mailAcceptedWithin28Hours() {
        storeAccepted(Duration.ofHours(27));

        ResponseEntity<String> daily = get("/actuator/health/daily");

        assertThat(daily.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(daily.getBody()).isEqualTo("{\"status\":\"UP\"}");
    }

    @Test
    @DisplayName("a mail 28 h 1 s old: daily 503 STALE, the other two still 200 UP")
    void should_return503OnlyOnDaily_when_mailOlderThan28Hours() {
        storeAccepted(Duration.ofHours(28).plusSeconds(1));

        ResponseEntity<String> daily = get("/actuator/health/daily");

        assertThat(daily.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(daily.getBody()).isEqualTo("{\"status\":\"STALE\"}").doesNotContain("UP");
        assertOthersUp();
    }

    @Test
    @DisplayName("table not readable: daily 503, the other two still 200 UP")
    void should_return503OnlyOnDaily_when_rowNotReadable() {
        storeAccepted(Duration.ofHours(1));
        WatchState broken = mock(WatchState.class);
        when(broken.row(anyString())).thenThrow(new IllegalStateException("down"));
        ReflectionTestUtils.setField(state, "watchState", broken);
        state.refresh();

        assertThat(get("/actuator/health/daily").getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertOthersUp();
    }

    @Test
    @DisplayName("the request itself reads nothing")
    void should_notReadTable_when_dailyRequested() {
        storeAccepted(Duration.ofHours(1));
        WatchState watched = mock(WatchState.class);
        ReflectionTestUtils.setField(state, "watchState", watched);

        get("/actuator/health/daily");

        verifyNoInteractions(watched);
    }

    @Test
    @DisplayName("the component path is not public")
    void should_denyComponentPath_when_requestedAnonymously() {
        assertThat(get("/actuator/health/dailyMail").getStatusCode().value()).isIn(401, 403, 404);
        assertThat(get("/actuator/health/daily/dailyMail").getStatusCode().value()).isIn(401, 403, 404);
    }
}
