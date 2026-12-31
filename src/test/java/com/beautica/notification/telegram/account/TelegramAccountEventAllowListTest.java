package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.notification.channel.GuestMessageRouter;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.sms.SmsService;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Telegram account events — the columns of D16 and the D20 dependency rule (phase 772)")
class TelegramAccountEventAllowListTest {

    private static final Set<InAppNotificationType> CLIENT_EVENTS = EnumSet.of(
            InAppNotificationType.BOOKING_CREATED,
            InAppNotificationType.BOOKING_RESCHEDULED,
            InAppNotificationType.BOOKING_DECLINED,
            InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED,
            InAppNotificationType.BOOKING_CANCELLED_MASTER_REMOVED,
            InAppNotificationType.BOOKING_REMINDER);

    @ParameterizedTest
    @EnumSource(InAppNotificationType.class)
    @DisplayName("a client gets exactly the listed types")
    void should_allowOnlyListedTypes_when_recipientIsClient(InAppNotificationType type) {
        assertThat(TelegramAccountEvents.allows(type, Role.CLIENT)).isEqualTo(CLIENT_EVENTS.contains(type));
    }

    @ParameterizedTest
    @EnumSource(InAppNotificationType.class)
    @DisplayName("D16: each provider and admin role gets exactly its column")
    void should_followTableOfD16_when_recipientIsNotClient(InAppNotificationType type) {
        boolean booked = type == InAppNotificationType.BOOKING_CREATED
                || type == InAppNotificationType.BOOKING_RESCHEDULED
                || type == InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT;
        boolean declined = type == InAppNotificationType.BOOKING_DECLINED;
        Map<Role, Boolean> expected = Map.of(
                Role.INDEPENDENT_MASTER, booked,
                Role.SALON_MASTER, booked || declined,
                Role.SALON_OWNER, booked || declined,
                Role.SALON_ADMIN, booked);

        for (Role role : Role.values()) {
            if (role != Role.CLIENT) {
                assertThat(TelegramAccountEvents.allows(type, role)).as(role.name())
                        .isEqualTo(expected.getOrDefault(role, false));
            }
        }
    }

    @Test
    @DisplayName("D20: the account package reaches neither SMS nor the guest router")
    void should_notDependOnSmsOrGuestRouter_when_inAccountPackage() {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.beautica.notification.telegram.account");

        assertThat(classes).isNotEmpty();
        noClasses().should().dependOnClassesThat().areAssignableTo(SmsService.class)
                .orShould().dependOnClassesThat().areAssignableTo(GuestMessageRouter.class)
                .check(classes);
    }
}
