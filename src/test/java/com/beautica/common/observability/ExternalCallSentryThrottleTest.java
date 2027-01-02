package com.beautica.common.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.sentry.SentryEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 441 audit-fix — fingerprint and per-(service, reason) budget of {@link ExternalCallSentryThrottle}. */
@DisplayName("ExternalCallSentryThrottle — fingerprint + per-(service, reason) Sentry budget")
class ExternalCallSentryThrottleTest {

    private static final Instant T0 = Instant.parse("2026-11-08T10:00:00Z");

    private final MutableClock clock = new MutableClock(T0);
    private final ExternalCallSentryThrottle throttle =
            new ExternalCallSentryThrottle(clock, SentryEventCapture.DEFAULT_LIMITS);

    private static SentryEvent externalEvent(String service, String reason) {
        SentryEvent event = new SentryEvent();
        event.setTag(ExternalCallFailure.TAG_SERVICE, service);
        event.setTag(ExternalCallFailure.TAG_REASON, reason);
        return event;
    }

    private int forwardedOf(int attempts, String service, String reason) {
        int forwarded = 0;
        for (int i = 0; i < attempts; i++) {
            if (throttle.apply(externalEvent(service, reason)) != null) {
                forwarded++;
            }
        }
        return forwarded;
    }

    @Test
    @DisplayName("an external-call event is fingerprinted [external-call, service, reason]")
    void should_setFingerprint_when_eventCarriesServiceAndReason() {
        SentryEvent event = externalEvent("fcm", "unregistered");

        SentryEvent result = throttle.apply(event);

        assertThat(result).isSameAs(event);
        assertThat(result.getFingerprints()).containsExactly("external-call", "fcm", "unregistered");
    }

    @Test
    @DisplayName("the first 5 events of a key in a window pass, the rest are dropped")
    void should_forwardOnlyFive_when_twentyIdenticalFailuresInOneWindow() {
        int forwarded = forwardedOf(20, "fcm", "unavailable");

        assertThat(forwarded).isEqualTo(5);
    }

    @Test
    @DisplayName("each distinct (service, reason) has its own budget — a flood of one never hides another")
    void should_keepSeparateBudgets_when_keysDiffer() {
        forwardedOf(50, "smsclub", "phone_invalid");

        assertThat(forwardedOf(1, "smsclub", "auth")).isEqualTo(1);
        assertThat(forwardedOf(1, "fcm", "phone_invalid")).isEqualTo(1);
    }

    @Test
    @DisplayName("a new window restores the budget")
    void should_forwardAgain_when_windowElapsed() {
        forwardedOf(10, "turnstile", "invalid_input_response");

        clock.advance(Duration.ofMinutes(10));

        assertThat(forwardedOf(10, "turnstile", "invalid_input_response")).isEqualTo(5);
    }

    @Test
    @DisplayName("a non-external event is never fingerprinted nor dropped, however many arrive")
    void should_leaveEventUntouched_when_noExternalCallTags() {
        List<SentryEvent> results = new ArrayList<>();

        for (int i = 0; i < 100; i++) {
            SentryEvent event = new SentryEvent();
            event.setTag(ExternalCallFailure.TAG_SERVICE, "fcm");
            results.add(throttle.apply(event));
        }

        assertThat(results).doesNotContainNull().allSatisfy(e -> assertThat(e.getFingerprints()).isNull());
        assertThat(throttle.trackedKeys()).isZero();
    }

    @Test
    @DisplayName("tracked keys are capped (LRU eviction), so memory stays bounded")
    void should_capTrackedKeys_when_manyDistinctReasons() {
        ExternalCallSentryThrottle small = new ExternalCallSentryThrottle(clock,
                new ExternalCallSentryLimitProperties(5, Duration.ofMinutes(10), 3, Duration.ofHours(24)));

        for (int i = 0; i < 50; i++) {
            small.apply(externalEvent("brevo-api", "reason_" + i));
        }

        assertThat(small.trackedKeys()).isEqualTo(3);
    }

    @Test
    @DisplayName("concurrent callers on one key never exceed the budget")
    void should_forwardExactlyFive_when_manyThreadsRaceOnOneKey() throws Exception {
        int threads = 8;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger forwarded = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            tasks.add(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    if (throttle.apply(externalEvent("fcm", "quota_exceeded")) != null) {
                        forwarded.incrementAndGet();
                    }
                }
                return null;
            });
        }

        List<Future<Void>> futures = new ArrayList<>();
        tasks.forEach(task -> futures.add(pool.submit(task)));
        start.countDown();
        for (Future<Void> future : futures) {
            future.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(forwarded.get()).isEqualTo(5);
    }

    @Test
    @DisplayName("a saturated window doubles the next window's length, capped at max-window")
    void should_doubleWindowUpToCap_when_eachWindowSaturates() {
        ExternalCallSentryThrottle capped = new ExternalCallSentryThrottle(clock,
                new ExternalCallSentryLimitProperties(5, Duration.ofMinutes(10), 256, Duration.ofMinutes(40)));
        List<Long> lengths = new ArrayList<>();

        for (int round = 0; round < 4; round++) {
            long length = saturateAndElapse(capped);
            lengths.add(length);
        }

        assertThat(lengths).containsExactly(
                Duration.ofMinutes(10).toMillis(), Duration.ofMinutes(20).toMillis(),
                Duration.ofMinutes(40).toMillis(), Duration.ofMinutes(40).toMillis());
    }

    @Test
    @DisplayName("a window without drops resets the next window to the base length")
    void should_resetToBaseWindow_when_windowEndsWithoutDrops() {
        saturateAndElapse(throttle);
        throttle.apply(externalEvent("fcm", "unavailable"));
        long backedOff = throttle.windowMillisOf("fcm", "unavailable");

        clock.advance(Duration.ofMillis(backedOff));
        throttle.apply(externalEvent("fcm", "unavailable"));

        assertThat(backedOff).isEqualTo(Duration.ofMinutes(20).toMillis());
        assertThat(throttle.windowMillisOf("fcm", "unavailable")).isEqualTo(Duration.ofMinutes(10).toMillis());
    }

    @Test
    @DisplayName("a gap long enough to hold the doubled window empty also resets to the base length")
    void should_resetToBaseWindow_when_idleGapCoversDoubledWindow() {
        saturateAndElapse(throttle);

        clock.advance(Duration.ofMinutes(20));
        throttle.apply(externalEvent("fcm", "unavailable"));

        assertThat(throttle.windowMillisOf("fcm", "unavailable")).isEqualTo(Duration.ofMinutes(10).toMillis());
    }

    @Test
    @DisplayName("30 days of non-stop failures on one key forward under 400 events, the first 5 at once")
    void should_forwardUnder400Events_when_oneKeyFailsNonStopFor30Days() {
        Duration step = Duration.ofSeconds(30);
        long steps = Duration.ofDays(30).dividedBy(step);
        long stepsPerDay = Duration.ofDays(1).dividedBy(step);
        int forwarded = 0;
        int forwardedOnLastDay = 0;
        int forwardedInFirstFive = 0;

        for (long i = 0; i < steps; i++) {
            boolean passed = throttle.apply(externalEvent("smsclub", "auth")) != null;
            if (passed) {
                forwarded++;
                forwardedOnLastDay += i >= steps - stepsPerDay ? 1 : 0;
                forwardedInFirstFive += i < 5 ? 1 : 0;
            }
            clock.advance(step);
        }

        assertThat(forwardedInFirstFive).isEqualTo(5);
        assertThat(forwarded).isLessThan(400);
        assertThat(forwardedOnLastDay).isBetween(1, 10);
    }

    @Test
    @DisplayName("the next forwarded event carries ext_call_suppressed=<dropped count>, then the count restarts")
    void should_tagSuppressedCount_when_eventPassesAfterDrops() {
        SentryEvent first = throttle.apply(externalEvent("brevo-api", "unauthorized"));
        forwardedOf(11, "brevo-api", "unauthorized");
        clock.advance(Duration.ofMinutes(10));

        SentryEvent afterDrops = throttle.apply(externalEvent("brevo-api", "unauthorized"));
        SentryEvent following = throttle.apply(externalEvent("brevo-api", "unauthorized"));

        assertThat(first.getTag(ExternalCallSentryThrottle.TAG_SUPPRESSED)).isNull();
        assertThat(afterDrops.getTag(ExternalCallSentryThrottle.TAG_SUPPRESSED)).isEqualTo("7");
        assertThat(following.getTag(ExternalCallSentryThrottle.TAG_SUPPRESSED)).isNull();
    }

    /** Saturates the fcm/unavailable key's current window, moves the clock to its end and returns its length. */
    private long saturateAndElapse(ExternalCallSentryThrottle target) {
        for (int i = 0; i < 6; i++) {
            target.apply(externalEvent("fcm", "unavailable"));
        }
        long length = target.windowMillisOf("fcm", "unavailable");
        clock.advance(Duration.ofMillis(length));
        return length;
    }

    /** A test clock whose instant moves only when told to. */
    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration step) {
            now = now.plus(step);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Phase 795 D2 — the throttle with a watch table that writes inline. */
    @SuppressWarnings("unchecked")
    private ExternalCallSentryThrottle counting(WatchState table) {
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(table).submit(org.mockito.ArgumentMatchers.any());
        org.springframework.beans.factory.ObjectProvider<WatchState> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(table);
        return new ExternalCallSentryThrottle(clock, SentryEventCapture.DEFAULT_LIMITS, provider);
    }

    @Test
    @DisplayName("each event passed on adds 1 to alarm:<service>; a dropped one adds nothing")
    void should_countAlarm_when_eventForwarded() {
        WatchState table = org.mockito.Mockito.mock(WatchState.class);
        ExternalCallSentryThrottle throttle = counting(table);
        int limit = SentryEventCapture.DEFAULT_LIMITS.maxEventsPerWindow();

        for (int i = 0; i < limit + 3; i++) {
            throttle.apply(externalEvent("fcm", "unregistered"));
        }

        org.mockito.Mockito.verify(table, org.mockito.Mockito.times(limit)).countOk("alarm:fcm", T0);
    }

    @Test
    @DisplayName("the monthly test alarm is forwarded but not counted")
    void should_notCount_when_selfTest() {
        WatchState table = org.mockito.Mockito.mock(WatchState.class);
        ExternalCallSentryThrottle throttle = counting(table);

        SentryEvent result = throttle.apply(externalEvent("monitor", "monthly_test"));

        assertThat(result).isNotNull();
        org.mockito.Mockito.verifyNoInteractions(table);
    }


    @Test
    @DisplayName("795: a failing alarm count never costs the event")
    @SuppressWarnings("unchecked")
    void should_returnEvent_when_countingThrows() {
        org.springframework.beans.factory.ObjectProvider<WatchState> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenThrow(new IllegalStateException("closing"));
        SentryEvent event = externalEvent("fcm", "unregistered");

        SentryEvent result = new ExternalCallSentryThrottle(clock, SentryEventCapture.DEFAULT_LIMITS, provider)
                .apply(event);

        assertThat(result).isSameAs(event);
    }

    // Phase 794 D13 — the daily limit.

    /** {@code rounds} times: {@code perKey} events of each reason, then 10 minutes. */
    private int forwardedInRounds(int rounds, int perKey, String... reasons) {
        int forwarded = 0;
        for (int round = 0; round < rounds; round++) {
            for (String reason : reasons) {
                forwarded += forwardedOf(perKey, "svc", reason);
            }
            clock.advance(Duration.ofMinutes(10));
        }
        return forwarded;
    }

    @Test
    @DisplayName("D13: 5 every 10 min: 20 pass in 40 min, never more than 25 in 24 h, under 800 in 30 days")
    void should_capOneReason_when_itFailsJustBelowTheWindow() {
        int perDay = 144;
        int[] passed = new int[30 * perDay];
        for (int step = 0; step < passed.length; step++) {
            passed[step] = forwardedOf(5, "fcm", "timeout");
            clock.advance(Duration.ofMinutes(10));
        }

        assertThat(Arrays.stream(passed, 0, 4).sum()).isEqualTo(20);
        assertThat(Arrays.stream(passed, 4, 32).sum()).isZero();
        assertThat(passed[33]).isEqualTo(1);
        for (int from = 0; from + perDay <= passed.length; from++) {
            assertThat(Arrays.stream(passed, from, from + perDay).sum()).isLessThanOrEqualTo(25);
        }
        assertThat(Arrays.stream(passed).sum()).isLessThan(800);
    }

    @Test
    @DisplayName("D13: 3 reasons share 40 repeats; a new fourth reason still passes")
    void should_shareTheRepeats_when_manyReasonsFail() {
        assertThat(forwardedInRounds(6, 5, "a", "b", "c")).isEqualTo(3 + 40);

        assertThat(forwardedOf(5, "svc", "d")).isEqualTo(1);
    }

    @Test
    @DisplayName("D13: one event every 6 h passes, also with the 40 used up")
    void should_passEvery6h_when_repeatsAreUsedUp() {
        forwardedInRounds(6, 5, "a", "b", "c");

        for (int i = 0; i < 8; i++) {
            clock.advance(Duration.ofHours(6));
            assertThat(forwardedOf(1, "svc", "a")).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("D13: 4 h 59 min after the last one sent is cut, 5 h passes")
    void should_passAfterFiveQuietHours() {
        forwardedInRounds(4, 5, "a");
        clock.advance(Duration.ofHours(5).minusMinutes(11));

        assertThat(forwardedOf(1, "svc", "a")).isZero();
        clock.advance(Duration.ofMinutes(1));
        assertThat(forwardedOf(1, "svc", "a")).isEqualTo(1);
    }

    @Test
    @DisplayName("D13: cut events give one WARN per reason in 24 h and their number is on the next event")
    void should_warnOnceAndCarryTheNumber_when_cut() {
        Logger logger = (Logger) LoggerFactory.getLogger(ExternalCallSentryThrottle.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            forwardedInRounds(6, 5, "a");
            clock.advance(Duration.ofHours(5));

            SentryEvent next = throttle.apply(externalEvent("svc", "a"));

            assertThat(next.getTag(ExternalCallSentryThrottle.TAG_SUPPRESSED)).isEqualTo("10");
            assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                    .containsExactly("sentry events cut service=svc reason=a by=reason");
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    @DisplayName("D13: events cut by the daily limit still fill the window, so it doubles")
    void should_doubleTheWindow_when_theDailyLimitCuts() {
        List<Long> lengths = new ArrayList<>();

        for (int round = 0; round < 6; round++) {
            lengths.add(saturateAndElapse(throttle) / 60_000);
        }

        assertThat(lengths).containsExactly(10L, 20L, 40L, 80L, 160L, 320L);
    }

    private static SentryEvent untaggedEvent(Throwable failure) {
        SentryEvent event = new SentryEvent(failure);
        event.setLogger("com.beautica.common.exception.GlobalExceptionHandler");
        return event;
    }

    private static Throwable thrownAt(String method) {
        IllegalStateException failure = new IllegalStateException("text " + System.nanoTime());
        failure.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("org.springframework.X", "run", null, 1),
                new StackTraceElement("com.beautica.booking.BookingService", method, null, 2)});
        return failure;
    }

    @Test
    @DisplayName("D13: errors without tags: 20 of one place pass, another place passes, grouping untouched")
    void should_capErrorsWithoutTags_byPlace() {
        int forwarded = 0;
        for (int i = 0; i < 1_000; i++) {
            forwarded += throttle.apply(untaggedEvent(thrownAt("create"))) != null ? 1 : 0;
        }

        SentryEvent other = throttle.apply(untaggedEvent(thrownAt("cancel")));

        assertThat(forwarded).isEqualTo(20);
        assertThat(other).isNotNull();
        assertThat(other.getFingerprints()).isNull();
        assertThat(throttle.trackedKeys()).isZero();
    }

    @Test
    @DisplayName("D13: 50 threads on 50 reasons: 50 first events and exactly 40 repeats")
    void should_notExceedTheRepeats_when_threadsRace() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(50);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int t = 0; t < 50; t++) {
                String reason = "reason_" + t;
                calls.add(pool.submit(() -> {
                    start.await();
                    return forwardedOf(5, "svc", reason);
                }));
            }
            start.countDown();
            int forwarded = 0;
            for (Future<Integer> call : calls) {
                forwarded += call.get(30, TimeUnit.SECONDS);
            }
            assertThat(forwarded).isEqualTo(90);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("D13: a fault inside lets the event pass")
    void should_passTheEvent_when_somethingInsideThrows() {
        Clock broken = org.mockito.Mockito.mock(Clock.class);
        org.mockito.Mockito.when(broken.millis()).thenThrow(new IllegalStateException("clock"));
        SentryEvent event = externalEvent("fcm", "unavailable");

        assertThat(new ExternalCallSentryThrottle(broken, SentryEventCapture.DEFAULT_LIMITS).apply(event))
                .isSameAs(event);
    }
}

