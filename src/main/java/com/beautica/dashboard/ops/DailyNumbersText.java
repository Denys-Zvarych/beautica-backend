package com.beautica.dashboard.ops;

import com.beautica.booking.closure.ClosureReminderJob;
import com.beautica.booking.job.BookingReminderJob;
import com.beautica.common.TimeZones;
import com.beautica.common.observability.ExternalCallSentryThrottle;
import com.beautica.common.observability.JobHeartbeats;
import com.beautica.common.observability.RefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.config.appcheck.AppCheckMode;
import com.beautica.dashboard.ops.DailyNumbersRepository.Activity;
import com.beautica.review.invite.service.ReviewInviteSendJob;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Phase 795 (D2, D3, D5, REL-45) — numbers in, Ukrainian plain text out. No state, no clock, no I/O. A marked line
 * starts with {@value #MARK} and stands on top; the subject says how many there are.
 */
public final class DailyNumbersText {

    static final String MARK = "! ";
    static final int MIN_SUCCESSES = 10;
    static final Duration MIN_SILENCE = Duration.ofDays(3);
    static final int MIN_CODE_NUMBERS = 3;
    static final int MIN_BUILD_REFUSALS = 3;
    private static final String UNREADABLE = "не вдалося прочитати";
    private static final String WHAT_TO_DO =
            "Рядки зі знаком оклику треба перевірити. Що робити: docs/release/alarm-runbook.md";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd.MM HH:mm");
    private static final Map<String, String> ROLES = Map.of(
            "CLIENT", "клієнти", "SALON_OWNER", "власники салонів", "SALON_ADMIN", "адміністратори",
            "SALON_MASTER", "майстри салонів", "INDEPENDENT_MASTER", "незалежні майстри");
    private static final Map<String, String> JOBS = Map.of(
            BookingReminderJob.HEARTBEAT_24H, "нагадування за добу",
            BookingReminderJob.HEARTBEAT_2H, "нагадування за 2 години, лише вдень",
            ClosureReminderJob.HEARTBEAT, "нагадування закрити запис",
            ReviewInviteSendJob.HEARTBEAT, "запрошення на відгук, лише вдень");

    public record Mail(String subject, String body) {
    }

    private record Line(boolean marked, String text) {
    }

    private DailyNumbersText() {
    }

    public static Mail render(DailyNumbers numbers) {
        ZonedDateTime today = numbers.now().atZone(TimeZones.KYIV);
        List<Line> lines = lines(numbers);
        long marked = lines.stream().filter(Line::marked).count();
        String verdict = marked == 0 ? "усе гаразд" : "перевірте, рядків: " + marked;
        StringBuilder body = new StringBuilder("Числа за останню добу, на ").append(STAMP.format(today))
                .append(" (Київ)\n\n");
        lines.stream().sorted(Comparator.comparing((Line line) -> !line.marked()))
                .forEach(line -> body.append(line.marked() ? MARK : "").append(line.text()).append('\n'));
        if (marked > 0) {
            body.append("\n").append(WHAT_TO_DO).append('\n');
        }
        if (today.getDayOfMonth() == 1) {
            body.append("\nСьогодні надіслано тестову тривогу: від Sentry має прийти лист зі словами ")
                    .append("monitor і monthly_test.\n");
        }
        body.append("\nЛише числа. Акаунти для перевірки в магазинах і їхні записи не враховано, ")
                .append("наші тестові акаунти враховано.\n");
        return new Mail("Beautica " + DAY.format(today) + ": " + verdict, body.toString());
    }

    private static List<Line> lines(DailyNumbers numbers) {
        Instant now = numbers.now();
        List<Line> lines = new ArrayList<>();
        lines.add(users(numbers.users(), now));
        lines.add(bookings(numbers.bookings(), now));
        lines.add(push(numbers.push(), now));
        lines.add(codes(numbers.codes()));
        lines.add(appCheck(numbers.appCheck(), now));
        lines.add(givenUp(numbers.givenUp()));
        lines.addAll(jobs(numbers.jobs(), now));
        lines.add(alarms(numbers.alarms()));
        return lines;
    }

    private static Line users(DailyNumbers.Users users, Instant now) {
        String title = "Нові користувачі: ";
        if (users == null) {
            return unreadable(title);
        }
        String roles = users.byRole().entrySet().stream()
                .map(e -> ROLES.getOrDefault(e.getKey(), e.getKey()) + " " + e.getValue())
                .collect(Collectors.joining(", "));
        return new Line(isSilent(users.activity(), now), title + sum(users.byRole())
                + (roles.isEmpty() ? "" : " (" + roles + ")") + "; " + last(users.activity(), now));
    }

    private static Line bookings(DailyNumbers.Bookings bookings, Instant now) {
        String title = "Нові записи: ";
        if (bookings == null) {
            return unreadable(title);
        }
        Map<String, Long> by = bookings.bySource();
        return new Line(isSilent(bookings.app(), now) || isSilent(bookings.link(), now),
                title + "застосунок " + by.getOrDefault("APP", 0L) + ", за посиланням " + by.getOrDefault("LINK", 0L)
                        + ", вручну " + by.getOrDefault("STAFF", 0L)
                        + "; із застосунку " + last(bookings.app(), now)
                        + "; за посиланням " + last(bookings.link(), now));
    }

    private static Line push(DailyNumbers.Push push, Instant now) {
        String title = "Нові телефони для сповіщень: ";
        if (push == null) {
            return unreadable(title);
        }
        return new Line(isSilent(push.activity(), now), title + push.added() + "; " + last(push.activity(), now));
    }

    private static Line codes(DailyNumbersRepository.CodeNumbers codes) {
        String title = "SMS-коди: ";
        if (codes == null) {
            return unreadable(title);
        }
        return new Line(codes.numbers() >= MIN_CODE_NUMBERS && codes.confirmed() == 0,
                title + "номерів, на які надіслано: " + codes.numbers() + ", з них підтвердили: " + codes.confirmed());
    }

    private static Line appCheck(DailyNumbers.AppCheck check, Instant now) {
        String title = "App Check";
        if (check == null) {
            return unreadable(title + ": ");
        }
        if (check.mode() == AppCheckMode.OFF) {
            return new Line(false, title + ": вимкнено");
        }
        Instant lastGood = check.builds().stream().map(WatchState.Tally::lastOkAt).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        String counts = check.builds().stream().filter(b -> b.ok() > 0 || b.refused() > 0)
                .sorted(Comparator.comparing(WatchState.Tally::name))
                .map(b -> buildName(b) + ": прийнято " + b.ok() + ", відмовлено " + b.refused())
                .collect(Collectors.joining("; "));
        return new Line(check.builds().stream().anyMatch(DailyNumbersText::isBadBuild),
                title + " (захист SMS-кодів, " + protection(check) + "): "
                        + (lastGood == null ? "прийнятих запитів ще не було"
                                : "останній прийнятий запит " + ago(lastGood, now))
                        + "; від минулого листа: "
                        + (counts.isEmpty() ? "запитів не було" : counts));
    }

    private static String protection(DailyNumbers.AppCheck check) {
        if (check.mode() == AppCheckMode.LOG_ONLY) {
            return "лише спостерігає, не блокує";
        }
        return check.proven() ? "увімкнено" : "увімкнено, але ще не діє";
    }

    /** A known build refused after its last good token, or 3 times or more and at least as often as accepted. */
    private static boolean isBadBuild(WatchState.Tally build) {
        if (build.name().equals(RefusalAlarm.NAME_PREFIX + RefusalAlarm.OTHER_BUILD) || build.refused() == 0) {
            return false;
        }
        boolean refusedLast = build.lastRefusedAt() != null
                && (build.lastOkAt() == null || build.lastRefusedAt().isAfter(build.lastOkAt()));
        return refusedLast || (build.refused() >= MIN_BUILD_REFUSALS && build.refused() >= build.ok());
    }

    private static String buildName(WatchState.Tally tally) {
        String build = tally.name().substring(RefusalAlarm.NAME_PREFIX.length());
        return RefusalAlarm.OTHER_BUILD.equals(build) ? "без номера збірки" : "збірка " + build;
    }

    private static Line givenUp(Long count) {
        String title = "Повідомлення, які не вдалося доставити: ";
        return count == null ? unreadable(title) : new Line(count > 0, title + count);
    }

    private static List<Line> jobs(List<JobHeartbeats.Beat> beats, Instant now) {
        if (beats == null) {
            return List.of(unreadable("Фонові задачі: "));
        }
        return beats.stream().map(beat -> job(beat, now)).toList();
    }

    private static Line job(JobHeartbeats.Beat beat, Instant now) {
        boolean late = Duration.between(beat.lastOkAt(), now).compareTo(beat.limit()) > 0;
        return new Line(late, "Задача «" + JOBS.getOrDefault(beat.job(), beat.job()) + "»: останнє завершення "
                + ago(beat.lastOkAt(), now) + (late ? ", це довше за межу " + limit(beat.limit()) : ""));
    }

    private static String limit(Duration limit) {
        return limit.toMinutesPart() == 0 ? limit.toHours() + " год" : limit.toMinutes() + " хв";
    }

    private static Line alarms(List<WatchState.Tally> tallies) {
        String title = "Тривоги від минулого листа: ";
        if (tallies == null) {
            return unreadable(title);
        }
        String raised = tallies.stream().filter(t -> t.ok() > 0)
                .sorted(Comparator.comparing(WatchState.Tally::name))
                .map(t -> t.name().substring(ExternalCallSentryThrottle.ALARM_ROW_PREFIX.length()) + " " + t.ok())
                .collect(Collectors.joining(", "));
        return raised.isEmpty()
                ? new Line(false, title + "немає")
                : new Line(true, title + raised + " (має бути й лист від Sentry)");
    }

    /** D3: silent for more than 3 days AND more than 1.5 times the second longest pause; 10 successes to judge. */
    private static boolean isSilent(Activity activity, Instant now) {
        if (activity.successes() < MIN_SUCCESSES || activity.secondPause() == null) {
            return false;
        }
        Duration silent = Duration.between(activity.lastAt(), now);
        return silent.compareTo(MIN_SILENCE) > 0
                && silent.compareTo(activity.secondPause().multipliedBy(3).dividedBy(2)) > 0;
    }

    private static String last(Activity activity, Instant now) {
        String last = activity.lastAt() == null ? "ще не було" : "останній " + ago(activity.lastAt(), now);
        if (activity.successes() < MIN_SUCCESSES) {
            return last + " (замало даних для оцінки)";
        }
        return isSilent(activity, now) ? last + " (довше, ніж зазвичай)" : last;
    }

    private static String ago(Instant then, Instant now) {
        if (then == null) {
            return "ще не було";
        }
        Duration age = Duration.between(then, now);
        if (age.toMinutes() < 60) {
            return Math.max(0, age.toMinutes()) + " хв тому";
        }
        return age.toHours() < 48 ? age.toHours() + " год тому" : age.toDays() + " дн. тому";
    }

    private static long sum(Map<String, Long> counts) {
        return counts.values().stream().mapToLong(Long::longValue).sum();
    }

    private static Line unreadable(String title) {
        return new Line(true, title + UNREADABLE);
    }
}
