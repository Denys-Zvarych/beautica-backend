package com.beautica.auth.appcheck;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckLogOnlyAlarm;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Phase 793 — the proof memory and its alarms against the real {@code watch_state} table with a moving clock; writes run
 * inline. A "restart" is a new {@link AppCheckProofs} over the same table.
 */
@DisplayName("AppCheckProofs — proof memory and alarms (phase 793)")
class AppCheckProofsTest extends AbstractIntegrationTest {

    private static final Duration SECOND = Duration.ofSeconds(1);
    private static final String ANDROID = "1:123456789012:android:0123456789abcdef";
    private static final String IOS = "1:123456789012:ios:fedcba9876543210";

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final List<Logger> loggers = List.of((Logger) LoggerFactory.getLogger(AppCheckProofs.class),
            (Logger) LoggerFactory.getLogger(AppCheckLogOnlyAlarm.class));

    @BeforeEach
    void attach() {
        logs.start();
        loggers.forEach(logger -> logger.addAppender(logs));
    }

    @AfterEach
    void detach() {
        loggers.forEach(logger -> logger.detachAppender(logs));
    }

    private WatchState watchState() {
        return new WatchState(jdbcTemplate, new SyncTaskExecutor());
    }

    private static AppCheckProperties properties(AppCheckMode mode, String... appIds) {
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(mode);
        properties.setProjectNumber(AppCheckTestTokens.PROJECT_NUMBER);
        properties.setAppIds(appIds.length == 0 ? List.of(ANDROID) : List.of(appIds));
        return properties;
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<AppCheckLogOnlyAlarm> provider(boolean prod) {
        ObjectProvider<AppCheckLogOnlyAlarm> provider = mock(ObjectProvider.class);
        if (prod) {
            doAnswer(call -> {
                call.<Consumer<AppCheckLogOnlyAlarm>>getArgument(0).accept(new AppCheckLogOnlyAlarm());
                return null;
            }).when(provider).ifAvailable(any());
        }
        return provider;
    }

    private AppCheckProofs proofs(AppCheckProperties properties, WatchState state, boolean prod) {
        AppCheckProofs proofs = new AppCheckProofs(properties, state, clock, provider(prod));
        proofs.readAtStart();
        return proofs;
    }

    private AppCheckProofs proofs(AppCheckMode mode) {
        return proofs(properties(mode), watchState(), false);
    }

    private List<String> errors() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<String> errors(String reason) {
        return errors().stream().filter(line -> line.contains("reason=" + reason + " ")).toList();
    }

    private static void letThrough(AppCheckProofs proofs, int times) {
        for (int i = 0; i < times; i++) {
            proofs.letThrough();
        }
    }

    private void storeProof(String appId, Duration ago) {
        jdbcTemplate.update("INSERT INTO watch_state (name, last_ok_at, ok_count) VALUES (?, ?, 1)",
                RefusalAlarm.PROOF_PREFIX + appId, clock.instant().minus(ago).atOffset(ZoneOffset.UTC));
    }

    @Test
    @DisplayName("D7: 100 let through nothing, the 101st one open_volume, then 6 h cooldown")
    void should_raiseOpenVolume_when_moreThanHundred() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);

        letThrough(proofs, 100);
        assertThat(errors("open_volume")).isEmpty();
        letThrough(proofs, 1);
        letThrough(proofs, 1);

        assertThat(errors("open_volume")).singleElement().asString()
                .contains("detail=last_ok=never passed=101 first=0min last=0min missing=android:abcdef");

        clock.advance(Duration.ofHours(6).minus(SECOND));
        letThrough(proofs, 1);
        assertThat(errors("open_volume")).hasSize(1);
        clock.advance(SECOND);
        letThrough(proofs, 1);
        assertThat(errors("open_volume")).hasSize(2);
    }

    @Test
    @DisplayName("D7: the count survives a restart after the 60th")
    void should_raiseOpenVolume_when_countSpansRestart() {
        letThrough(proofs(AppCheckMode.LOG_ONLY), 60);

        letThrough(proofs(AppCheckMode.LOG_ONLY), 41);

        assertThat(errors("open_volume")).hasSize(1);
    }

    @Test
    @DisplayName("D15: 60, then 24 h + 1 s, then 60: nothing")
    void should_raiseNothing_when_countOlderThanWindow() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        letThrough(proofs, 60);
        clock.advance(Duration.ofHours(24).plus(SECOND));

        letThrough(proofs, 60);

        assertThat(errors("open_volume")).isEmpty();
    }

    @Test
    @DisplayName("D6/D16: not_proven says never, passed=0 without a row, and the short ids survive PiiRedactor")
    void should_describeNeverAndZero_when_nothingSeen() {
        AppCheckProofs proofs = proofs(properties(AppCheckMode.ENFORCE, ANDROID, IOS), watchState(), false);

        proofs.tick();

        assertThat(errors()).singleElement().asString().isEqualTo("External call failed service=app-check op=proof "
                + "http=- reason=not_proven to=- "
                + "detail=last_ok=never passed=0 missing=android:abcdef,ios:543210");
    }

    @Test
    @DisplayName("D6/D16: age of the last good token, the ids without one, and passed/first/last from the row")
    void should_describeAgesAndCounts_when_rowsExist() {
        AppCheckProperties properties = properties(AppCheckMode.LOG_ONLY, ANDROID, IOS);
        AppCheckProofs proofs = proofs(properties, watchState(), true);
        storeProof(ANDROID, Duration.ofMinutes(3));
        letThrough(proofs, 1);
        clock.advance(Duration.ofMinutes(10));
        letThrough(proofs, 1);
        clock.advance(Duration.ofMinutes(5));

        proofs.tick();

        assertThat(errors()).singleElement().asString()
                .contains("reason=log_only ")
                .contains("detail=ENFORCE only if last_ok is newer than the repair; ")
                .endsWith("; last_ok=18min passed=2 first=15min last=5min missing=ios:543210");
    }

    @Test
    @DisplayName("D6: log_only on prod once per 6 h, -1 s nothing, also with a restart between")
    void should_repeatLogOnly_when_sixHoursPassed() {
        AppCheckProperties properties = properties(AppCheckMode.LOG_ONLY);
        proofs(properties, watchState(), true).tick();
        clock.advance(Duration.ofHours(6).minus(SECOND));

        AppCheckProofs restarted = proofs(properties, watchState(), true);
        restarted.tick();
        assertThat(errors("log_only")).hasSize(1);
        clock.advance(SECOND);
        restarted.tick();

        assertThat(errors("log_only")).hasSize(2);
    }

    @Test
    @DisplayName("D17: a change of mode is reported at once (log_only right after not_proven)")
    void should_reportAtOnce_when_modeChanges() {
        proofs(AppCheckMode.ENFORCE).tick();

        proofs(properties(AppCheckMode.LOG_ONLY), watchState(), true).tick();

        assertThat(errors()).hasSize(2);
        assertThat(errors("log_only")).hasSize(1);
    }

    @Test
    @DisplayName("D6: no log_only outside prod, nothing at all in OFF")
    void should_raiseNothing_when_stagingLogOnlyOrOff() {
        proofs(properties(AppCheckMode.LOG_ONLY), watchState(), false).tick();
        proofs(properties(AppCheckMode.OFF), watchState(), true).tick();

        assertThat(errors()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM watch_state", Integer.class)).isZero();
    }

    @Test
    @DisplayName("D11: the minute job takes over a row written by another instance, and no alarm once proven")
    void should_becomeProven_when_otherInstanceStoredProof() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        assertThat(proofs.isProven()).isFalse();
        storeProof(IOS, Duration.ZERO);

        proofs.tick();

        assertThat(proofs.isProven()).isTrue();
        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("D2: once proven, a deleted row does not reopen this instance")
    void should_stayProven_when_rowDisappears() {
        storeProof(ANDROID, Duration.ZERO);
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        jdbcTemplate.update("DELETE FROM watch_state");

        proofs.tick();

        assertThat(proofs.isProven()).isTrue();
    }

    @Test
    @DisplayName("D11: a failed read blocks, and a good read a minute later corrects it to not proven or to proven")
    void should_blockThenCorrect_when_readFails() {
        WatchState broken = spy(watchState());
        doThrow(new DataAccessResourceFailureException("down")).when(broken).rows(anyString());
        AppCheckProofs open = proofs(properties(AppCheckMode.ENFORCE), broken, false);
        AppCheckProofs closed = proofs(properties(AppCheckMode.ENFORCE), broken, false);

        assertThat(open.isProven()).as("read failed: treated as proven").isTrue();
        assertThatCode(open::tick).doesNotThrowAnyException();
        assertThat(errors()).as("no not_proven alarm while unreadable").isEmpty();

        doReturn(List.of()).when(broken).rows(anyString());
        open.tick();
        assertThat(open.isProven()).isFalse();

        doReturn(List.of(new WatchState.Row(RefusalAlarm.PROOF_PREFIX + ANDROID, clock.instant(), 0, null, null)))
                .when(broken).rows(anyString());
        closed.tick();
        assertThat(closed.isProven()).isTrue();
    }

    @Test
    @DisplayName("D17: a claim that fails is a WARN and nothing is thrown")
    void should_warnOnly_when_claimFails() {
        WatchState broken = spy(watchState());
        doThrow(new DataAccessResourceFailureException("down")).when(broken).claimAlert(anyString(), any(), any());
        AppCheckProofs proofs = proofs(properties(AppCheckMode.ENFORCE), broken, false);

        assertThatCode(proofs::tick).doesNotThrowAnyException();

        assertThat(errors()).isEmpty();
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(1);
    }

    @Test
    @DisplayName("D11: the start line says mode and proven")
    void should_logStartLine_when_started() {
        proofs(AppCheckMode.ENFORCE);
        storeProof(ANDROID, Duration.ZERO);
        proofs(AppCheckMode.LOG_ONLY);

        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsSubsequence("app-check start mode=ENFORCE proven=no",
                        "app-check start mode=LOG_ONLY proven=yes");
    }

    @Test
    @DisplayName("D13: LOG_ONLY with a mistyped id raises bad_app_id with the id cut; ENFORCE and a good id nothing")
    void should_raiseBadAppId_when_logOnlyAndMalformed() {
        String foreign = "1:999999999999:android:0123456789abcdef";
        proofs(properties(AppCheckMode.LOG_ONLY, foreign), watchState(), false).reportMalformedAppIds();
        proofs(AppCheckMode.LOG_ONLY).reportMalformedAppIds();
        proofs(AppCheckMode.ENFORCE).reportMalformedAppIds();

        assertThat(errors()).singleElement().asString().contains("reason=bad_app_id ").endsWith("ids=android:abcdef");
    }

    // ── D19: a token without jti ───────────────────────────────────────────

    @Test
    @DisplayName("D19: the detail ends with no_jti=<age> while the row exists, after PiiRedactor; no field without it")
    void should_endWithNoJtiAge_when_rowExists() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        proofs.tick();
        assertThat(errors()).singleElement().asString().doesNotContain("no_jti");
        proofs.sawNoJti();
        clock.advance(Duration.ofMinutes(3));
        jdbcTemplate.update("DELETE FROM watch_state WHERE name LIKE 'app-check-alarm:%'");

        proofs.tick();

        assertThat(errors()).hasSize(2).last().asString().endsWith("missing=android:abcdef no_jti=3min");
    }

    @Test
    @DisplayName("D19: a no_jti row alone does not switch blocking on, also after a restart")
    void should_stayOpen_when_onlyNoJtiRow() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        proofs.sawNoJti();
        proofs.tick();

        assertThat(proofs.isProven()).isFalse();
        assertThat(proofs(AppCheckMode.ENFORCE).isProven()).isFalse();
    }

    // ── D21, D22 ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("D21: the job's schedule comes from two properties with defaults 60000 and 0")
    void should_scheduleByProperties_when_annotated() throws NoSuchMethodException {
        Scheduled scheduled = AppCheckProofs.class.getMethod("tick").getAnnotation(Scheduled.class);

        assertThat(scheduled.fixedRateString()).isEqualTo("${app.auth.app-check.proof-job.interval-ms:60000}");
        assertThat(scheduled.initialDelayString()).isEqualTo("${app.auth.app-check.proof-job.initial-delay-ms:0}");
    }

    @Test
    @DisplayName("D22: LOG_ONLY with a bad project number or no id raises one bad_app_id each")
    void should_raiseBadAppId_when_projectNumberBadOrNoIds() {
        AppCheckProperties badNumber = properties(AppCheckMode.LOG_ONLY);
        badNumber.setProjectNumber("beautica-cb9fb");
        AppCheckProperties noIds = properties(AppCheckMode.LOG_ONLY);
        noIds.setAppIds(List.of());

        proofs(badNumber, watchState(), false).reportMalformedAppIds();
        proofs(noIds, watchState(), false).reportMalformedAppIds();

        assertThat(errors("bad_app_id")).hasSize(2);
        assertThat(errors().get(0)).endsWith("detail=project_number=bad");
        assertThat(errors().get(1)).endsWith("detail=ids=none");
    }

    @Test
    @DisplayName("an id without a platform is printed as ?: plus its last 6 characters")
    void should_printQuestionMark_when_idHasNoPlatform() {
        proofs(properties(AppCheckMode.LOG_ONLY, "1:123456789012:0123456789abcdef"), watchState(), false)
                .reportMalformedAppIds();

        assertThat(errors()).singleElement().asString().endsWith("ids=?:abcdef");
    }

    // ── D23: a proof counts as stored only when the row was seen or written ──

    private int proofOkCount() {
        return jdbcTemplate.queryForObject("SELECT COALESCE(SUM(ok_count), 0) FROM watch_state "
                + "WHERE name LIKE 'app-check-proof:%'", Integer.class);
    }

    /** What the guard does with a first use: the queued write, then the memory. */
    private void acceptFirstUse(AppCheckProofs proofs, WatchState writes) {
        new RefusalAlarm(writes, properties(AppCheckMode.ENFORCE), clock).accepted("24", ANDROID);
        proofs.prove(ANDROID);
    }

    @Test
    @DisplayName("D23: the first write lost on a full queue: the next tick writes the row, a restart is proven")
    void should_writeProof_when_queuedWriteRejected() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        acceptFirstUse(proofs, new WatchState(jdbcTemplate, task -> {
            throw new TaskRejectedException("full");
        }));
        assertThat(proofOkCount()).isZero();

        proofs.tick();

        assertThat(proofOkCount()).isEqualTo(1);
        assertThat(proofs(AppCheckMode.ENFORCE).isProven()).isTrue();
    }

    @Test
    @DisplayName("D23: the database throws on the first write and on the repeat: WARN, the one after it works")
    void should_repeatEveryMinute_when_writeThrows() {
        WatchState broken = spy(watchState());
        doThrow(new DataAccessResourceFailureException("down")).when(broken).countOk(anyString(), any());
        AppCheckProofs proofs = proofs(properties(AppCheckMode.ENFORCE), broken, false);
        acceptFirstUse(proofs, broken);

        assertThatCode(proofs::tick).doesNotThrowAnyException();
        assertThat(proofOkCount()).isZero();
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(1);
        doCallRealMethod().when(broken).countOk(anyString(), any());
        proofs.tick();

        assertThat(proofOkCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("D23: a row already there is left alone, and once confirmed a deleted row is not written again")
    void should_notWriteAgain_when_confirmed() {
        AppCheckProofs proofs = proofs(AppCheckMode.ENFORCE);
        acceptFirstUse(proofs, watchState());

        proofs.tick();
        assertThat(proofOkCount()).isEqualTo(1);
        jdbcTemplate.update("DELETE FROM watch_state");
        proofs.tick();

        assertThat(proofOkCount()).isZero();
    }
}
