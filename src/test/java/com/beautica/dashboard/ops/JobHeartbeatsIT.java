package com.beautica.dashboard.ops;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.job.BookingReminderJob;
import com.beautica.booking.closure.ClosureReminderJob;
import com.beautica.common.observability.JobHeartbeats;
import com.beautica.config.BookingSmsProperties;
import com.beautica.common.observability.WatchState;
import com.beautica.review.invite.service.ReviewInviteSendJob;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** Phase 795 (D4) — job times on real PostgreSQL. */
@DisplayName("JobHeartbeats — last finished run survives a restart (phase 795)")
class JobHeartbeatsIT extends AbstractIntegrationTest {

    private static final String JOB = "probe";
    private static final Duration LIMIT = Duration.ofHours(26);

    @Autowired
    private JobHeartbeats booted;

    @Autowired
    private BookingReminderJob reminderJob;

    @Autowired
    private BookingSmsProperties smsProperties;

    private final MutableTestClock clock = new MutableTestClock(Instant.parse("2027-01-02T10:00:00Z"));

    private JobHeartbeats start() {
        JobHeartbeats heartbeats = new JobHeartbeats(new WatchState(jdbcTemplate, new SyncTaskExecutor()), clock);
        heartbeats.register(JOB, LIMIT);
        heartbeats.createMissing();
        return heartbeats;
    }

    private static Instant lastOk(JobHeartbeats heartbeats, String job) {
        return heartbeats.read().stream().filter(b -> b.job().equals(job)).findFirst().orElseThrow().lastOkAt();
    }

    @Test
    @DisplayName("25 h without a run, then a restart, then 2 h: older than the limit")
    void should_keepTheClock_when_restarted() {
        Instant first = clock.instant();
        start();
        clock.advance(Duration.ofHours(25));
        JobHeartbeats restarted = start();
        clock.advance(Duration.ofHours(2));

        assertThat(lastOk(restarted, JOB)).isEqualTo(first);
        assertThat(Duration.between(first, clock.instant())).isGreaterThan(LIMIT);
    }

    @Test
    @DisplayName("a normal return counts, also an early one; a run that throws does not")
    void should_countOnlyNormalReturns() {
        JobHeartbeats heartbeats = start();
        clock.advance(Duration.ofHours(1));
        Instant ran = clock.instant();
        heartbeats.run(JOB, () -> { });
        clock.advance(Duration.ofHours(1));

        assertThatThrownBy(() -> heartbeats.run(JOB, () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(lastOk(heartbeats, JOB)).isEqualTo(ran);
    }

    @Test
    @DisplayName("the time recorded is the end of the run, not its start")
    void should_noteTheEnd_when_runTakesTime() {
        JobHeartbeats heartbeats = start();
        clock.advance(Duration.ofHours(1));
        Instant started = clock.instant();

        heartbeats.run(JOB, () -> clock.advance(Duration.ofMinutes(10)));

        assertThat(lastOk(heartbeats, JOB)).isEqualTo(started.plus(Duration.ofMinutes(10)));
    }

    @Test
    @DisplayName("a real job that is switched off: recorded")
    void should_recordRealJob_when_switchedOff() {
        jdbcTemplate.update("INSERT INTO watch_state (name, last_ok_at) VALUES ('job:booking-reminder-2h', "
                + "now() - interval '5 hours')");
        BookingSmsProperties.Reminder2h reminder = smsProperties.getReminder2h();
        boolean enabled = reminder.isEnabled();
        reminder.setEnabled(false);
        try {
            reminderJob.sweepTwoHour();
        } finally {
            reminder.setEnabled(enabled);
        }

        assertThat(lastOk(booted, BookingReminderJob.HEARTBEAT_2H))
                .isAfter(Instant.now().minus(Duration.ofMinutes(1)));
    }

    @Test
    @DisplayName("the registered limits")
    void should_registerTheLimits() {
        assertThat(booted.read()).extracting(JobHeartbeats.Beat::job, JobHeartbeats.Beat::limit).containsExactly(
                tuple(BookingReminderJob.HEARTBEAT_24H, Duration.ofHours(3)),
                tuple(BookingReminderJob.HEARTBEAT_2H, Duration.ofHours(13)),
                tuple(ReviewInviteSendJob.HEARTBEAT, Duration.ofHours(13)));
    }

    @Test
    @DisplayName("a job without a bean is not listed")
    void should_notListJob_when_switchedOff() {
        assertThat(booted.read()).extracting(JobHeartbeats.Beat::job).containsExactly(
                BookingReminderJob.HEARTBEAT_24H, BookingReminderJob.HEARTBEAT_2H, ReviewInviteSendJob.HEARTBEAT)
                .doesNotContain(ClosureReminderJob.HEARTBEAT);
    }

    @Nested
    @DisplayName("with the 2 h reminder's schedule switched off")
    @TestPropertySource(properties = "app.booking.reminder.cron-2h=-")
    class ScheduleOff {

        @Autowired
        private JobHeartbeats heartbeats;

        @Test
        @DisplayName("the job is listed and its line is marked once its limit has passed")
        void should_markListedJob_when_scheduleIsOff() {
            JobHeartbeats.Beat beat = heartbeats.read().stream()
                    .filter(b -> b.job().equals(BookingReminderJob.HEARTBEAT_2H)).findFirst().orElseThrow();

            DailyNumbersText.Mail mail = DailyNumbersText.render(new DailyNumbers(
                    beat.lastOkAt().plus(beat.limit()).plusSeconds(1),
                    null, null, null, null, null, null, List.of(beat), null));

            assertThat(mail.body()).contains("! Задача «нагадування за 2 години, лише вдень»");
        }
    }

    @Nested
    @DisplayName("with the closure reminder switched on")
    @TestPropertySource(properties = "booking.closure-reminder.enabled=true")
    class AllFour {

        @Autowired
        private JobHeartbeats heartbeats;

        @Test
        @DisplayName("the four names are listed in the booted application before any run")
        void should_listFourJobs_when_booted() {
            assertThat(heartbeats.read()).extracting(JobHeartbeats.Beat::job, JobHeartbeats.Beat::limit)
                    .containsExactlyInAnyOrder(
                            tuple(BookingReminderJob.HEARTBEAT_24H, Duration.ofHours(3)),
                            tuple(BookingReminderJob.HEARTBEAT_2H, Duration.ofHours(13)),
                            tuple(ClosureReminderJob.HEARTBEAT, Duration.ofHours(26)),
                            tuple(ReviewInviteSendJob.HEARTBEAT, Duration.ofHours(13)));
        }
    }
}
