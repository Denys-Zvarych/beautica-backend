package com.beautica.dashboard.ops;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.ExternalCallSentryLimitProperties;
import com.beautica.common.observability.ExternalCallSentryThrottle;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.support.MimeMessageBodies;
import com.beautica.support.MockedMailSender;
import com.beautica.support.MutableTestClock;
import io.sentry.SentryEvent;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 795 (D2, D8) — alarm counted, restart, mail, counts taken off, next mail; on real PostgreSQL. */
@DisplayName("Morning mail — alarms survive a restart and are counted once (phase 795)")
class DailyNumbersFlowIT extends AbstractIntegrationTest {

    @Autowired
    private DailyNumbersCollector collector;

    @Autowired
    private AppCheckProperties appCheck;

    private AppCheckMode mode;

    @BeforeEach
    void switchAppCheckOn() {
        mode = appCheck.getMode();
        appCheck.setMode(AppCheckMode.LOG_ONLY);
    }

    @AfterEach
    void restoreAppCheck() {
        appCheck.setMode(mode);
    }

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T06:30:00Z"));
    private final JavaMailSender sender = MockedMailSender.create();

    private WatchState watchState() {
        return new WatchState(jdbcTemplate, new SyncTaskExecutor());
    }

    @SuppressWarnings("unchecked")
    private ExternalCallSentryThrottle throttle() {
        ObjectProvider<WatchState> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(watchState());
        return new ExternalCallSentryThrottle(clock, new ExternalCallSentryLimitProperties(5,
                Duration.ofMinutes(10), 100, Duration.ofHours(6)), provider);
    }

    private static SentryEvent alarm(String service, String reason) {
        SentryEvent event = new SentryEvent();
        event.setTag(ExternalCallFailure.TAG_SERVICE, service);
        event.setTag(ExternalCallFailure.TAG_REASON, reason);
        return event;
    }

    private DailyNumbersJob job() {
        return new DailyNumbersJob(collector, new DailyMailState(watchState(), clock), watchState(), sender, clock,
                "owner@beautica.test", "noreply@beautica.test");
    }

    @Test
    @DisplayName("one alarm, a restart, the mail says 1; the next mail says none; the test alarm is not counted")
    void should_countAlarmOnce_when_restartedBetween() throws Exception {
        throttle().apply(alarm("smsclub", "balance_low"));
        throttle().apply(alarm(ExternalCallSentryThrottle.SELF_TEST_SERVICE,
                ExternalCallSentryThrottle.SELF_TEST_REASON));
        watchState().countOk("app-check:23", clock.instant().minusSeconds(60));
        String phone = "+380509998877";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, phone_number, "
                + "is_active, email_verified, created_at) VALUES (?, 'canary@example.test', 'x', 'CLIENT', "
                + "'Канарка', 'Тестова', ?, true, true, ?)", UUID.randomUUID(), phone,
                java.time.OffsetDateTime.parse("2027-01-02T05:00:00Z"));

        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs.start();
        root.addAppender(logs);
        try {
            job().tick();
            clock.advance(Duration.ofDays(1));
            job().tick();
        } finally {
            root.detachAppender(logs);
        }
        assertThat(List.copyOf(logs.list)).extracting(ILoggingEvent::getFormattedMessage)
                .contains("Daily numbers mail accepted")
                .noneMatch(line -> line.contains(phone) || line.contains("canary") || line.contains("Канарка")
                        || line.contains("Тестова") || line.contains("owner@beautica.test"));

        ArgumentCaptor<MimeMessage> mails = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender, times(2)).send(mails.capture());
        String first = MimeMessageBodies.textOf(mails.getAllValues().get(0));
        String second = MimeMessageBodies.textOf(mails.getAllValues().get(1));
        assertThat(first).contains("! Тривоги від минулого листа: smsclub 1").doesNotContain("monitor")
                .contains("Нові користувачі: 1").doesNotContain(phone, "canary", "Канарка", "Тестова");
        assertThat(first).contains("збірка 23: прийнято 1, відмовлено 0");
        assertThat(second).contains("Тривоги від минулого листа: немає").contains("запитів не було");
        assertThat(watchState().tallies("alarm:")).allMatch(t -> t.ok() == 0);
        assertThat(watchState().tallies("app-check:")).singleElement().satisfies(t -> assertThat(t.ok()).isZero());
    }

    @Test
    @DisplayName("a count added after the read stays")
    void should_keepLaterCounts_when_loweringByWhatWasRead() {
        watchState().countOk("alarm:x", clock.instant());
        WatchState.Tally read = watchState().tallies("alarm:").get(0);
        watchState().countOk("alarm:x", clock.instant());

        watchState().lower(read);

        assertThat(watchState().tallies("alarm:").get(0).ok()).isEqualTo(1);
    }
}
