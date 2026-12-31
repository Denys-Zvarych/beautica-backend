package com.beautica.booking.domain;

import com.beautica.booking.entity.Booking;
import com.beautica.common.TimeZones;
import com.beautica.common.util.Placeholders;
import com.beautica.master.entity.Master;

import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Phase 693 — the ONE renderer of the guest 24h / 2h reminder (SMS, and Telegram by construction):
 *
 * <pre>
 * Beautica: завтра у Вас запис о {time}       (2h: «сьогодні»)
 * {provider}                                  (salon: «{salonName}, {masterName}», else the master)
 * {address}
 * Скасувати: {cancelUrl}                      (24h only; the 2h template has no link, GST-35)
 * </pre>
 *
 * Every provider value goes through {@link GuestSmsProviderText}; an absent or URL-like one is left out, and its line
 * too when nothing is left on it. The salon name is dropped when the text would exceed
 * {@value #MAX_CHARS_WITH_SALON} characters and a master name remains; master and address are never dropped for
 * length. Provider text is only ever a value, never part of the template (single pass). Never logged.
 *
 * <p>Callers must run inside the transaction that loaded {@code booking} with its master, user and salon.
 */
public final class GuestReminderSmsText {

    /** Two concatenated UCS-2 SMS parts (2 × 67 chars). */
    public static final int MAX_CHARS_WITH_SALON = 134;

    private static final String PROVIDER = "provider";
    private static final String ADDRESS = "address";
    private static final String CANCEL_URL = "cancelUrl";
    private static final Set<String> OPTIONAL = Set.of(PROVIDER, ADDRESS, CANCEL_URL);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private GuestReminderSmsText() {
    }

    /** Whether {@code template} shows the guest's own page, i.e. whether building that link is worth anything. */
    public static boolean showsCancelLink(String template) {
        return template.contains("{" + CANCEL_URL + "}");
    }

    /**
     * @param template  the 24h or 2h reminder template
     * @param booking   the booking, or the visit's item the reminder is sent for
     * @param cancelUrl the guest's own page, or {@code null} to drop the link line; ignored by a template without
     *                  {@code {cancelUrl}}
     */
    public static String render(String template, Booking booking, String cancelUrl) {
        Map<String, String> values = new HashMap<>();
        values.put("time", TIME_FMT.format(booking.getStartsAt().atZoneSameInstant(TimeZones.KYIV)));
        GuestSmsProviderText.address(GuestVisitAddress.of(booking)).ifPresent(address -> values.put(ADDRESS, address));
        if (cancelUrl != null && !cancelUrl.isBlank()) {
            values.put(CANCEL_URL, cancelUrl);
        }
        Optional<String> master = GuestSmsProviderText.masterName(fullName(booking.getMaster()))
                .filter(name -> !name.isBlank());
        Optional<String> salon = booking.getSalon() == null
                ? Optional.empty()
                : GuestSmsProviderText.salonName(booking.getSalon().getName()).filter(name -> !name.isBlank());
        values.put(PROVIDER, Stream.concat(salon.stream(), master.stream()).collect(Collectors.joining(", ")));
        String text = Placeholders.formatDroppingEmptyLines(template, values, OPTIONAL);
        if (salon.isPresent() && master.isPresent() && text.length() > MAX_CHARS_WITH_SALON) {
            values.put(PROVIDER, master.get());
            return Placeholders.formatDroppingEmptyLines(template, values, OPTIONAL);
        }
        return text;
    }

    // V157 / phase 294 D3: displayFirstName()/displayLastName() — a detached master has no user row. Null-safe halves.
    private static String fullName(Master master) {
        String firstName = master.displayFirstName();
        String lastName = master.displayLastName();
        String first = firstName == null ? "" : firstName.trim();
        String last = lastName == null ? "" : lastName.trim();
        return (first + " " + last).trim();
    }
}
