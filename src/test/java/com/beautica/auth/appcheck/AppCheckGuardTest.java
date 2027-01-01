package com.beautica.auth.appcheck;

import com.beautica.common.exception.IdentityException;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.web.RequestIdFilter;
import com.beautica.config.ClientVersionProperties;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AppCheckGuard — verify counter registration (B514, AUTH-54)")
class AppCheckGuardTest {

    private static final String ROUTE = "/api/v1/auth/register/phone/otp/send";

    @Mock
    private AppCheckVerifier verifier;

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final AtomicInteger metersAdded = new AtomicInteger();
    private AppCheckGuard guard;

    @Mock
    private RefusalAlarm refusalAlarm;

    /** Phase 793: the existing cases start from "proven". */
    private AppCheckProofs proofs = AppCheckProofTestSupport.standIn(true);

    private AppCheckGuard newGuard(AppCheckProperties properties, AppCheckReplayStore replayStore,
                                   int minBuild, int latestBuild) {
        return new AppCheckGuard(verifier, properties, meterRegistry, replayStore, refusalAlarm,
                new ClientVersionProperties(new ClientVersionProperties.Android(minBuild, latestBuild,
                        "https://play.google.com/store/apps/details?id=com.beautica.app"), null), proofs);
    }

    private AppCheckGuard newGuard(AppCheckProperties properties) {
        return newGuard(properties, new AppCheckReplayStore(Clock.systemUTC()), 0, 0);
    }

    @BeforeEach
    void setUp() {
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(AppCheckMode.LOG_ONLY);
        meterRegistry.config().onMeterAdded(meter -> metersAdded.incrementAndGet());
        guard = newGuard(properties);
    }

    /** A verification without {@code jti} (replay mode LOG_ONLY by default: passes untracked). */
    private static AppCheckVerifier.Verification verification(AppCheckVerifier.Result result) {
        return new AppCheckVerifier.Verification(result, null, null, null);
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", ROUTE);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, ROUTE);
        return request;
    }

    @Test
    @DisplayName("repeated requests with the same result, endpoint and mode reuse one cached counter")
    void should_reuseCachedCounter_when_sameTagsRepeat() {
        when(verifier.verifyToken(any())).thenReturn(verification(AppCheckVerifier.Result.VALID));
        guard.check(request());
        Counter counter = meterRegistry.find(AppCheckGuard.METRIC).tag("result", "valid").counter();
        meterRegistry.remove(counter);

        guard.check(request());
        guard.check(request());

        assertThat(counter.count()).as("later requests incremented the cached counter").isEqualTo(3);
        assertThat(metersAdded.get()).as("the counter was registered once, not per request").isEqualTo(1);
    }

    @Test
    @DisplayName("each distinct result gets its own counter tagged with endpoint and mode")
    void should_countPerResult_when_resultsDiffer() {
        when(verifier.verifyToken(any())).thenReturn(verification(AppCheckVerifier.Result.VALID),
                verification(AppCheckVerifier.Result.MISSING));

        guard.check(request());
        guard.check(request());

        for (String result : new String[] {"valid", "missing"}) {
            Counter counter = meterRegistry.find(AppCheckGuard.METRIC).tag("result", result)
                    .tag("endpoint", "POST " + ROUTE).tag("mode", "LOG_ONLY").counter();
            assertThat(counter).as(result).isNotNull();
            assertThat(counter.count()).as(result).isEqualTo(1);
        }
    }

    // ── B516 — checkCurrentRequest (forgot / change password SMS branch) ──────

    private AppCheckGuard guardIn(AppCheckMode mode) {
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(mode);
        return newGuard(properties);
    }

    @org.junit.jupiter.api.AfterEach
    void unbindRequest() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("B516: checkCurrentRequest verifies the header of the request bound to the thread")
    void should_verifyBoundRequestHeader_when_checkCurrentRequest() {
        MockHttpServletRequest request = request();
        request.addHeader(AppCheckGuard.HEADER, "token-value");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        when(verifier.verifyToken("token-value")).thenReturn(verification(AppCheckVerifier.Result.INVALID));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> guardIn(AppCheckMode.ENFORCE).checkCurrentRequest())
                .isInstanceOfSatisfying(com.beautica.common.exception.IdentityException.class, e ->
                        assertThat(e.getCode())
                                .isEqualTo(com.beautica.common.exception.IdentityException.Code.APP_CHECK_FAILED));
    }

    @Test
    @DisplayName("B516: checkCurrentRequest without a bound request fails closed in ENFORCE")
    void should_failClosed_when_noRequestBoundInEnforce() {
        when(verifier.verify(null)).thenReturn(AppCheckVerifier.Result.MISSING);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> guardIn(AppCheckMode.ENFORCE).checkCurrentRequest())
                .isInstanceOf(com.beautica.common.exception.IdentityException.class);
    }

    @ParameterizedTest
    @EnumSource(value = AppCheckMode.class, names = {"LOG_ONLY", "ENFORCE"})
    @DisplayName("786 D7: checkCurrentRequest without a bound request reports one refusal of the unknown build")
    void should_reportOneRefusal_when_noRequestBound(AppCheckMode mode) {
        when(verifier.verify(null)).thenReturn(AppCheckVerifier.Result.MISSING);

        try {
            guardIn(mode).checkCurrentRequest();
        } catch (IdentityException expectedInEnforce) {
            // fail-closed answer is pinned above
        }

        verify(refusalAlarm).refused("other", "missing");
        verifyNoMoreInteractions(refusalAlarm);
    }

    @Test
    @DisplayName("B516: checkCurrentRequest is a no-op in OFF")
    void should_doNothing_when_modeOff() {
        guardIn(AppCheckMode.OFF).checkCurrentRequest();

        org.mockito.Mockito.verifyNoInteractions(verifier);
    }

    // ── 786: D7 — exactly one decision per request ─────────────────────────

    /** What the guard must report to the alarm. */
    private enum Decision { PROOF, ACCEPTED, REFUSED, NEITHER }

    private static final Instant EXPIRES = Instant.parse("2099-01-01T00:00:00Z");

    @ParameterizedTest(name = "{0}, replay {1}, mode {3} -> {2}")
    @MethodSource("decisionTable")
    @DisplayName("786 D7: every token state x replay mode x mode reports at most one decision, proof on first use only")
    void should_reportExactlyOneDecision_when_requestChecked(String token, AppCheckMode replayMode,
                                                             Decision expected, AppCheckMode mode) {
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(mode);
        properties.setReplayMode(replayMode);
        AppCheckReplayStore replayStore = new AppCheckReplayStore(Clock.systemUTC());
        if (token.equals("VALID_REUSED")) {
            replayStore.markFirstUse("jti", EXPIRES);
        }
        when(verifier.verifyToken(any())).thenReturn(switch (token) {
            case "VALID_FIRST", "VALID_REUSED" -> new AppCheckVerifier.Verification(
                    AppCheckVerifier.Result.VALID, "jti", EXPIRES, "app-1");
            case "VALID_NO_JTI" -> new AppCheckVerifier.Verification(
                    AppCheckVerifier.Result.VALID, null, EXPIRES, "app-1");
            default -> verification(AppCheckVerifier.Result.valueOf(token));
        });
        AppCheckGuard subject = newGuard(properties, replayStore, 0, 0);

        try {
            subject.check(request());
        } catch (IdentityException expectedRejection) {
            // the answer is pinned by the replay / IT suites; only the reported decision matters here
        }

        switch (expected) {
            case PROOF -> verify(refusalAlarm).accepted("other", "app-1");
            case ACCEPTED -> verify(refusalAlarm).accepted("other", null);
            case REFUSED -> verify(refusalAlarm).refused(eq("other"), anyString());
            case NEITHER -> { }
        }
        verifyNoMoreInteractions(refusalAlarm);
    }

    static Stream<Arguments> decisionTable() {
        String table = """
                MISSING      OFF      REFUSED
                MISSING      LOG_ONLY REFUSED
                MISSING      ENFORCE  REFUSED
                INVALID      OFF      REFUSED
                INVALID      LOG_ONLY REFUSED
                INVALID      ENFORCE  REFUSED
                UNAVAILABLE  OFF      REFUSED
                UNAVAILABLE  LOG_ONLY REFUSED
                UNAVAILABLE  ENFORCE  REFUSED
                VALID_FIRST  OFF      PROOF
                VALID_FIRST  LOG_ONLY PROOF
                VALID_FIRST  ENFORCE  PROOF
                VALID_NO_JTI OFF      ACCEPTED
                VALID_NO_JTI LOG_ONLY ACCEPTED
                VALID_NO_JTI ENFORCE  REFUSED
                VALID_REUSED OFF      ACCEPTED
                VALID_REUSED LOG_ONLY NEITHER
                VALID_REUSED ENFORCE  REFUSED
                """;
        return table.lines().map(line -> line.split("\\s+")).flatMap(row -> Stream.of(
                        AppCheckMode.LOG_ONLY, AppCheckMode.ENFORCE)
                .map(mode -> Arguments.of(row[0], AppCheckMode.valueOf(row[1]), Decision.valueOf(row[2]), mode)));
    }

    @Test
    @DisplayName("786 D7: mode OFF reports nothing")
    void should_reportNothing_when_modeOff() {
        guardIn(AppCheckMode.OFF).check(request());

        verifyNoInteractions(refusalAlarm);
    }

    // ── 786: D4 — one streak per plausible build ───────────────────────────

    @ParameterizedTest(name = "min {0}, latest {1}, header {2} -> build {3}")
    @CsvSource({
            "10, 20, 1.0.0+9,    other",
            "10, 20, 1.0.0+10,   10",
            "10, 20, 1.0.0+25,   25",
            "10, 20, 1.0.0+26,   other",
            "10, 20, 1.0.0+024,  24",
            "10, 20, 24,         other",
            "10, 20, 1.0.0+abc,  other",
            "10, 20, '',         other",
            "0,  0,  1.0.0+0,    other",
            "0,  0,  1.0.0+1,    1",
            "0,  0,  1.0.0+1000, 1000",
            "0,  0,  1.0.0+1001, other"})
    @DisplayName("786 D4: the build of X-App-Version counts only inside the plausible window")
    void should_nameStreakByBuild_when_appVersionPlausible(int min, int latest, String header, String build) {
        when(verifier.verifyToken(any())).thenReturn(verification(AppCheckVerifier.Result.MISSING));
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(AppCheckMode.LOG_ONLY);
        MDC.put(RequestIdFilter.APP_VERSION_MDC_KEY, header);

        try {
            newGuard(properties, new AppCheckReplayStore(Clock.systemUTC()), min, latest).check(request());
        } finally {
            MDC.remove(RequestIdFilter.APP_VERSION_MDC_KEY);
        }

        verify(refusalAlarm).refused(build, "missing");
    }

    // ── 793: blocks only once proven ───────────────────────────────────────

    /** What the guard does with the request, and whether it counts as let through or proves. */
    private enum Answer { PASS, OPEN, BLOCK, PROVE }

    /** Columns: main mode OFF, LOG_ONLY, ENFORCE, each not proven then proven. */
    static Stream<Arguments> proofTable() {
        String table = """
                MISSING      OFF      PASS PASS OPEN  OPEN  OPEN  BLOCK
                MISSING      LOG_ONLY PASS PASS OPEN  OPEN  OPEN  BLOCK
                MISSING      ENFORCE  PASS PASS OPEN  OPEN  OPEN  BLOCK
                INVALID      OFF      PASS PASS OPEN  OPEN  OPEN  BLOCK
                INVALID      LOG_ONLY PASS PASS OPEN  OPEN  OPEN  BLOCK
                INVALID      ENFORCE  PASS PASS OPEN  OPEN  OPEN  BLOCK
                UNAVAILABLE  OFF      PASS PASS OPEN  OPEN  OPEN  BLOCK
                UNAVAILABLE  LOG_ONLY PASS PASS OPEN  OPEN  OPEN  BLOCK
                UNAVAILABLE  ENFORCE  PASS PASS OPEN  OPEN  OPEN  BLOCK
                VALID_FIRST  OFF      PASS PASS PROVE PROVE PROVE PROVE
                VALID_FIRST  LOG_ONLY PASS PASS PROVE PROVE PROVE PROVE
                VALID_FIRST  ENFORCE  PASS PASS PROVE PROVE PROVE PROVE
                VALID_NO_JTI OFF      PASS PASS PASS  PASS  PASS  PASS
                VALID_NO_JTI LOG_ONLY PASS PASS PASS  PASS  PASS  PASS
                VALID_NO_JTI ENFORCE  PASS PASS OPEN  BLOCK OPEN  BLOCK
                VALID_REUSED OFF      PASS PASS PASS  PASS  PASS  PASS
                VALID_REUSED LOG_ONLY PASS PASS OPEN  OPEN  OPEN  PASS
                VALID_REUSED ENFORCE  PASS PASS OPEN  BLOCK OPEN  BLOCK
                """;
        return table.lines().map(line -> line.split("\\s+")).flatMap(row -> IntStream.range(0, 6)
                .mapToObj(column -> Arguments.of(row[0], AppCheckMode.valueOf(row[1]),
                        AppCheckMode.values()[column / 2], column % 2 == 1, Answer.valueOf(row[2 + column]))));
    }

    @ParameterizedTest(name = "{0}, replay {1}, mode {2}, proven {3} -> {4}")
    @MethodSource("proofTable")
    @DisplayName("793 D1: every result x reuse mode x mode x proven: blocks only when proven, counts what passes open")
    void should_blockOnlyWhenProven_when_requestChecked(String token, AppCheckMode replayMode, AppCheckMode mode,
                                                        boolean proven, Answer expected) {
        proofs = AppCheckProofTestSupport.standIn(proven);
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(mode);
        properties.setReplayMode(replayMode);
        AppCheckReplayStore replayStore = new AppCheckReplayStore(Clock.systemUTC());
        if (token.equals("VALID_REUSED")) {
            replayStore.markFirstUse("jti", EXPIRES);
        }
        if (mode != AppCheckMode.OFF) {
            when(verifier.verifyToken(any())).thenReturn(switch (token) {
                case "VALID_FIRST", "VALID_REUSED" -> new AppCheckVerifier.Verification(
                        AppCheckVerifier.Result.VALID, "jti", EXPIRES, "app-1");
                case "VALID_NO_JTI" -> new AppCheckVerifier.Verification(
                        AppCheckVerifier.Result.VALID, null, EXPIRES, "app-1");
                default -> verification(AppCheckVerifier.Result.valueOf(token));
            });
        }
        AppCheckGuard subject = newGuard(properties, replayStore, 0, 0);

        if (expected == Answer.BLOCK) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> subject.check(request()))
                    .isInstanceOf(IdentityException.class);
        } else {
            org.assertj.core.api.Assertions.assertThatCode(() -> subject.check(request())).doesNotThrowAnyException();
        }

        verify(proofs, times(expected == Answer.OPEN ? 1 : 0)).letThrough();
        verify(proofs, times(expected == Answer.PROVE ? 1 : 0)).prove(anyString());
        verify(proofs, times(token.equals("VALID_NO_JTI") && mode != AppCheckMode.OFF ? 1 : 0)).sawNoJti();
    }

    @ParameterizedTest
    @EnumSource(value = AppCheckVerifier.Result.class, names = {"MISSING", "INVALID"})
    @DisplayName("793: ENFORCE and not proven: the request passes and still counts as refused for 786")
    void should_countAsRefused_when_notProvenAndLetThrough(AppCheckVerifier.Result result) {
        proofs = AppCheckProofTestSupport.standIn(false);
        when(verifier.verifyToken(any())).thenReturn(verification(result));

        guardIn(AppCheckMode.ENFORCE).check(request());

        verify(refusalAlarm).refused("other", result.tag());
        verify(proofs).letThrough();
    }

    @Test
    @DisplayName("793: checkCurrentRequest without a bound request passes and is counted while not proven")
    void should_passAndCount_when_noRequestBoundAndNotProven() {
        proofs = AppCheckProofTestSupport.standIn(false);
        when(verifier.verify(null)).thenReturn(AppCheckVerifier.Result.MISSING);

        guardIn(AppCheckMode.ENFORCE).checkCurrentRequest();

        verify(proofs).letThrough();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sub", "exp"})
    @DisplayName("793 D18: a signed token without sub or without exp is INVALID, nothing thrown, no proof")
    void should_makeNoProof_when_signedTokenLacksSubOrExp(String claim) {
        Instant now = Instant.parse("2027-01-02T10:00:00Z");
        AppCheckJwks jwks = mock(AppCheckJwks.class);
        when(jwks.keyFor(AppCheckTestTokens.KID)).thenReturn(Optional.of(AppCheckTestTokens.publicKey()));
        AppCheckVerifier real = AppCheckTestTokens.verifier(jwks, Clock.fixed(now, ZoneOffset.UTC));
        String token = AppCheckTestTokens.token(now, builder -> claim.equals("sub")
                ? builder.subject(null).id("jti")
                : builder.expiration(null).id("jti"));
        AppCheckProperties properties = new AppCheckProperties();
        properties.setMode(AppCheckMode.ENFORCE);
        AppCheckGuard subject = new AppCheckGuard(real, properties, meterRegistry,
                new AppCheckReplayStore(Clock.systemUTC()), refusalAlarm,
                new ClientVersionProperties(new ClientVersionProperties.Android(0, 0, "https://play.google.com/x"),
                        null), proofs);
        MockHttpServletRequest request = request();
        request.addHeader(AppCheckGuard.HEADER, token);

        assertThat(real.verify(token)).isEqualTo(AppCheckVerifier.Result.INVALID);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> subject.check(request))
                .isInstanceOf(IdentityException.class);
        verify(proofs, times(0)).prove(anyString());
    }
}
