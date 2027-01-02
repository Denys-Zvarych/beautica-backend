package com.beautica.dashboard.ops;

import com.beautica.common.TimeZones;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.ExternalCallSentryThrottle;
import com.beautica.common.observability.WatchState;
import com.beautica.notification.mail.MailSendFailures;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Phase 795 (D1, D7, D10, REL-45) — the morning mail to {@code app.admin-email}. Looks every 15 min from 08:30 to
 * 11:45 Kyiv time and sends only while no mail of today was accepted, so a deploy or a short mail outage does not cost
 * it. The mail is sent in this thread (its failure must be seen); after the server accepted it, the time is stored and
 * the counts that were read are taken off. Two instances during a deploy can send two mails (D10). On the 1st of each
 * month one test alarm is raised, once, whatever the mail does.
 */
@Slf4j
@Component
public class DailyNumbersJob {

    static final LocalTime FIRST_LOOK = LocalTime.of(8, 30);
    static final LocalTime END_OF_LOOKS = LocalTime.NOON;
    static final String SELF_TEST_ROW = "daily-mail-self-test";
    static final Duration SELF_TEST_COOLDOWN = Duration.ofHours(48);
    private static final String CONTEXT = "daily-numbers";

    private final DailyNumbersCollector collector;
    private final DailyMailState state;
    private final WatchState watchState;
    private final JavaMailSender mailSender;
    private final Clock clock;
    private final String to;
    private final String from;

    public DailyNumbersJob(DailyNumbersCollector collector, DailyMailState state, WatchState watchState,
                           JavaMailSender mailSender, Clock clock,
                           @Value("${app.admin-email}") String to,
                           @Value("${app.invite.from-email:noreply@beautica.app}") String from) {
        this.collector = collector;
        this.state = state;
        this.watchState = watchState;
        this.mailSender = mailSender;
        this.clock = clock;
        this.to = to;
        this.from = from;
    }

    /** 08:30 and 08:45, then every 15 min from 09:00 to 11:45. */
    @Scheduled(cron = "${app.daily-mail.cron:0 30,45 8 * * *}", zone = "Europe/Kyiv")
    @Scheduled(cron = "${app.daily-mail.cron-late:0 0/15 9-11 * * *}", zone = "Europe/Kyiv")
    public void tick() {
        Instant now = clock.instant();
        ZonedDateTime kyiv = now.atZone(TimeZones.KYIV);
        if (kyiv.toLocalTime().isBefore(FIRST_LOOK) || !kyiv.toLocalTime().isBefore(END_OF_LOOKS)
                || sentOn(kyiv.toLocalDate())) {
            return;
        }
        if (kyiv.getDayOfMonth() == 1) {
            raiseSelfTest(now);
        }
        DailyNumbers numbers = collector.collect(now);
        if (send(DailyNumbersText.render(numbers))) {
            accepted(numbers);
        }
    }

    /** From memory first: a mail accepted but not stored is not sent again by this instance. */
    private boolean sentOn(LocalDate today) {
        state.refresh();
        Instant last = state.acceptedAt();
        return last != null && last.atZone(TimeZones.KYIV).toLocalDate().equals(today);
    }

    private void raiseSelfTest(Instant now) {
        try {
            if (watchState.claimAlert(SELF_TEST_ROW, now, SELF_TEST_COOLDOWN)) {
                ExternalCallFailure.of(ExternalCallSentryThrottle.SELF_TEST_SERVICE, "self_test")
                        .reason(ExternalCallSentryThrottle.SELF_TEST_REASON)
                        .log(log);
            }
        } catch (RuntimeException e) {
            log.warn("test alarm claim failed error={}", e.getClass().getSimpleName());
        }
    }

    private boolean send(DailyNumbersText.Mail mail) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, "UTF-8");
            helper.setFrom(from);
            helper.setTo(to);
            helper.setSubject(mail.subject());
            helper.setText(mail.body(), false);
            mailSender.send(message);
            return true;
        } catch (MailException e) {
            MailSendFailures.log(log, CONTEXT, e);
        } catch (MessagingException e) {
            log.error("Daily numbers mail not built: {}", e.getClass().getSimpleName());
        }
        return false;
    }

    private void accepted(DailyNumbers numbers) {
        Instant at = clock.instant();
        state.accepted(at);
        List<WatchState.Tally> read = new ArrayList<>();
        if (numbers.appCheck() != null && numbers.appCheck().builds() != null) {
            read.addAll(numbers.appCheck().builds());
        }
        if (numbers.alarms() != null) {
            read.addAll(numbers.alarms());
        }
        try {
            watchState.countOk(DailyMailState.ROW, at);
            read.forEach(watchState::lower);
        } catch (RuntimeException e) {
            log.warn("daily mail sent but not stored error={}", e.getClass().getSimpleName());
        }
        log.info("Daily numbers mail accepted");
    }
}
