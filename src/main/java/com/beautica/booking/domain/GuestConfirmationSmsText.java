package com.beautica.booking.domain;

import com.beautica.booking.entity.Booking;
import com.beautica.common.TimeZones;
import com.beautica.common.util.Placeholders;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Phase 435 follow-up — the ONE renderer of the guest «Ваш запис підтверджено!» text, shared by the LINK confirmation
 * SMS ({@code GuestBookingService}), the walk-in confirmation SMS ({@code StaffBookingService}) and the Telegram
 * details sent after linking ({@code GuestBookingDetailsText}), so the Telegram copy is the SMS copy by construction.
 * Phase 693 — three lines:
 *
 * <pre>
 * Beautica: Ваш запис підтверджено!
 * {date} о {time}
 * {cancelUrl}
 * </pre>
 *
 * No salon, master, service or address: those are on the guest's own page. The link line is dropped without a link
 * (Telegram for a row created before V230). Never logged.
 */
public final class GuestConfirmationSmsText {

    private static final String CANCEL_URL = "cancelUrl";
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final Set<String> OPTIONAL = Set.of(CANCEL_URL);

    private GuestConfirmationSmsText() {
    }

    /**
     * @param template  the LINK or walk-in confirmation template
     * @param first     the booking, or a visit's first item (its start is shown)
     * @param cancelUrl the guest's own page, or {@code null} to drop the link line
     */
    public static String render(String template, Booking first, String cancelUrl) {
        OffsetDateTime kyiv = first.getStartsAt().atZoneSameInstant(TimeZones.KYIV).toOffsetDateTime();
        Map<String, String> values = new HashMap<>();
        values.put("date", DATE_FMT.format(kyiv));
        values.put("time", TIME_FMT.format(kyiv));
        if (cancelUrl != null && !cancelUrl.isBlank()) {
            values.put(CANCEL_URL, cancelUrl);
        }
        return Placeholders.formatDroppingEmptyLines(template, values, OPTIONAL);
    }
}
