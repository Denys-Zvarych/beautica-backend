package com.beautica.dashboard.ops;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.appcheck.AppCheckProofs;
import com.beautica.common.TimeZones;
import com.beautica.common.observability.JobHeartbeats;
import com.beautica.config.appcheck.AppCheckProperties;
import com.beautica.support.MimeMessageBodies;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.WatchState;
import com.beautica.support.MockedMailSender;
import com.beautica.support.MutableTestClock;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DailyNumbersJob — when the morning mail goes out (phase 795)")
class DailyNumbersJobTest {

    private final MutableTestClock clock = new MutableTestClock(kyiv("2027-01-02T08:30:00"));
    private final WatchState watchState = mock(WatchState.class);
    private final DailyNumbersCollector collector = mock(DailyNumbersCollector.class);
    private final JavaMailSender sender = MockedMailSender.create();
    private final DailyMailState state = new DailyMailState(watchState, clock);
    private final DailyNumbersJob job = new DailyNumbersJob(collector, state, watchState, sender, clock,
            "owner@beautica.test", "noreply@beautica.test");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DailyNumbersJob.class);

    private static Instant kyiv(String local) {
        return LocalDateTime.parse(local).atZone(TimeZones.KYIV).toInstant();
    }

    @BeforeEach
    void stubNumbers() {
        when(collector.collect(any())).thenAnswer(inv -> new DailyNumbers(inv.getArgument(0),
                null, null, null, null, null, null, null, null));
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private long testAlarms() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.ERROR
                && "monitor".equals(e.getMDCPropertyMap().get(ExternalCallFailure.TAG_SERVICE))
                && "monthly_test".equals(e.getMDCPropertyMap().get(ExternalCallFailure.TAG_REASON))).count();
    }

    @Test
    @DisplayName("refused at 08:30, accepted at 08:45: one accepted mail; the next look sends nothing")
    void should_retry_when_mailWasRefused() {
        doThrow(new MailSendException("refused")).doNothing().when(sender).send(any(MimeMessage.class));

        job.tick();
        assertThat(state.acceptedAt()).isNull();
        clock.set(kyiv("2027-01-02T08:45:00"));
        job.tick();
        clock.set(kyiv("2027-01-02T09:00:00"));
        job.tick();

        verify(sender, times(2)).send(any(MimeMessage.class));
        assertThat(state.acceptedAt()).isEqualTo(kyiv("2027-01-02T08:45:00"));
        verify(watchState).countOk(DailyMailState.ROW, kyiv("2027-01-02T08:45:00"));
    }

    @Test
    @DisplayName("started at 09:10 without a mail today: one mail; yesterday's mail does not count")
    void should_sendOnce_when_startedLate() {
        when(watchState.row(DailyMailState.ROW)).thenReturn(java.util.Optional.of(new WatchState.Row(
                DailyMailState.ROW, kyiv("2027-01-01T08:30:00"), 0, null, null)));
        doNothing().when(sender).send(any(MimeMessage.class));
        clock.set(kyiv("2027-01-02T09:10:00"));

        job.tick();
        job.tick();

        verify(sender, times(1)).send(any(MimeMessage.class));
    }

    @ParameterizedTest(name = "{0}: mails {1}")
    @CsvSource({"08:29:59,0", "08:30:00,1", "11:45:00,1", "12:00:00,0"})
    void should_sendOnlyInTheMorning(String time, int mails) {
        clock.set(kyiv("2027-01-02T" + time));

        job.tick();

        verify(sender, times(mails)).send(any(MimeMessage.class));
    }

    @ParameterizedTest(name = "after {0} the first run is 08:30 Kyiv time")
    @CsvSource({"2027-01-02", "2027-07-02", "2027-03-28", "2027-10-31"})
    void should_firstRunAt0830Kyiv(String day) throws Exception {
        Scheduled[] schedules = DailyNumbersJob.class.getMethod("tick").getAnnotationsByType(Scheduled.class);
        ZonedDateTime midnight = LocalDateTime.parse(day + "T00:00:00").atZone(TimeZones.KYIV);

        List<Instant> next = Arrays.stream(schedules).map(schedule -> {
            ZoneId zone = schedule.zone().isEmpty() ? ZoneId.of("UTC") : ZoneId.of(schedule.zone());
            String cron = schedule.cron().substring(schedule.cron().indexOf(':') + 1, schedule.cron().length() - 1);
            return CronExpression.parse(cron).next(midnight.withZoneSameInstant(zone)).toInstant();
        }).toList();

        assertThat(schedules).extracting(Scheduled::zone).containsOnly("Europe/Kyiv");
        assertThat(next).hasSize(2);
        assertThat(next.stream().min(Instant::compareTo)).contains(kyiv(day + "T08:30:00"));
    }

    @Test
    @DisplayName("on the 1st in Kyiv time one test alarm, on the 2nd none")
    void should_raiseSelfTestOnce_when_firstOfMonth() {
        when(watchState.claimAlert(DailyNumbersJob.SELF_TEST_ROW, kyiv("2027-02-01T08:30:00"),
                DailyNumbersJob.SELF_TEST_COOLDOWN)).thenReturn(true);
        doThrow(new MailSendException("down")).when(sender).send(any(MimeMessage.class));
        clock.set(kyiv("2027-02-01T08:30:00"));
        job.tick();
        clock.set(kyiv("2027-02-01T08:45:00"));
        job.tick();

        assertThat(testAlarms()).isEqualTo(1);
        logs.list.clear();
        clock.set(kyiv("2027-02-02T08:30:00"));
        job.tick();

        assertThat(testAlarms()).isZero();
    }

    @Test
    @DisplayName("a refused mail leaves the alarm counts; only the accepted one takes them off")
    void should_keepCounts_when_mailRefused() {
        WatchState.Tally alarm = new WatchState.Tally("alarm:smsclub", kyiv("2027-01-02T07:00:00"), null, 2, 0);
        when(collector.collect(any())).thenAnswer(inv -> new DailyNumbers(inv.getArgument(0),
                null, null, null, null, null, null, null, List.of(alarm)));
        doThrow(new MailSendException("refused")).doNothing().when(sender).send(any(MimeMessage.class));

        job.tick();

        verify(watchState, never()).lower(any());
        verify(watchState, never()).countOk(any(), any());
        clock.set(kyiv("2027-01-02T08:45:00"));
        job.tick();
        verify(watchState, times(1)).lower(alarm);
    }

    @Test
    @DisplayName("D9: every query fails: the mail still goes, each line says it could not be read")
    void should_sendMail_when_everyQueryFails() throws Exception {
        Answer<Object> down = inv -> {
            throw new IllegalStateException("down");
        };
        AppCheckProperties appCheck = mock(AppCheckProperties.class, down);
        DailyNumbersCollector broken = new DailyNumbersCollector(mock(DailyNumbersRepository.class, down),
                mock(WatchState.class, down), mock(JobHeartbeats.class, down), appCheck, mock(AppCheckProofs.class));

        new DailyNumbersJob(broken, state, watchState, sender, clock, "owner@beautica.test",
                "noreply@beautica.test").tick();

        ArgumentCaptor<MimeMessage> mail = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(mail.capture());
        assertThat(MimeMessageBodies.textOf(mail.getValue()).lines().filter(l -> l.startsWith("! "))
                .filter(l -> l.endsWith("не вдалося прочитати"))).hasSize(8);
    }

    @Test
    @DisplayName("the row cannot be read or written: the accepted mail is still not sent again")
    void should_notResend_when_rowUnreadable() {
        when(watchState.row(DailyMailState.ROW)).thenThrow(new IllegalStateException("down"));
        org.mockito.Mockito.doThrow(new IllegalStateException("down")).when(watchState).countOk(any(), any());
        doNothing().when(sender).send(any(MimeMessage.class));

        job.tick();
        clock.set(kyiv("2027-01-02T08:45:00"));
        job.tick();

        verify(sender, times(1)).send(any(MimeMessage.class));
    }
}
