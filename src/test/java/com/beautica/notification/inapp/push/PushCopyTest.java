package com.beautica.notification.inapp.push;

import com.beautica.auth.Role;
import com.beautica.notification.inapp.dto.NotificationParams;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PushCopy — unit")
class PushCopyTest {

    // 2026-10-03T11:30:00Z == 14:30 in Europe/Kyiv (EEST, UTC+3), a Saturday.
    private static final Instant STARTS_AT = Instant.parse("2026-10-03T11:30:00Z");

    /** The day before {@link #STARTS_AT}, same wall time: 2026-10-02 14:30 Kyiv (Friday). */
    private static final Clock DAY_BEFORE = clockAt("2026-10-02T11:30:00Z");

    private static Clock clockAt(String instant) {
        return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    }

    private static NotificationParams reminderParams(Instant startsAt) {
        return new NotificationParams("Салон Бута", "Манікюр", 1, startsAt, "Салон Бута", null, null, null);
    }

    private static NotificationParams bookingParams(String counterpart, String service, int count) {
        return new NotificationParams(counterpart, service, count, STARTS_AT, "Salon", null, null, null);
    }

    @ParameterizedTest
    @EnumSource(InAppNotificationType.class)
    @DisplayName("every type has a non-blank title for both audiences")
    void should_haveTitle_when_anyType(InAppNotificationType type) {
        assertThat(PushCopy.title(type, true)).isNotBlank();
        assertThat(PushCopy.title(type, false)).isNotBlank();
    }

    // ── Phase 495 — BOOKING_REMINDER ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("BOOKING_REMINDER title equals the mobile ARB «Нагадування про візит»")
    void should_useReminderTitle_when_bookingReminder() {
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_REMINDER, true)).isEqualTo(BookingReminderPushExpectedCopy.TITLE);
    }

    @Test
    @DisplayName("BOOKING_REMINDER body, visit on the next Kyiv date: service · завтра о Kyiv HH:mm — counterpart")
    void should_renderTomorrow_when_visitIsNextKyivDay() {
        NotificationParams params = new NotificationParams(
                "Салон Бута", "Манікюр", 1, STARTS_AT, "Салон Бута", "Ірина Мельник", null, null);

        String body = PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, params, DAY_BEFORE);

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                "Манікюр", BookingReminderPushExpectedCopy.TOMORROW, "14:30", "Салон Бута"));
    }

    @Test
    @DisplayName("BOOKING_REMINDER body, visit later the same Kyiv date: «сьогодні»")
    void should_renderToday_when_visitIsSameKyivDay() {
        Clock morning = clockAt("2026-10-03T05:00:00Z"); // 08:00 Kyiv, same date as the 14:30 visit

        String body = PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, reminderParams(STARTS_AT), morning);

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                "Манікюр", BookingReminderPushExpectedCopy.TODAY, "14:30", "Салон Бута"));
    }

    @Test
    @DisplayName("B522: BOOKING_REMINDER body at the 2 h tick: «сьогодні о HH:mm — counterpart», no note / phone")
    void should_renderToday_when_twoHourReminderPushPrepared() {
        Clock twoHoursBefore = clockAt("2026-10-03T09:30:00Z"); // 12:30 Kyiv, the 14:30 visit 2 h later
        NotificationParams params = new NotificationParams(
                "Салон Бута", "Манікюр", 1, STARTS_AT, "Салон Бута", "Ірина Мельник", null, null);

        String body = PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, params, twoHoursBefore);

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                        "Манікюр", BookingReminderPushExpectedCopy.TODAY, "14:30", "Салон Бута"))
                .doesNotContain("@", "+380", "Ірина");
    }

    @Test
    @DisplayName("BOOKING_REMINDER body, 23:30 tick → 00:15 visit two Kyiv dates later: the short date, not «завтра»")
    void should_renderShortDate_when_visitIsTwoKyivDaysAway() {
        // 2026-11-16 23:30 Kyiv (EET, UTC+2, Monday) → visit 2026-11-18 00:15 Kyiv (Wednesday), 24 h 45 min later.
        Clock lateTick = clockAt("2026-11-16T21:30:00Z");
        Instant startsAt = Instant.parse("2026-11-17T22:15:00Z");

        String body = PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, reminderParams(startsAt), lateTick);

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                "Манікюр", "ср, 18 листопада", "00:15", "Салон Бута"));
    }

    @Test
    @DisplayName("BOOKING_REMINDER body across the autumn DST switch uses Kyiv dates on both sides, not a fixed offset")
    void should_useKyivDates_when_reminderSpansDstSwitch() {
        // 2026-10-25 23:30 Kyiv (EET after the 04:00→03:00 switch that night) → visit 2026-10-27 00:15 Kyiv (Tuesday).
        // A fixed summer +3 offset would read "today" as 10-26 and print «завтра о 01:15».
        Clock afterSwitch = clockAt("2026-10-25T21:30:00Z");
        Instant startsAt = Instant.parse("2026-10-26T22:15:00Z");

        String body = PushCopy.body(
                InAppNotificationType.BOOKING_REMINDER, true, reminderParams(startsAt), afterSwitch);

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                "Манікюр", "вт, 27 жовтня", "00:15", "Салон Бута"));
    }

    @Test
    @DisplayName("BOOKING_REMINDER body without a clock never guesses a relative word: the short date")
    void should_renderShortDate_when_noClockGiven() {
        String body = PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, reminderParams(STARTS_AT));

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                "Манікюр", "сб, 3 жовтня", "14:30", "Салон Бута"));
    }

    @Test
    @DisplayName("BOOKING_REMINDER body in winter (EET, UTC+2) renders Kyiv wall time, not a fixed summer offset")
    void should_renderKyivWinterTime_when_reminderStartsInWinter() {
        // 2026-12-05T12:30:00Z == 14:30 in Europe/Kyiv (EET, UTC+2); a fixed +3 offset would print 15:30.
        NotificationParams params = new NotificationParams(
                "Салон Бута", "Манікюр", 1, Instant.parse("2026-12-05T12:30:00Z"), "Салон Бута", null, null, null);

        assertThat(PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, params, clockAt("2026-12-04T12:30:00Z")))
                .isEqualTo(BookingReminderPushExpectedCopy.body(
                        "Манікюр", BookingReminderPushExpectedCopy.TOMORROW, "14:30", "Салон Бута"));
    }

    @Test
    @DisplayName("BOOKING_REMINDER body never appends «+N» even when the params carry serviceCount > 1")
    void should_notAppendServiceCount_when_reminderParamsCarryCount() {
        NotificationParams params = new NotificationParams(
                "Салон Бута", "Манікюр", 3, STARTS_AT, "Салон Бута", null, null, null);

        assertThat(PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, params, DAY_BEFORE))
                .isEqualTo(BookingReminderPushExpectedCopy.body(
                        "Манікюр", BookingReminderPushExpectedCopy.TOMORROW, "14:30", "Салон Бута"));
    }

    @Test
    @DisplayName("BOOKING_REMINDER body never carries a note, phone or e-mail planted in a name")
    void should_stripContactData_when_reminderNamesCarryIt() {
        NotificationParams params = new NotificationParams(
                "Салон www.evil.com", "Манікюр\u0000", 1, STARTS_AT, "Салон", "Ірина", null, null);

        String body = PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, params, DAY_BEFORE);

        assertThat(body).isEqualTo(BookingReminderPushExpectedCopy.body(
                        "Манікюр", BookingReminderPushExpectedCopy.TOMORROW, "14:30", "Салон"))
                .doesNotContain("evil", "@", "+380");
    }

    @Test
    @DisplayName("BOOKING_REMINDER with lost access (params null) or a missing start falls back to the generic body")
    void should_returnGenericBody_when_reminderParamsMissing() {
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true, null, DAY_BEFORE))
                .isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_REMINDER, true,
                new NotificationParams("Салон", "Манікюр", 1, null, null, null, null, null), DAY_BEFORE))
                .isEqualTo(PushCopy.GENERIC_BODY);
    }

    @Test
    @DisplayName("declined, rescheduled and (B527) created titles differ by audience; the rest do not")
    void should_differByAudience_when_declinedOrRescheduled() {
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_DECLINED, true))
                .isEqualTo("Ваш запис скасовано");
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_DECLINED, false))
                .isEqualTo("Запис скасовано");
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_RESCHEDULED, true))
                .isEqualTo("Ваш запис перенесено");
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_RESCHEDULED, false))
                .isEqualTo("Запис перенесено");
        // B527 (NTF-67): an attached guest / walk-in booking also reaches the client — «Вас записано» (the provider
        // copy is unchanged).
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_CREATED, true)).isEqualTo("Вас записано");
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_CREATED, false)).isEqualTo("Новий запис");
        assertThat(PushCopy.title(InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT, true))
                .isEqualTo(PushCopy.title(InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT, false));
    }

    @Test
    @DisplayName("provider body appends the performing master when masterName is set; client body never does")
    void should_appendMaster_when_masterNameSet() {
        NotificationParams withMaster = new NotificationParams(
                "Олена Коваленко", "Манікюр", 1, STARTS_AT, "Salon", "Ірина Мельник", null, null);

        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, false, withMaster))
                .isEqualTo("Олена Коваленко — Манікюр, сб, 3 жовтня, 14:30 · майстер Ірина Мельник");
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, true, withMaster))
                .isEqualTo("Манікюр, сб, 3 жовтня, 14:30 — Олена Коваленко");
    }

    @Test
    @DisplayName("provider body is byte-identical when masterName is null")
    void should_matchLegacyBody_when_masterNameNull() {
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams("Олена Коваленко", "Манікюр", 1)))
                .isEqualTo("Олена Коваленко — Манікюр, сб, 3 жовтня, 14:30");
    }

    @Test
    @DisplayName("provider body leads with the counterpart: name — service, Kyiv date/time")
    void should_leadWithCounterpart_when_providerBody() {
        String body = PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams("Олена Коваленко", "Манікюр", 1));

        assertThat(body).isEqualTo("Олена Коваленко — Манікюр, сб, 3 жовтня, 14:30");
    }

    @Test
    @DisplayName("client body leads with the service and ends with the provider")
    void should_endWithCounterpart_when_clientBody() {
        String body = PushCopy.body(InAppNotificationType.BOOKING_DECLINED, true,
                bookingParams("Салон Оазис", "Манікюр", 1));

        assertThat(body).isEqualTo("Манікюр, сб, 3 жовтня, 14:30 — Салон Оазис");
    }

    @Test
    @DisplayName("a multi-service visit appends +N to the first service")
    void should_appendExtraServices_when_countAboveOne() {
        String body = PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams("Олена", "Манікюр", 3));

        assertThat(body).contains("Манікюр +2");
    }

    @Test
    @DisplayName("a rescheduled body says «новий час»")
    void should_sayNewTime_when_rescheduled() {
        String provider = PushCopy.body(InAppNotificationType.BOOKING_RESCHEDULED, false,
                bookingParams("Олена", "Манікюр", 1));
        String client = PushCopy.body(InAppNotificationType.BOOKING_RESCHEDULED, true,
                bookingParams("Салон", "Манікюр", 1));

        assertThat(provider).isEqualTo("Олена — Манікюр, новий час: сб, 3 жовтня, 14:30");
        assertThat(client).isEqualTo("Манікюр, новий час: сб, 3 жовтня, 14:30 — Салон");
    }

    @Test
    @DisplayName("the time is rendered in Europe/Kyiv, not UTC")
    void should_renderKyivTime_when_instantGiven() {
        // 2026-12-31T22:30:00Z is 00:30 on 1 January in Kyiv (EET, UTC+2) — crosses the day.
        String label = PushCopy.whenLabel(Instant.parse("2026-12-31T22:30:00Z"));

        assertThat(label).isEqualTo("пт, 1 січня, 00:30");
    }

    @Test
    @DisplayName("invite-accepted names the new teammate and role")
    void should_nameTeammateAndRole_when_inviteAccepted() {
        NotificationParams admin = new NotificationParams(
                null, null, 0, null, null, null, "Ірина Мельник", Role.SALON_ADMIN);
        NotificationParams master = new NotificationParams(
                null, null, 0, null, null, null, "Ірина Мельник", Role.SALON_MASTER);

        assertThat(PushCopy.body(InAppNotificationType.INVITE_ACCEPTED, false, admin))
                .isEqualTo("Ірина Мельник тепер у команді — адміністратор");
        assertThat(PushCopy.body(InAppNotificationType.INVITE_ACCEPTED, false, master))
                .isEqualTo("Ірина Мельник тепер у команді — майстер");
    }

    @ParameterizedTest
    @EnumSource(InAppNotificationType.class)
    @DisplayName("null params (lost access) yield the generic body for every type")
    void should_returnGenericBody_when_paramsNull(InAppNotificationType type) {
        assertThat(PushCopy.body(type, false, null)).isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(type, true, null)).isEqualTo(PushCopy.GENERIC_BODY);
    }

    @Test
    @DisplayName("a missing service, counterpart or time yields the generic body, never a half sentence")
    void should_returnGenericBody_when_fieldMissing() {
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams(null, "Манікюр", 1))).isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams("Олена", null, 1))).isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                new NotificationParams("Олена", "Манікюр", 1, null, null, null, null, null)))
                .isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(InAppNotificationType.INVITE_ACCEPTED, false,
                new NotificationParams(null, null, 0, null, null, null, null, null)))
                .isEqualTo(PushCopy.GENERIC_BODY);
    }

    @Test
    @DisplayName("control and bidi characters are stripped and an over-long name is capped")
    void should_sanitizeNames_when_controlOrOverlong() {
        String hostile = "Оле‮на\n\t Коваль​";
        String body = PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams(hostile, "Манікюр", 1));
        String capped = PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams("Я".repeat(500), "Манікюр", 1));

        assertThat(body).startsWith("Олена Коваль — ").doesNotContain("‮").doesNotContain("​");
        assertThat(capped.length()).isLessThan(120);
        assertThat(capped).contains("…");
    }

    private static String providerBodyFor(String counterpart) {
        return PushCopy.body(InAppNotificationType.BOOKING_CREATED, false, bookingParams(counterpart, "Манікюр", 1));
    }

    @Test
    @DisplayName("a URL planted in a counterpart name is removed from the lock-screen body")
    void should_stripUrl_when_counterpartNameContainsLink() {
        String body = providerBodyFor("Олена https://evil.example/pay");

        assertThat(body).startsWith("Олена — Манікюр").doesNotContain("evil").doesNotContain("://");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Олена www.evil.xyz", "Олена evil.com", "Олена EVIL.COM/pay", "Олена (evil.ua)",
            "Олена bit.ly.top", "Олена ｗｗｗ．evil．ｃｏｍ", "Олена evil​.com"})
    @DisplayName("www and bare-domain variants (any case, full-width, zero-width-split) are removed")
    void should_stripDomain_when_nameCarriesWwwOrBareDomain(String hostile) {
        String body = providerBodyFor(hostile);

        assertThat(body).startsWith("Олена — Манікюр").doesNotContainIgnoringCase("evil");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Олена evil.app", "Олена bit.ly", "Олена x.shop", "Олена сайт.укр", "Олена evil。com",
            "Олена evil．com", "Олена evil｡com", "Олена evil . com", "Олена evil .com",
            "Олена 192.168.0.1", "Олена evil.dev/pay"})
    @DisplayName("TLD-agnostic: any word + dot-like char + 2+ letters (any script, spaced, CJK/full-width dot) is removed")
    void should_stripHost_when_dotShapeEvenOnUnlistedTld(String hostile) {
        String body = providerBodyFor(hostile);

        assertThat(body).startsWith("Олена — Манікюр")
                .doesNotContainIgnoringCase("evil").doesNotContainIgnoringCase("bit")
                .doesNotContain("shop").doesNotContain("укр").doesNotContain("192");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Олена evil·com", "Олена evil‧com"})
    @DisplayName("a tight middle dot (U+00B7 / U+2027) counts as a host dot and is removed")
    void should_stripHost_when_middleDotUsedAsDot(String hostile) {
        assertThat(providerBodyFor(hostile)).startsWith("Олена — Манікюр").doesNotContain("evil");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Анна · Марія", "Анна ‧ Марія"})
    @DisplayName("a SPACED middle dot is a separator, not a host: the real name survives unchanged")
    void should_keepName_when_middleDotIsSpacedSeparator(String name) {
        assertThat(providerBodyFor(name)).startsWith(name + " — Манікюр");
    }

    @Test
    @DisplayName("an enormous raw name is bounded before normalisation and still capped at 40 code points + ellipsis")
    void should_boundRawInput_when_nameIsHuge() {
        String body = providerBodyFor("Я".repeat(100_000));
        String name = body.substring(0, body.indexOf(" — "));

        assertThat(name.codePointCount(0, name.length())).isEqualTo(41);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Олена Коваленко", "Анна-Марія", "O'Neil", "Олена К.", "Олена К. Коваленко", "St. John",
            "Іван Т.", "Ольга...", "Марія т.д."})
    @DisplayName("regression: legitimate names, a trailing initial and a dot followed by a space survive unchanged")
    void should_keepName_when_initialOrAbbreviationDot(String name) {
        assertThat(providerBodyFor(name)).startsWith(name + " — Манікюр");
    }

    @Test
    @DisplayName("documented trade-off: an initial glued to a surname without a space reads as a host and is removed")
    void should_stripGluedInitial_when_noSpaceAfterDot() {
        assertThat(providerBodyFor("О.Коваленко")).isEqualTo(PushCopy.GENERIC_BODY);
    }

    @Test
    @DisplayName("a name that is only a URL leaves nothing visible, so the generic body is used")
    void should_returnGenericBody_when_nameIsOnlyUrl() {
        assertThat(providerBodyFor("https://evil.example")).isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(providerBodyFor("www.evil.com")).isEqualTo(PushCopy.GENERIC_BODY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Олена Коваленко", "Іван Петро-Мельник", "Оксана О'Нілл-Шевченко", "Марія 💅🏽"})
    @DisplayName("a legitimate Cyrillic name (hyphen, apostrophe, emoji) is left unchanged")
    void should_keepName_when_legitimateCyrillic(String name) {
        assertThat(providerBodyFor(name)).startsWith(name + " — Манікюр");
    }

    @Test
    @DisplayName("NBSP, LINE SEPARATOR and PARAGRAPH SEPARATOR collapse like ordinary spaces")
    void should_collapseUnicodeWhitespace_when_nameHasNbspOrSeparators() {
        assertThat(providerBodyFor("Олена  Коваль  Іванівна"))
                .startsWith("Олена Коваль Іванівна — ");
    }

    @Test
    @DisplayName("ZWJ and VS16 survive so a multi-codepoint emoji is not broken; other format chars go")
    void should_keepZwjAndVs16_when_emojiSequence() {
        String family = "👩‍💻"; // woman technologist (ZWJ sequence)
        String heart = "❤️";

        assertThat(providerBodyFor("Олена " + family + heart + "‮​"))
                .startsWith("Олена " + family + heart + " — ");
    }

    @Test
    @DisplayName("every name is capped at 40 code points, never splitting a surrogate pair")
    void should_capNamesAtForty_when_nameOverlong() {
        String body = providerBodyFor("💅".repeat(100));
        String name = body.substring(0, body.indexOf(" — "));

        assertThat(name.codePointCount(0, name.length())).isEqualTo(41); // 40 + the ellipsis
        assertThat(name).endsWith("…");
    }

    @Test
    @DisplayName("a whitespace-only name counts as missing")
    void should_returnGenericBody_when_nameBlankAfterSanitising() {
        assertThat(PushCopy.body(InAppNotificationType.BOOKING_CREATED, false,
                bookingParams(" ​\n ", "Манікюр", 1))).isEqualTo(PushCopy.GENERIC_BODY);
    }

    @Test
    @DisplayName("NotificationParams has no field a note, phone or e-mail could travel in")
    void should_carryNoNoteOrContactField_when_paramsShapeInspected() {
        // PushCopy reads ONLY this record. If someone adds a note/phone/email component to it, this
        // fails and forces a deliberate decision about the lock screen (locked rule: never).
        assertThat(java.util.Arrays.stream(NotificationParams.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .containsExactly("counterpartName", "serviceName", "serviceCount", "startsAt",
                        "salonName", "masterName", "subjectName", "subjectRole",
                        // phase 372: a category name and the admin's reject reason (free text, never on a lock screen)
                        "categoryName", "decisionReason",
                        // phase 415: an enum (content kind of a moderation outcome), never free text
                        "contentKind",
                        // B516 (AUTH-D19): the account's OWN masked phone / email for the in-app feed only; PushCopy
                        // never renders it (SecurityNoticePushCopyTest pins the lock-screen body without it)
                        "maskedContact",
                        // B673 (AUTH-118): masked provider emails for the in-app reset notice only; PushCopy never
                        // renders it (SecurityNoticePushCopyTest pins it)
                        "unlinkActions");
    }

    @Test
    @DisplayName("phase 415 follow-up: REVIEW_ABOUT_YOU_REMOVED push title is «Відгук видалено» for every recipient")
    void should_useLockedTitle_when_reviewAboutYouRemoved() {
        assertThat(PushCopy.title(InAppNotificationType.REVIEW_ABOUT_YOU_REMOVED, true)).isEqualTo("Відгук видалено");
        assertThat(PushCopy.title(InAppNotificationType.REVIEW_ABOUT_YOU_REMOVED, false)).isEqualTo("Відгук видалено");
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} / {1}")
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "REPORT_CONTENT_REMOVED | REVIEW          | Дякуємо! Ми переглянули вашу скаргу, і вміст видалено.",
            "REPORT_NO_VIOLATION    | PORTFOLIO_PHOTO | Ми переглянули вашу скаргу і не знайшли порушень правил.",
            "REPORT_REVIEWED        | PROFILE         | Дякуємо! Скаргу підтверджено — ми зв'яжемося з власником профілю.",
            "REPORT_REVIEWED        | REVIEW          | Дякуємо! Ми переглянули вашу скаргу.",
            "CONTENT_REMOVED        | REVIEW          | Ваш відгук видалено через порушення правил спільноти.",
            "CONTENT_REMOVED        | CLIENT_REVIEW   | Ваш відгук про клієнта видалено через порушення правил спільноти.",
            "CONTENT_REMOVED        | PORTFOLIO_PHOTO | Ваше фото видалено через порушення правил спільноти.",
            "REVIEW_ABOUT_YOU_REMOVED | REVIEW        | Відгук про вас видалено модерацією Beautica: він порушував правила спільноти.",
            "REVIEW_ABOUT_YOU_REMOVED | CLIENT_REVIEW | Відгук про вас видалено модерацією Beautica: він порушував правила спільноти."
    })
    @DisplayName("phase 415: moderation outcome bodies are the locked feed texts per content kind")
    void should_useLockedCopy_when_moderationOutcome(InAppNotificationType type,
                                                     com.beautica.notification.inapp.dto.ModeratedContentKind kind,
                                                     String expected) {
        String body = PushCopy.body(type, true, NotificationParams.moderationOutcome(kind));

        assertThat(body).isEqualTo(expected);
    }

    @Test
    @DisplayName("request-decision titles equal the mobile ARB titles (phase 412 l10n table)")
    void should_matchMobileTitles_when_requestDecisionTypes() {
        assertThat(PushCopy.title(InAppNotificationType.CATEGORY_REQUEST_APPROVED, false))
                .isEqualTo("Категорію схвалено");
        assertThat(PushCopy.title(InAppNotificationType.CATEGORY_REQUEST_REJECTED, false))
                .isEqualTo("Категорію відхилено");
        assertThat(PushCopy.title(InAppNotificationType.SERVICE_TYPE_SUGGESTION_APPROVED, false))
                .isEqualTo("Тип послуги схвалено");
        assertThat(PushCopy.title(InAppNotificationType.SERVICE_TYPE_SUGGESTION_REJECTED, false))
                .isEqualTo("Тип послуги відхилено");
    }

    @Test
    @DisplayName("request-decision bodies name the category / service type and never carry the reject reason")
    void should_nameCategoryAndType_and_omitReason_when_requestDecisionBody() {
        NotificationParams category = new NotificationParams(
                null, null, 0, null, null, null, null, null, "Нейл-арт", "SECRET-REASON");
        NotificationParams suggestion = new NotificationParams(
                null, "Гель-лак", 0, null, null, null, null, null, "Нейл-арт", "SECRET-REASON");

        assertThat(PushCopy.body(InAppNotificationType.CATEGORY_REQUEST_APPROVED, false, category))
                .isEqualTo("Категорія «Нейл-арт» тепер доступна для ваших послуг");
        assertThat(PushCopy.body(InAppNotificationType.CATEGORY_REQUEST_REJECTED, false, category))
                .isEqualTo("Запит на категорію «Нейл-арт» відхилено");
        assertThat(PushCopy.body(InAppNotificationType.SERVICE_TYPE_SUGGESTION_APPROVED, false, suggestion))
                .isEqualTo("Тип послуги «Гель-лак» у категорії «Нейл-арт» тепер доступний");
        assertThat(PushCopy.body(InAppNotificationType.SERVICE_TYPE_SUGGESTION_REJECTED, false, suggestion))
                .isEqualTo("Пропозицію типу послуги «Гель-лак» (Нейл-арт) відхилено")
                .doesNotContain("SECRET-REASON");
    }

    @Test
    @DisplayName("request-decision body falls back to the generic text when params or the name are missing")
    void should_fallBackToGeneric_when_requestDecisionParamsMissing() {
        NotificationParams noName = new NotificationParams(
                null, null, 0, null, null, null, null, null, null, null);

        assertThat(PushCopy.body(InAppNotificationType.CATEGORY_REQUEST_APPROVED, false, null))
                .isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(InAppNotificationType.CATEGORY_REQUEST_REJECTED, false, noName))
                .isEqualTo(PushCopy.GENERIC_BODY);
        assertThat(PushCopy.body(InAppNotificationType.SERVICE_TYPE_SUGGESTION_APPROVED, false, noName))
                .isEqualTo(PushCopy.GENERIC_BODY);
    }
}
