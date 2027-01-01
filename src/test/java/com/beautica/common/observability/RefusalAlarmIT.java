package com.beautica.common.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Phase 786 (REL-37) — the refusal alarm on real PostgreSQL with a moving clock. The alarm writes inline here
 * ({@link SyncTaskExecutor}); the off-thread hand-off is covered by {@code AppCheckGuardIT}.
 */
@DisplayName("RefusalAlarm — streaks, window, cooldown and restart on watch_state (phase 786)")
class RefusalAlarmIT extends AbstractIntegrationTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(RefusalAlarm.class);
    private RefusalAlarm alarm;

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
        alarm = newAlarm();
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private RefusalAlarm newAlarm() {
        return new RefusalAlarm(new WatchState(jdbcTemplate, new SyncTaskExecutor()), new AppCheckProperties(), clock);
    }

    private void refuse(String build, int times) {
        for (int i = 0; i < times; i++) {
            alarm.refused(build, "missing");
        }
    }

    private List<ILoggingEvent> errors() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }

    @Test
    @DisplayName("two refusals nothing, the third one ERROR with the exact line, the fourth none")
    void should_alarmOnceAtThreshold_when_buildRefused() {
        alarm.accepted("23", "app-1");
        clock.advance(Duration.ofMinutes(12));

        refuse("24", 2);
        assertThat(errors()).isEmpty();
        refuse("24", 1);
        refuse("24", 1);

        assertThat(errors()).singleElement().satisfies(e -> {
            assertThat(e.getFormattedMessage()).isEqualTo("External call failed service=app-check op=verify "
                    + "http=- reason=all_refused to=- "
                    + "detail=build=24 result=missing streak=3 last_ok=never last_ok_any=12min");
            assertThat(e.getMDCPropertyMap())
                    .containsEntry(ExternalCallFailure.TAG_SERVICE, "app-check")
                    .containsEntry(ExternalCallFailure.TAG_REASON, "all_refused");
        });
    }

    @Test
    @DisplayName("the line says how long ago this build, and any build, last passed")
    void should_reportBothAges_when_buildPassedBefore() {
        alarm.accepted("24", null);
        clock.advance(Duration.ofMinutes(50));
        alarm.accepted("23", null);
        clock.advance(Duration.ofMinutes(10));

        refuse("24", 3);

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .endsWith("streak=3 last_ok=60min last_ok_any=10min"));
    }

    @Test
    @DisplayName("an accepted request after two refusals resets the streak")
    void should_resetStreak_when_requestAccepted() {
        refuse("24", 2);

        alarm.accepted("24", null);
        refuse("24", 2);

        assertThat(errors()).isEmpty();
        assertThat(jdbcTemplate.queryForMap("SELECT streak, ok_count, refused_count FROM watch_state "
                + "WHERE name = 'app-check:24'"))
                .containsEntry("streak", 2).containsEntry("ok_count", 1L).containsEntry("refused_count", 4L);
    }

    @Test
    @DisplayName("a first refusal 72 h minus 1 s old still counts")
    void should_alarm_when_firstRefusalStillInsideWindow() {
        refuse("24", 2);
        clock.advance(Duration.ofHours(72).minus(SECOND));

        refuse("24", 1);

        assertThat(errors()).hasSize(1);
    }

    @Test
    @DisplayName("a first refusal 72 h plus 1 s old starts the streak again at 1")
    void should_restartStreak_when_firstRefusalOlderThanWindow() {
        refuse("24", 2);
        clock.advance(Duration.ofHours(72).plus(SECOND));

        refuse("24", 1);

        assertThat(errors()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT streak FROM watch_state WHERE name = 'app-check:24'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("cooldown: nothing at 6 h minus 1 s, one more at 6 h")
    void should_alarmAgain_when_cooldownPassed() {
        refuse("24", 3);
        clock.advance(Duration.ofHours(6).minus(SECOND));
        refuse("24", 1);
        assertThat(errors()).hasSize(1);

        clock.advance(SECOND);
        refuse("24", 1);

        assertThat(errors()).hasSize(2);
    }

    @Test
    @DisplayName("the count survives a restart: two refusals, a new application context, one more: one ERROR")
    void should_alarm_when_streakSpansRestart() {
        ApplicationContextRunner application = new ApplicationContextRunner()
                .withBean(JdbcTemplate.class, () -> jdbcTemplate)
                .withBean("watchStateExecutor", SyncTaskExecutor.class, (Supplier<SyncTaskExecutor>) SyncTaskExecutor::new)
                .withBean(AppCheckProperties.class, () -> {
                    AppCheckProperties properties = new AppCheckProperties();
                    properties.setMode(AppCheckMode.OFF);
                    return properties;
                })
                .withBean(Clock.class, () -> clock)
                .withBean(WatchState.class)
                .withBean(RefusalAlarm.class);

        application.run(context -> {
            context.getBean(RefusalAlarm.class).refused("24", "missing");
            context.getBean(RefusalAlarm.class).refused("24", "missing");
        });
        assertThat(errors()).isEmpty();
        application.run(context -> context.getBean(RefusalAlarm.class).refused("24", "missing"));

        assertThat(errors()).hasSize(1);
    }

    @Test
    @DisplayName("unknown build: 29 refusals nothing, the 30th one ERROR with its own reason")
    void should_alarmAtThirty_when_buildUnknown() {
        refuse(RefusalAlarm.OTHER_BUILD, 29);
        assertThat(errors()).isEmpty();

        refuse(RefusalAlarm.OTHER_BUILD, 1);

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getMDCPropertyMap())
                .containsEntry(ExternalCallFailure.TAG_REASON, "all_refused_no_build"));
    }

    @Test
    @DisplayName("builds and the unknown bucket share no streak, reset or cooldown")
    void should_keepStreaksApart_when_buildsDiffer() {
        refuse("23", 2);
        refuse("24", 2);
        refuse(RefusalAlarm.OTHER_BUILD, 2);
        assertThat(errors()).isEmpty();

        alarm.accepted("23", null);
        refuse("24", 1);
        assertThat(errors()).as("the pass of build 23 did not reset build 24").hasSize(1);

        refuse("23", 3);
        assertThat(errors()).as("build 24's cooldown does not silence build 23").hasSize(2);

        refuse(RefusalAlarm.OTHER_BUILD, 28);
        assertThat(errors()).as("nor the unknown-build reason").hasSize(3);
    }

    @Test
    @DisplayName("793 D23: the count of the build throws, the proof row is there")
    void should_keepProofRow_when_buildCountThrows() {
        WatchState broken = spy(new WatchState(jdbcTemplate, new SyncTaskExecutor()));
        doThrow(new DataAccessResourceFailureException("down")).when(broken)
                .countOk(eq("app-check:24"), any(Instant.class));

        new RefusalAlarm(broken, new AppCheckProperties(), clock).accepted("24", "app-1");

        assertThat(jdbcTemplate.queryForList("SELECT name FROM watch_state", String.class))
                .containsExactly("app-check-proof:app-1");
    }

    @RepeatedTest(20)
    @DisplayName("50 refusals at once from two instances: refused_count is 50, exactly one ERROR")
    void should_countEveryRefusalAndAlarmOnce_when_twoInstancesRace() throws Exception {
        RefusalAlarm second = newAlarm();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(50);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                RefusalAlarm instance = i % 2 == 0 ? alarm : second;
                calls.add(threads.submit(() -> {
                    start.await();
                    instance.refused("24", "missing");
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> call : calls) {
                call.get(30, TimeUnit.SECONDS);
            }
        } finally {
            threads.shutdownNow();
        }

        assertThat(jdbcTemplate.queryForObject("SELECT refused_count FROM watch_state WHERE name = 'app-check:24'",
                Long.class)).isEqualTo(50L);
        assertThat(errors()).hasSize(1);
    }
}
