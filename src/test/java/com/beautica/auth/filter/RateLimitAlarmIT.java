package com.beautica.auth.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.WatchState;
import com.beautica.support.MutableTestClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("RateLimitRefusals — the alarm of many refusals (phase 794, REL-44)")
class RateLimitAlarmIT extends AbstractIntegrationTest {

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(RateLimitRefusals.class);
    private WatchState watchState;
    private RateLimitRefusals refusals;

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
        watchState = spy(new WatchState(jdbcTemplate, new SyncTaskExecutor()));
        refusals = refusals(watchState);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    @SuppressWarnings("unchecked")
    private RateLimitRefusals refusals(WatchState state) {
        ObjectProvider<WatchState> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(state);
        return new RateLimitRefusals(new SimpleMeterRegistry(), clock, provider);
    }

    /** {@code times} refusals spread over {@code clients} addresses. */
    private void refuse(RateLimitName limit, int times, int clients) {
        for (int i = 0; i < times; i++) {
            refusals.record(limit, "203.0.113." + (i % clients));
        }
    }

    private List<String> errors() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static String line(String name, int count, String clients) {
        return "External call failed service=rate-limit op=limit http=- reason=many_refused_" + name
                + " to=- detail=refusals=" + count + " clients=" + clients;
    }

    @Test
    @DisplayName("sign-in group: 19 nothing, the 20th from one client one ERROR")
    void should_alarmAtTwenty_when_oneClientRefusedOnSignIn() {
        refuse(RateLimitName.LOGIN, 19, 1);
        assertThat(errors()).isEmpty();

        refuse(RateLimitName.LOGIN, 1, 1);

        assertThat(errors()).containsExactly(line("login", 20, "1"));
    }

    @Test
    @DisplayName("the clients are told in three words: 1, 2-4, 5+")
    void should_bucketTheClientCount() {
        refuse(RateLimitName.LOGIN, 20, 4);
        refuse(RateLimitName.OTP_SEND, 20, 9);

        assertThat(errors()).containsExactly(line("login", 20, "2-4"), line("otp_send", 20, "5+"));
    }

    @Test
    @DisplayName("other group: 49 nothing; 50 from 4 clients nothing; a fifth client trips it")
    void should_needFiftyFromFiveClients_when_otherGroup() {
        refuse(RateLimitName.SEARCH, 49, 5);
        assertThat(errors()).isEmpty();
        refuse(RateLimitName.SLOTS, 80, 4);
        assertThat(errors()).isEmpty();

        refuse(RateLimitName.SEARCH, 1, 5);
        refusals.record(RateLimitName.SLOTS, "198.51.100.1");

        assertThat(errors()).containsExactly(line("search", 50, "5+"), line("slots", 81, "5+"));
    }

    @Test
    @DisplayName("refusals ten minutes after the first start a new window")
    void should_startAgain_when_windowPassed() {
        refuse(RateLimitName.LOGIN, 19, 1);
        clock.advance(Duration.ofMinutes(10).minusMillis(1));
        refuse(RateLimitName.REFRESH, 19, 1);
        refuse(RateLimitName.LOGIN, 1, 1);
        assertThat(errors()).containsExactly(line("login", 20, "1"));

        clock.advance(Duration.ofMinutes(10));
        refuse(RateLimitName.REFRESH, 19, 1);

        assertThat(errors()).hasSize(1);
    }

    @Test
    @DisplayName("two names do not mix")
    void should_countApart_when_namesDiffer() {
        refuse(RateLimitName.LOGIN, 19, 1);
        refuse(RateLimitName.REGISTER, 19, 1);

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("at most one ERROR per name in 6 h, also across a restart")
    void should_keepQuiet_when_insideCooldown() {
        refuse(RateLimitName.LOGIN, 20, 1);
        clock.advance(Duration.ofHours(6).minusSeconds(1));
        refusals = refusals(watchState);
        refuse(RateLimitName.LOGIN, 20, 1);
        assertThat(errors()).hasSize(1);

        clock.advance(Duration.ofMinutes(10));
        refuse(RateLimitName.LOGIN, 20, 1);

        assertThat(errors()).hasSize(2);
    }

    @Test
    @DisplayName("a flood asks the database once per name and window, and nothing below the threshold")
    void should_askTheDatabaseOnce_when_flooded() {
        refuse(RateLimitName.LOGIN, 19, 1);
        verifyNoInteractions(watchState);

        refuse(RateLimitName.LOGIN, 1000, 1);

        verify(watchState, times(1)).submit(any());
        verify(watchState, times(1)).claimAlert(anyString(), any(), any());
    }

    @Test
    @DisplayName("50 refusals at once: one ERROR")
    void should_alarmOnce_when_refusedConcurrently() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(50);
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                calls.add(threads.submit(() -> {
                    start.await();
                    refusals.record(RateLimitName.LOGIN, "203.0.113.7");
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

        assertThat(errors()).hasSize(1);
    }

    @Test
    @DisplayName("a failure inside never reaches the caller")
    void should_notThrow_when_alarmFails() {
        doThrow(new DataAccessResourceFailureException("down")).when(watchState).submit(any());

        assertThatCode(() -> refuse(RateLimitName.LOGIN, 25, 1)).doesNotThrowAnyException();
        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("one Sentry event with service and reason, no address anywhere")
    void should_sendOneTaggedSentryEventWithoutAddress_when_alarmRaised() {
        try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
            refuse(RateLimitName.LOGIN, 40, 3);

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> {
                assertThat(event.getTag(ExternalCallFailure.TAG_SERVICE)).isEqualTo("rate-limit");
                assertThat(event.getTag(ExternalCallFailure.TAG_REASON)).isEqualTo("many_refused_login");
                assertThat(event.getMessage().getFormatted()).doesNotContain("203.0.113");
                assertThat(event.getRequest()).isNull();
            });
        }
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(message -> message.contains("203.0.113"));
    }

    @Test
    @DisplayName("our client IP read wrongly: many people behind one resolved address trip the login name")
    void should_alarmOnLogin_when_everybodyResolvesToOneAddress() throws Exception {
        AuthRateLimitFilter filter = AuthRateLimitFilterTestFactory.withBucket(
                "loginBuckets", AuthRateLimitFilterTestFactory.bucketsOf(5));
        org.springframework.test.util.ReflectionTestUtils.setField(filter, "rateLimitRefusals", refusals);

        for (int person = 0; person < 25; person++) {
            var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/auth/login");
            request.setRemoteAddr("10.0.0.1");
            filter.doFilterInternal(request, new org.springframework.mock.web.MockHttpServletResponse(),
                    new org.springframework.mock.web.MockFilterChain());
        }

        assertThat(errors()).containsExactly(line("login", 20, "1"));
    }

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("the running beans are wired: both filters record, and the recorder can reach watch_state")
    void should_wireFiltersToTheRecorder() {
        RateLimitRefusals bean = context.getBean(RateLimitRefusals.class);

        assertThat(context.getBean(AuthRateLimitFilter.class)).extracting("rateLimitRefusals").isSameAs(bean);
        assertThat(context.getBean(com.beautica.booking.filter.BookingRateLimitFilter.class))
                .extracting("rateLimitRefusals").isSameAs(bean);
        assertThat(bean).extracting("watchState").isNotNull();
    }

    private static List<RateLimitName> of(RateLimitName.Group group) {
        return Arrays.stream(RateLimitName.values()).filter(name -> name.group() == group).toList();
    }

    private List<String> warnings() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("the six names without a limit over them")
    void should_keepTheseSixInCore() {
        assertThat(of(RateLimitName.Group.CORE)).containsExactly(RateLimitName.REGISTER, RateLimitName.LOGIN,
                RateLimitName.REFRESH, RateLimitName.SOCIAL_SIGNIN, RateLimitName.OTP_SEND, RateLimitName.OTP_VERIFY);
        assertThat(of(RateLimitName.Group.SIGN_IN)).hasSize(12).contains(RateLimitName.APPLE_NOTIFICATION);
    }

    @Test
    @DisplayName("one client trips every CORE and SIGN_IN name: 6 + 2 ERROR, a WARN for each other one")
    void should_raiseEight_when_oneClientTripsAllSignInNames() {
        List<RateLimitName> names = new ArrayList<>(of(RateLimitName.Group.CORE));
        names.addAll(of(RateLimitName.Group.SIGN_IN));

        names.forEach(name -> refuse(name, 20, 1));

        assertThat(errors()).hasSize(6 + 2);
        assertThat(warnings()).hasSize(names.size() - 8).allMatch(w -> w.startsWith(
                "rate-limit alarm held back reason=many_refused_") && w.endsWith("refusals=20 clients=1"));
    }

    @Test
    @DisplayName("five clients trip every name: exactly 10 ERROR")
    void should_raiseTen_when_everyNameTrips() {
        for (RateLimitName name : RateLimitName.values()) {
            refuse(name, 50, 5);
        }

        assertThat(errors()).hasSize(10);
    }

    @Test
    @DisplayName("full SIGN_IN places hide neither LOGIN nor an OTHER name")
    void should_stillAlarm_when_signInPlacesAreUsed() {
        refuse(RateLimitName.INVITE, 20, 1);
        refuse(RateLimitName.SALON_INVITE, 20, 1);

        refuse(RateLimitName.LOGIN, 20, 1);
        refuse(RateLimitName.SEARCH, 50, 5);

        assertThat(errors()).hasSize(4).contains(line("login", 20, "1"), line("search", 50, "5+"));
    }

    @Test
    @DisplayName("held back: silent 1 s before a place is free, an ERROR when it is")
    void should_alarm_when_aPlaceIsFreeAgain() {
        refuse(RateLimitName.INVITE, 20, 1);
        refuse(RateLimitName.SALON_INVITE, 20, 1);
        clock.advance(Duration.ofHours(6).minusSeconds(1));
        refuse(RateLimitName.RESET_PASSWORD, 20, 1);
        assertThat(errors()).hasSize(2);
        assertThat(warnings()).hasSize(1);

        // The next window is 10 minutes on; the place has been free since 1 s.
        clock.advance(Duration.ofMinutes(10));
        refuse(RateLimitName.RESET_PASSWORD, 20, 1);

        assertThat(errors()).hasSize(3).last().isEqualTo(line("reset_password", 20, "1"));
    }

    @Test
    @DisplayName("a name still in its own pause uses no place")
    void should_useNoPlace_when_nameIsPaused() {
        refuse(RateLimitName.INVITE, 20, 1);
        clock.advance(Duration.ofMinutes(10));
        refuse(RateLimitName.INVITE, 20, 1);

        refuse(RateLimitName.SALON_INVITE, 20, 1);

        assertThat(errors()).containsExactly(line("invite", 20, "1"), line("salon_invite", 20, "1"));
    }

    @Test
    @DisplayName("two instances, four SIGN_IN names at once: 2 ERROR and 2 WARN together")
    void should_shareThePlaces_when_twoInstances() throws Exception {
        RateLimitRefusals other = refusals(watchState);
        List<Runnable> floods = List.of(
                () -> flood(refusals, RateLimitName.INVITE), () -> flood(refusals, RateLimitName.SALON_INVITE),
                () -> flood(other, RateLimitName.RESET_PASSWORD), () -> flood(other, RateLimitName.VERIFY_EMAIL));

        atOnce(floods);

        assertThat(errors()).hasSize(2);
        assertThat(warnings()).hasSize(2);
    }

    @Test
    @DisplayName("two instances, the same name at once: one ERROR")
    void should_alarmOnce_when_twoInstancesShareAName() throws Exception {
        RateLimitRefusals other = refusals(watchState);

        atOnce(List.of(() -> flood(refusals, RateLimitName.INVITE), () -> flood(other, RateLimitName.INVITE)));

        assertThat(errors()).hasSize(1);
        assertThat(warnings()).isEmpty();
    }

    @Test
    @DisplayName("releaseAlert gives back only the claim made at that time")
    void should_keepTheClaim_when_releasedWithAnotherTime() {
        Instant at = clock.instant();
        Duration pause = Duration.ofHours(6);
        assertThat(watchState.claimAlert("test-alarm:x", at, pause)).isTrue();

        watchState.releaseAlert("test-alarm:x", at.minusSeconds(1));
        assertThat(watchState.claimAlert("test-alarm:x", at.plusSeconds(1), pause)).isFalse();

        watchState.releaseAlert("test-alarm:x", at);
        assertThat(watchState.claimAlert("test-alarm:x", at.plusSeconds(1), pause)).isTrue();
    }

    @Test
    @DisplayName("Apple's notifications: 19 nothing, the 20th from one client one ERROR")
    void should_alarmAtTwenty_when_appleNotificationRefused() {
        refuse(RateLimitName.APPLE_NOTIFICATION, 19, 1);
        assertThat(errors()).isEmpty();

        refuse(RateLimitName.APPLE_NOTIFICATION, 1, 1);

        assertThat(errors()).containsExactly(line("apple_notification", 20, "1"));
    }

    @Test
    @DisplayName("claiming a place throws: the pause is given back and the next window raises the ERROR")
    void should_alarmLater_when_claimingAPlaceThrows() {
        doThrow(new DataAccessResourceFailureException("down")).when(watchState)
                .claimAlert(startsWith("rate-limit-slot:"), any(), any());
        refuse(RateLimitName.INVITE, 20, 1);
        assertThat(errors()).isEmpty();

        doCallRealMethod().when(watchState).claimAlert(startsWith("rate-limit-slot:"), any(), any());
        clock.advance(Duration.ofMinutes(10));
        refuse(RateLimitName.INVITE, 20, 1);

        assertThat(errors()).containsExactly(line("invite", 20, "1"));
    }

    @Test
    @DisplayName("queue full: nothing for 59 s, after 60 s the next refusal raises it")
    void should_tryAgain_when_queueWasFull() {
        doReturn(false).when(watchState).submit(any());
        refuse(RateLimitName.LOGIN, 20, 1);
        doCallRealMethod().when(watchState).submit(any());

        clock.advance(Duration.ofSeconds(59));
        refuse(RateLimitName.LOGIN, 1, 1);
        assertThat(errors()).isEmpty();

        clock.advance(Duration.ofSeconds(1));
        refuse(RateLimitName.LOGIN, 1, 1);

        assertThat(errors()).containsExactly(line("login", 21, "1"));
    }

    private static void flood(RateLimitRefusals instance, RateLimitName name) {
        for (int i = 0; i < 20; i++) {
            instance.record(name, "203.0.113.7");
        }
    }

    private static void atOnce(List<Runnable> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<?>> calls = new ArrayList<>();
            for (Runnable task : tasks) {
                calls.add(threads.submit(() -> {
                    start.await();
                    task.run();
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
    }
}
