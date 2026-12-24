package com.beautica.booking.domain;

import com.beautica.auth.Role;
import com.beautica.booking.GuestMessageExpectedCopy;
import com.beautica.booking.entity.Booking;
import com.beautica.config.BookingSmsProperties;
import com.beautica.master.entity.Master;
import com.beautica.salon.entity.Salon;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GuestReminderSmsText — phase 693: the short 24h / 2h reminder")
class GuestReminderSmsTextTest {

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-11-03T12:00:00Z");
    private static final String LINK = "https://beautica.app/c/Ab3dE5gH7jK9mN1p";
    private static final String MASTER = "Олена Коваль";
    private static final String ADDRESS = "вул. Городоцька, 45, Львів";
    private static final String SALON = "Салон Краса";

    private final BookingSmsProperties.Sms sms = new BookingSmsProperties().getSms();

    @Test
    @DisplayName("approved 24h, independent master: exact text, 127 chars")
    void should_renderDayBeforeText_when_independentMaster() {
        String text = dayBefore(independent(), LINK);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.reminder24h(START, MASTER, ADDRESS, LINK)).hasSize(127);
    }

    @Test
    @DisplayName("approved 2h, independent master: exact text, 129 chars")
    void should_renderTwoHourText_when_independentMaster() {
        String text = twoHour(independent(), LINK);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.reminder2h(START, MASTER, ADDRESS, LINK)).hasSize(129);
    }

    @Test
    @DisplayName("approved 24h, salon: «salon, master», exact text, 134 chars")
    void should_renderDayBeforeText_when_salon() {
        String text = dayBefore(atSalon("Лілія"), LINK);

        assertThat(text)
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, "Лілія, " + MASTER, ADDRESS, LINK))
                .hasSize(134);
    }

    @Test
    @DisplayName("approved 2h, salon: «salon, master», exact text, 134 chars")
    void should_renderTwoHourText_when_salon() {
        String text = twoHour(atSalon("Лад"), LINK);

        assertThat(text)
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, "Лад, " + MASTER, ADDRESS, LINK))
                .hasSize(134);
    }

    @Test
    @DisplayName("«Салон Краса» would make 140 / 142 chars → dropped, 127 / 129 sent")
    void should_dropSalon_when_salonNameDoesNotFit() {
        assertThat(dayBefore(atSalon(SALON), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, MASTER, ADDRESS, LINK))
                .hasSize(127);
        assertThat(twoHour(atSalon(SALON), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, MASTER, ADDRESS, LINK))
                .hasSize(129);
    }

    @Test
    @DisplayName("«Лілія»: kept at 24h (134), dropped at 2h (136)")
    void should_keepSalonAtDayBeforeOnly_when_twoHourTextIs136() {
        assertThat(dayBefore(atSalon("Лілія"), LINK)).contains("\nЛілія, " + MASTER + "\n");
        assertThat(twoHour(atSalon("Лілія"), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, MASTER, ADDRESS, LINK));
    }

    @Test
    @DisplayName("24h: exactly 134 chars keeps the salon name")
    void should_keepSalon_when_dayBeforeTextIs134() {
        String salon = "С".repeat(5);

        assertThat(dayBefore(atSalon(salon), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, salon + ", " + MASTER, ADDRESS, LINK))
                .hasSize(134);
    }

    @Test
    @DisplayName("24h: 135 chars drops the salon name")
    void should_dropSalon_when_dayBeforeTextIs135() {
        assertThat(dayBefore(atSalon("С".repeat(6)), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, MASTER, ADDRESS, LINK));
    }

    @Test
    @DisplayName("2h: exactly 134 chars keeps the salon name")
    void should_keepSalon_when_twoHourTextIs134() {
        String salon = "С".repeat(3);

        assertThat(twoHour(atSalon(salon), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, salon + ", " + MASTER, ADDRESS, LINK))
                .hasSize(134);
    }

    @Test
    @DisplayName("2h: 135 chars drops the salon name")
    void should_dropSalon_when_twoHourTextIs135() {
        assertThat(twoHour(atSalon("С".repeat(4)), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, MASTER, ADDRESS, LINK));
    }

    @Test
    @DisplayName("master 40 + address 60 chars: both kept (189 / 191), salon gone")
    void should_keepMasterAndAddress_when_bothAtCaps() {
        String first = "А".repeat(20);
        String last = "Б".repeat(19);
        String street = "В".repeat(60);
        Booking booking = booking(user(first, last, null, null), salon(SALON, street, null));
        String master = first + " " + last;

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, master, street, LINK))
                .hasSize(189);
        assertThat(twoHour(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, master, street, LINK))
                .hasSize(191);
    }

    @Test
    @DisplayName("master over 40 and address over 60 are cut with «…», both stay, at most 191 chars")
    void should_cutMasterAndAddress_when_bothOverCaps() {
        Booking booking = booking(user("А".repeat(30), "Б".repeat(30), null, null),
                salon(SALON, "В".repeat(80), null));
        String master = "А".repeat(30) + " " + "Б".repeat(8) + "…";
        String street = "В".repeat(59) + "…";

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, master, street, LINK))
                .hasSize(189);
        assertThat(twoHour(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder2h(START, master, street, LINK))
                .hasSize(191);
    }

    @Test
    @DisplayName("a salon name over 40 that is the only name is cut with «…» and kept")
    void should_cutAndKeepSalon_when_overCapAndOnlyName() {
        Booking booking = booking(user("", "", null, null), salon("С".repeat(50), ADDRESS, null));

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, "С".repeat(39) + "…", ADDRESS, LINK));
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "t.me/promo"})
    @DisplayName("no address, or a URL-like one → the address line is dropped")
    void should_dropAddressLine_when_addressAbsentOrUrlLike(String street) {
        Booking booking = booking(user("Олена", "Коваль", street, null), null);

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, MASTER, null, LINK));
    }

    @Test
    @DisplayName("no link → the link line is dropped, no trailing line break")
    void should_dropLinkLine_when_noLink() {
        assertThat(dayBefore(independent(), null))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, MASTER, ADDRESS, null))
                .doesNotEndWith("\n")
                .doesNotContain("Скасувати");
    }

    @ParameterizedTest
    @CsvSource(value = {"t.me/promo|Знижки", "''|''"}, delimiter = '|')
    @DisplayName("URL-like or empty master, independent → the provider line is dropped")
    void should_dropProviderLine_when_independentMasterUnusable(String first, String last) {
        Booking booking = booking(user(first, last, ADDRESS, null), null);

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, null, ADDRESS, LINK));
    }

    @ParameterizedTest
    @CsvSource(value = {"t.me/promo|Знижки", "''|''"}, delimiter = '|')
    @DisplayName("URL-like or empty master, salon → the salon name alone")
    void should_showSalonAlone_when_salonMasterUnusable(String first, String last) {
        Booking booking = booking(user(first, last, null, null), salon(SALON, ADDRESS, null));

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, SALON, ADDRESS, LINK));
    }

    @Test
    @DisplayName("a master named only with U+2003 gives no master line, and a salon booking the salon name alone")
    void should_treatMasterAsAbsent_when_namesAreEmSpaces() {
        String blank = "\u2003";
        Booking independent = booking(user(blank, blank, ADDRESS, null), null);
        Booking salonBooking = booking(user(blank, blank, null, null), salon(SALON, ADDRESS, null));

        assertThat(dayBefore(independent, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, null, ADDRESS, LINK));
        assertThat(dayBefore(salonBooking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, SALON, ADDRESS, LINK));
    }

    @Test
    @DisplayName("a salon name that is the only name left is kept even over 134 chars")
    void should_keepSalonAlone_when_overLimit() {
        String salon = "С".repeat(40);
        String street = "В".repeat(60);
        Booking booking = booking(user("", "", null, null), salon(salon, street, null));

        String text = dayBefore(booking, LINK);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.reminder24h(START, salon, street, LINK));
        assertThat(text.length()).isGreaterThan(GuestReminderSmsText.MAX_CHARS_WITH_SALON);
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "Знижки на beauty-deals.com"})
    @DisplayName("URL-like or empty salon name → the master only")
    void should_showMasterOnly_when_salonNameUnusable(String salon) {
        // No link, so the text is short enough that length could not be what drops the name.
        assertThat(dayBefore(atSalon(salon), null))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, MASTER, ADDRESS, null));
    }

    @Test
    @DisplayName("a salon booking uses the salon's address, never the master's")
    void should_useSalonAddress_when_salonBooking() {
        Booking booking = booking(user("Олена", "Коваль", "Хуторівка", "40А"), salon(SALON, ADDRESS, null));

        assertThat(dayBefore(booking, LINK)).contains("\n" + ADDRESS + "\n").doesNotContain("Хуторівка");
    }

    @Test
    @DisplayName("a line break in a name is flattened")
    void should_flattenLineBreak_when_nameHasOne() {
        assertThat(dayBefore(atSalon("С\nК"), LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, "С К, " + MASTER, ADDRESS, LINK));
    }

    @Test
    @DisplayName("a salon named {cancelUrl} stays literal (single pass)")
    void should_keepPlaceholderLiteral_when_salonNameIsPlaceholder() {
        Booking booking = booking(user("Олена", "Коваль", null, null), salon("{cancelUrl}", null, null));

        assertThat(dayBefore(booking, LINK))
                .isEqualTo(GuestMessageExpectedCopy.reminder24h(START, "{cancelUrl}, " + MASTER, null, LINK));
    }

    @Test
    @DisplayName("service name and location note never appear")
    void should_holdNoServiceOrNote_when_rendered() {
        assertThat(dayBefore(atSalon(SALON), LINK)).doesNotContain("Манікюр", "вхід з двору", "(");
    }

    @Test
    @DisplayName("the time is Kyiv wall clock, DST-aware")
    void should_renderKyivTime_when_startIsUtc() {
        Booking booking = booking(user("Олена", "Коваль", null, null), null,
                OffsetDateTime.parse("2027-06-15T07:00:00Z"));

        assertThat(dayBefore(booking, null)).startsWith("Beautica: завтра у Вас запис о 10:00\n");
    }

    private String dayBefore(Booking booking, String link) {
        return GuestReminderSmsText.render(sms.getReminder(), booking, link);
    }

    private String twoHour(Booking booking, String link) {
        return GuestReminderSmsText.render(sms.getReminder2h(), booking, link);
    }

    private static Booking independent() {
        return booking(user("Олена", "Коваль", ADDRESS, null), null);
    }

    private static Booking atSalon(String salonName) {
        return booking(user("Олена", "Коваль", null, null), salon(salonName, ADDRESS, null));
    }

    private static User user(String first, String last, String street, String buildingNo) {
        User user = new User("m@beautica.test", "x", Role.SALON_MASTER, first, last, null);
        user.setStreet(street);
        user.setBuildingNo(buildingNo);
        return user;
    }

    private static Salon salon(String name, String street, String buildingNo) {
        return Salon.builder().id(UUID.randomUUID()).name(name).street(street).buildingNo(buildingNo)
                .locationNote("вхід з двору").isActive(true).build();
    }

    private static Booking booking(User user, Salon salon) {
        return booking(user, salon, START);
    }

    private static Booking booking(User user, Salon salon, OffsetDateTime start) {
        Master master = Master.builder().user(user).isActive(true).build();
        ServiceDefinition definition = ServiceDefinition.builder()
                .name("Манікюр").baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        MasterServiceAssignment assignment = MasterServiceAssignment.builder()
                .master(master).serviceDefinition(definition).isActive(true).build();
        return Booking.guestBooking(master, assignment, salon, start, start.plusHours(1),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380501111113", null);
    }
}
