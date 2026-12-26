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
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GuestConfirmationSmsText — phase 693: the three-line confirmation")
class GuestConfirmationSmsTextTest {

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-11-03T08:00:00Z");
    private static final String LINK = "https://beautica.app/c/" + GuestCancelToken.generate().value();

    private final BookingSmsProperties.Sms sms = new BookingSmsProperties().getSms();

    @Test
    @DisplayName("salon booking → title, date/time, link: exactly, 92 chars with the prod origin")
    void should_renderThreeLines_when_salonBooking() {
        String text = GuestConfirmationSmsText.render(sms.getConfirmation(), linkBooking(salon()), LINK);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.confirmation(START, LINK)).hasSize(92);
    }

    @Test
    @DisplayName("independent master → the same three lines")
    void should_renderThreeLines_when_independentMaster() {
        String text = GuestConfirmationSmsText.render(sms.getConfirmation(), linkBooking(null), LINK);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.confirmation(START, LINK));
    }

    @Test
    @DisplayName("walk-in → the same three lines from the walk-in template")
    void should_renderThreeLines_when_walkIn() {
        Booking walkIn = Booking.staffBooking(master(), service(), salon(), START, START.plusHours(1),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380501111113", UUID.randomUUID());

        String text = GuestConfirmationSmsText.render(sms.getWalkInConfirmation(), walkIn, LINK);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.confirmation(START, LINK));
    }

    @Test
    @DisplayName("no link → two lines, 52 chars, no trailing line break")
    void should_dropLinkLine_when_noLink() {
        String text = GuestConfirmationSmsText.render(sms.getConfirmation(), linkBooking(null), null);

        assertThat(text).isEqualTo(GuestMessageExpectedCopy.confirmation(START, null))
                .hasSize(52)
                .doesNotEndWith("\n");
    }

    @Test
    @DisplayName("date and time are Kyiv wall clock: 22:30Z in June is 01:30 next day")
    void should_renderKyivWallClock_when_startIsUtc() {
        Booking booking = linkBooking(null, OffsetDateTime.parse("2027-06-14T22:30:00Z"));

        String text = GuestConfirmationSmsText.render(sms.getConfirmation(), booking, null);

        assertThat(text).endsWith("\n15.06.2027 о 01:30");
    }

    @Test
    @DisplayName("salon, master, address and service values never appear")
    void should_holdNoProviderText_when_rendered() {
        String text = GuestConfirmationSmsText.render(sms.getConfirmation(), linkBooking(salon()), LINK);

        assertThat(text).doesNotContain("Beauty Room", "Марія", "Левченко", "Хрещатик", "вхід", "Манікюр");
    }

    @Test
    @DisplayName("application.yml values of confirmation, walk-in-confirmation and reminder equal the Java defaults")
    void should_matchJavaDefaults_when_applicationYmlBound() throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        for (PropertySource<?> source
                : new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))) {
            sources.addLast(source);
        }

        Map<String, String> yml = new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources))
                .bind("app.booking.sms", Bindable.mapOf(String.class, String.class))
                .get();

        assertThat(yml)
                .containsEntry("confirmation", sms.getConfirmation())
                .containsEntry("walk-in-confirmation", sms.getWalkInConfirmation())
                .containsEntry("reminder", sms.getReminder())
                .doesNotContainKeys("confirmation-salon", "walk-in-confirmation-salon", "reminder-salon");
    }

    private static Booking linkBooking(Salon salon) {
        return linkBooking(salon, START);
    }

    private static Booking linkBooking(Salon salon, OffsetDateTime start) {
        return Booking.guestBooking(master(), service(), salon, start, start.plusHours(1),
                new BigDecimal("350.00"), null, 60, 0, "Олена", "Коваль", "+380501111113", null);
    }

    private static Master master() {
        User user = new User("m@beautica.test", "x", Role.SALON_MASTER, "Марія", "Левченко", null);
        return Master.builder().user(user).isActive(true).build();
    }

    private static MasterServiceAssignment service() {
        ServiceDefinition definition = ServiceDefinition.builder()
                .name("Манікюр").baseDurationMinutes(60).bufferMinutesAfter(0)
                .basePrice(new BigDecimal("350.00")).build();
        return MasterServiceAssignment.builder().serviceDefinition(definition).isActive(true).build();
    }

    private static Salon salon() {
        return Salon.builder().id(UUID.randomUUID()).name("Beauty Room").street("Хрещатик").buildingNo("10")
                .locationNote("вхід з двору").isActive(true).build();
    }
}
