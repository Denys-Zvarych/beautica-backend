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

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Telegram account events — CLIENT column of D16 and the D20 dependency rule (phase 772)")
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
    @DisplayName("part 1: no provider or admin role gets any type")
    void should_allowNothing_when_recipientIsNotClient(InAppNotificationType type) {
        assertThat(Arrays.stream(Role.values()).filter(role -> role != Role.CLIENT))
                .noneMatch(role -> TelegramAccountEvents.allows(type, role));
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
