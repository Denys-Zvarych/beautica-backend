package com.beautica.dashboard.ops;

import com.beautica.booking.job.BookingReminderJob;
import com.beautica.booking.closure.ClosureReminderJob;
import com.beautica.common.observability.JobHeartbeats;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.dashboard.ops.DailyNumbersRepository.Activity;
import com.beautica.dashboard.ops.DailyNumbersRepository.CodeNumbers;
import com.beautica.review.invite.service.ReviewInviteSendJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DailyNumbersText — marks, subject and text (phase 795)")
class DailyNumbersTextTest {

    /** 2027-01-02 08:30 Kyiv. */
    private static final Instant NOW = Instant.parse("2027-01-02T06:30:00Z");
    private static final Duration SECOND = Duration.ofSeconds(1);
    private static final Duration DAY = Duration.ofDays(1);

    private static Activity activity(long successes, Duration secondPause, Duration silent) {
        return new Activity(successes, secondPause, NOW.minus(silent));
    }

    private static Activity busy() {
        return activity(100, Duration.ofHours(5), Duration.ofHours(1));
    }

    private static WatchState.Tally build(String name, long ok, long refused, Duration okAgo, Duration refusedAgo) {
        return new WatchState.Tally(name, okAgo == null ? null : NOW.minus(okAgo),
                refusedAgo == null ? null : NOW.minus(refusedAgo), ok, refused);
    }

    /** Numbers with one part replaced. */
    private static final class Fixture {
        private Activity users = busy();
        private Activity app = busy();
        private Activity link = busy();
        private Activity push = busy();
        private CodeNumbers codes = new CodeNumbers(2, 2);
        private DailyNumbers.AppCheck appCheck = new DailyNumbers.AppCheck(AppCheckMode.ENFORCE, true,
                List.of(build("app-check:23", 5, 0, Duration.ofHours(2), null)));
        private Long givenUp = 0L;
        private List<JobHeartbeats.Beat> jobs = List.of();
        private List<WatchState.Tally> alarms = List.of();
        private Instant now = NOW;

        DailyNumbersText.Mail mail() {
            return DailyNumbersText.render(new DailyNumbers(now,
                    new DailyNumbers.Users(Map.of("CLIENT", 2L), users),
                    new DailyNumbers.Bookings(Map.of("APP", 3L, "LINK", 1L, "STAFF", 2L), app, link),
                    new DailyNumbers.Push(2, push), codes, appCheck, givenUp, jobs, alarms));
        }
    }

    private static boolean marked(DailyNumbersText.Mail mail, String start) {
        return mail.body().lines().anyMatch(line -> line.startsWith("! " + start));
    }

    @Test
    @DisplayName("a quiet day: subject says all is well, nothing marked")
    void should_sayAllIsWell_when_nothingIsMarked() {
        DailyNumbersText.Mail mail = new Fixture().mail();

        assertThat(mail.subject()).isEqualTo("Beautica 02.01: усе гаразд");
        assertThat(mail.body()).doesNotContain("! ").doesNotContain("тестову тривогу")
                .contains("Нові записи: застосунок 3, за посиланням 1, вручну 2");
    }

    @Test
    @DisplayName("marked lines stand on top and the subject counts them")
    void should_putMarkedFirst_when_linesAreMarked() {
        Fixture fixture = new Fixture();
        fixture.givenUp = 2L;
        fixture.codes = new CodeNumbers(3, 0);

        DailyNumbersText.Mail mail = fixture.mail();

        assertThat(mail.subject()).isEqualTo("Beautica 02.01: перевірте, рядків: 2");
        assertThat(mail.body().lines().toList().subList(2, 4)).allMatch(line -> line.startsWith("! "));
        assertThat(mail.body()).contains("SMS-коди: номерів, на які надіслано: 3, з них підтвердили: 0");
    }

    @ParameterizedTest(name = "numbers={0} confirmed={1} marked={2}")
    @CsvSource({"2,0,false", "3,0,true", "3,1,false"})
    void should_markCodes_when_threeNumbersAndNoneConfirmed(long numbers, long confirmed, boolean expected) {
        Fixture fixture = new Fixture();
        fixture.codes = new CodeNumbers(numbers, confirmed);

        assertThat(marked(fixture.mail(), "SMS-коди")).isEqualTo(expected);
    }

    @Test
    @DisplayName("given up messages: 0 no mark, 1 mark")
    void should_markGivenUp_when_aboveZero() {
        Fixture fixture = new Fixture();
        assertThat(marked(fixture.mail(), "Повідомлення")).isFalse();
        fixture.givenUp = 1L;

        assertThat(marked(fixture.mail(), "Повідомлення")).isTrue();
    }

    @Test
    @DisplayName("alarms: none no mark; one marked and names the Sentry mail")
    void should_markAlarms_when_raised() {
        Fixture fixture = new Fixture();
        assertThat(marked(fixture.mail(), "Тривоги")).isFalse();
        fixture.alarms = List.of(new WatchState.Tally("alarm:smsclub", NOW, null, 2, 0));

        assertThat(fixture.mail().body()).contains("! Тривоги від минулого листа: smsclub 2");
    }

    @ParameterizedTest(name = "{0} over {1} min")
    @CsvSource({
            BookingReminderJob.HEARTBEAT_24H + ",180",
            BookingReminderJob.HEARTBEAT_2H + ",780",
            ClosureReminderJob.HEARTBEAT + ",1560",
            ReviewInviteSendJob.HEARTBEAT + ",780"})
    void should_markJob_when_overLimit(String job, long minutes) {
        Duration limit = Duration.ofMinutes(minutes);
        Fixture fixture = new Fixture();

        fixture.jobs = List.of(new JobHeartbeats.Beat(job, limit, NOW.minus(limit)));
        assertThat(marked(fixture.mail(), "Задача")).isFalse();
        fixture.jobs = List.of(new JobHeartbeats.Beat(job, limit, NOW.minus(limit).minus(SECOND)));

        assertThat(marked(fixture.mail(), "Задача")).isTrue();
    }

    @ParameterizedTest(name = "silent {0} h, second pause {1} h, successes {2}: marked={3}")
    @CsvSource({
            "72,24,100,false",
            "73,24,100,true",
            "120,96,100,false",
            "144,96,100,false",
            "145,96,100,true",
            "240,24,9,false",
            "240,24,10,true"})
    void should_markSilence_when_longerThanThreeDaysAndOwnPauses(long silent, long pause, long successes,
            boolean expected) {
        Fixture fixture = new Fixture();
        fixture.users = activity(successes, Duration.ofHours(pause), Duration.ofHours(silent));

        assertThat(marked(fixture.mail(), "Нові користувачі")).isEqualTo(expected);
    }

    @Test
    @DisplayName("3 days exactly is not yet silence")
    void should_notMark_when_silentExactlyThreeDays() {
        Fixture fixture = new Fixture();
        fixture.push = activity(100, Duration.ofHours(1), DAY.multipliedBy(3));

        assertThat(marked(fixture.mail(), "Нові телефони")).isFalse();
    }

    @Test
    @DisplayName("9 successes: the line says there is too little to judge")
    void should_sayTooFew_when_underTenSuccesses() {
        Fixture fixture = new Fixture();
        fixture.push = activity(9, Duration.ofHours(1), DAY.multipliedBy(9));

        assertThat(fixture.mail().body()).contains("замало даних для оцінки");
    }

    @Test
    @DisplayName("silence of app and of link bookings is judged each")
    void should_markBookings_when_onlyLinkIsSilent() {
        Fixture fixture = new Fixture();
        fixture.link = activity(100, Duration.ofHours(5), DAY.multipliedBy(4));

        assertThat(marked(fixture.mail(), "Нові записи")).isTrue();
    }

    private static boolean appCheckMarked(WatchState.Tally... builds) {
        Fixture fixture = new Fixture();
        fixture.appCheck = new DailyNumbers.AppCheck(AppCheckMode.ENFORCE, true, List.of(builds));
        return marked(fixture.mail(), "App Check");
    }

    @Test
    @DisplayName("App Check: last good 5 days ago, nothing refused since: no mark, one refusal after it: mark")
    void should_markAppCheck_when_refusedAfterLastGood() {
        assertThat(appCheckMarked(build("app-check:23", 0, 0, DAY.multipliedBy(5), null))).isFalse();

        assertThat(appCheckMarked(build("app-check:23", 0, 1, DAY.multipliedBy(5), DAY))).isTrue();
    }

    @Test
    @DisplayName("the next morning without a new refusal: no mark; a refusal before the last good token: no mark")
    void should_notMarkAppCheck_when_noNewRefusal() {
        assertThat(appCheckMarked(build("app-check:23", 0, 0, DAY.multipliedBy(5), DAY))).isFalse();
        assertThat(appCheckMarked(build("app-check:23", 5, 1, Duration.ofHours(1), DAY))).isFalse();
    }

    @ParameterizedTest(name = "accepted {0} refused {1}: marked={2}")
    @CsvSource({"0,0,false", "2,2,false", "3,3,true", "4,3,false", "3,2,false"})
    void should_markAppCheck_when_refusedThreeTimesAndAsOftenAsAccepted(long ok, long refused, boolean expected) {
        assertThat(appCheckMarked(build("app-check:23", ok, refused, Duration.ofHours(1), DAY))).isEqualTo(expected);
    }

    @Test
    @DisplayName("requests without a build never mark; App Check off says off without a mark")
    void should_notMarkAppCheck_when_noBuildOrOff() {
        assertThat(appCheckMarked(build("app-check:other", 0, 50, null, DAY))).isFalse();
        Fixture fixture = new Fixture();
        fixture.appCheck = new DailyNumbers.AppCheck(AppCheckMode.OFF, false, null);

        assertThat(fixture.mail().body()).contains("App Check: вимкнено").doesNotContain("! App Check");
    }

    private static String appCheckLine(AppCheckMode mode, boolean proven, WatchState.Tally... builds) {
        Fixture fixture = new Fixture();
        fixture.appCheck = new DailyNumbers.AppCheck(mode, proven, List.of(builds));
        return fixture.mail().body().lines().filter(line -> line.contains("App Check")).findFirst().orElseThrow();
    }

    @ParameterizedTest(name = "{0} proven={1}: {2}")
    @CsvSource(delimiter = '|', value = {
            "ENFORCE|true|увімкнено",
            "ENFORCE|false|увімкнено, але ще не діє",
            "LOG_ONLY|true|лише спостерігає, не блокує"})
    void should_sayTheStateInWords(AppCheckMode mode, boolean proven, String state) {
        assertThat(appCheckLine(mode, proven, build("app-check:23", 1, 0, Duration.ofHours(2), null)))
                .startsWith("App Check (захист SMS-кодів, " + state + "): останній прийнятий запит 2 год тому; "
                        + "від минулого листа: збірка 23")
                .doesNotContain("токен", "ENFORCE", "LOG_ONLY");
    }

    @Test
    @DisplayName("nothing ever accepted: the line says so")
    void should_sayNothingAccepted_when_noRequestPassed() {
        assertThat(appCheckLine(AppCheckMode.ENFORCE, false)).contains("прийнятих запитів ще не було");
    }

    @Test
    @DisplayName("silence of app bookings alone marks, and only the silent one says it is longer than usual")
    void should_explainOnlyTheSilentOne_when_onlyAppIsSilent() {
        Fixture fixture = new Fixture();
        fixture.app = activity(100, Duration.ofHours(5), DAY.multipliedBy(4));

        DailyNumbersText.Mail mail = fixture.mail();

        assertThat(mail.body()).contains("! Нові записи")
                .contains("із застосунку останній 4 дн. тому (довше, ніж зазвичай); за посиланням останній 1 год тому\n")
                .containsOnlyOnce("довше, ніж зазвичай");
    }

    @Test
    @DisplayName("the limit stands only in a marked job line")
    void should_nameTheLimit_when_jobIsMarked() {
        Fixture fixture = new Fixture();
        fixture.jobs = List.of(
                new JobHeartbeats.Beat(BookingReminderJob.HEARTBEAT_2H, Duration.ofHours(13),
                        NOW.minus(Duration.ofHours(17))),
                new JobHeartbeats.Beat(ReviewInviteSendJob.HEARTBEAT, Duration.ofHours(13),
                        NOW.minus(Duration.ofMinutes(5))));

        assertThat(fixture.mail().body())
                .contains("! Задача «нагадування за 2 години, лише вдень»: останнє завершення 17 год тому, "
                        + "це довше за межу 13 год\n")
                .contains("Задача «запрошення на відгук, лише вдень»: останнє завершення 5 хв тому\n")
                .containsOnlyOnce("довше за межу");
    }

    @ParameterizedTest(name = "last run {0}, mail {1}: marked={2}")
    @CsvSource({
            // Kyiv wall clock
            "2027-01-01T20:50, 2027-01-02T08:30, false",
            // the night the clocks go back: one hour more
            "2026-10-24T20:50, 2026-10-25T08:30, false",
            "2027-01-01T14:50, 2027-01-02T08:30, true",
            "2027-01-01T14:50, 2027-01-02T11:45, true",
            "2027-01-02T09:05, 2027-01-02T09:15, false"})
    void should_markDaytimeJob_onlyPastThirteenHours(LocalDateTime lastRun, LocalDateTime mailAt, boolean marked) {
        ZoneId kyiv = ZoneId.of("Europe/Kyiv");
        Fixture fixture = new Fixture();
        fixture.now = mailAt.atZone(kyiv).toInstant();
        fixture.jobs = List.of(new JobHeartbeats.Beat(BookingReminderJob.HEARTBEAT_2H, Duration.ofHours(13),
                lastRun.atZone(kyiv).toInstant()));

        String line = fixture.mail().body().lines().filter(l -> l.contains("нагадування за 2 години"))
                .findFirst().orElseThrow();

        assertThat(line.startsWith("! ")).isEqualTo(marked);
    }

    @Test
    @DisplayName("the runbook line stands once, and only when something is marked")
    void should_pointToRunbook_when_somethingIsMarked() {
        Fixture fixture = new Fixture();
        assertThat(fixture.mail().body()).doesNotContain("alarm-runbook");
        fixture.givenUp = 1L;

        assertThat(fixture.mail().body()).containsOnlyOnce(
                "Рядки зі знаком оклику треба перевірити. Що робити: docs/release/alarm-runbook.md");
    }

    @Test
    @DisplayName("a part that could not be read is marked, the rest of the mail stands")
    void should_markUnreadableLines_when_queriesFailed() {
        DailyNumbersText.Mail mail = DailyNumbersText.render(
                new DailyNumbers(NOW, null, null, null, null, null, null, null, null));

        assertThat(mail.subject()).endsWith("рядків: 8");
        assertThat(mail.body()).contains("! SMS-коди: не вдалося прочитати");
    }

    @Test
    @DisplayName("on the 1st of the month in Kyiv the mail announces the test alarm")
    void should_announceSelfTest_when_firstOfMonthInKyiv() {
        Fixture fixture = new Fixture();
        fixture.now = Instant.parse("2027-01-31T23:30:00Z");

        assertThat(fixture.mail().body()).contains("від Sentry має прийти лист зі словами monitor і monthly_test.");
        assertThat(fixture.mail().subject()).startsWith("Beautica 01.02");
    }
}
