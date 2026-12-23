package com.beautica.user;

import com.beautica.auth.Role;
import com.beautica.auth.social.SocialProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("User — every writer of users.email stores it normalised (B689 D2)")
class UserEmailNormalisationTest {

    private static User user(String email) {
        return new User(email, null, Role.CLIENT, "Олена", null, null);
    }

    @Test
    @DisplayName("a constructed user stores the email in lower case")
    void should_storeLowerCase_when_constructed() {
        assertThat(user(" A@X.Example ").getEmail()).isEqualTo("a@x.example");
    }

    @Test
    @DisplayName("a user constructed without an email keeps null")
    void should_keepNull_when_constructedWithoutEmail() {
        assertThat(user(null).getEmail()).isNull();
    }

    @Test
    @DisplayName("a confirmed email is stored in lower case")
    void should_storeLowerCase_when_confirmed() {
        User user = user(null);

        user.confirmEmail("B@X.example");

        assertThat(user.getEmail()).isEqualTo("b@x.example");
    }

    @Test
    @DisplayName("providers taking over in turn park the own email once")
    void should_parkOwnEmailOnce_when_providersTakeOverInTurn() {
        User user = user("own@x.example");

        user.takeOverEmail(SocialProvider.GOOGLE, "G@gmail.com");
        user.takeOverEmail(SocialProvider.APPLE, "r@privaterelay.appleid.com");

        assertThat(user.getEmail()).isEqualTo("r@privaterelay.appleid.com");
        assertThat(user.getEmailSource()).isEqualTo(SocialProvider.APPLE);
        assertThat(user.getManualEmail()).isEqualTo("own@x.example");
    }

    @Test
    @DisplayName("a release clears the provider state")
    void should_clearProviderState_when_released() {
        User user = user("own@x.example");
        user.takeOverEmail(SocialProvider.GOOGLE, "g@gmail.com");

        user.releaseProviderEmail(null);

        assertThat(user.getEmail()).isNull();
        assertThat(user.isEmailVerified()).isFalse();
        assertThat(user.getEmailSource()).isNull();
        assertThat(user.getManualEmail()).isNull();
    }

    private static User withPendingResetCode(String email) {
        User user = user(email);
        user.setPasswordResetCodeHash("pending-code-hash");
        user.setPasswordResetCodeExpiresAt(java.time.Instant.parse("2026-12-23T10:00:00Z"));
        user.setPasswordResetAttempts((short) 2);
        org.springframework.test.util.ReflectionTestUtils.setField(user, "passwordResetFailedTotal", (short) 7);
        return user;
    }

    @Test
    @DisplayName("a different confirmed address voids the emailed code and keeps the lockout")
    void should_voidEmailedCodeAndKeepLockout_when_confirmedAddressDiffers() {
        User user = withPendingResetCode("old@x.example");

        user.confirmEmail("new@x.example");

        assertThat(user.getPasswordResetCodeHash()).isNull();
        assertThat(user.getPasswordResetCodeExpiresAt()).isNull();
        assertThat(user.getPasswordResetAttempts()).isZero();
        assertThat(user).extracting("passwordResetFailedTotal").hasToString("7");
    }

    @Test
    @DisplayName("the same confirmed address keeps the emailed code")
    void should_keepEmailedCode_when_confirmedAddressIsTheSame() {
        User user = withPendingResetCode("old@x.example");

        user.confirmEmail("OLD@x.example");

        assertThat(user.getPasswordResetCodeHash()).isEqualTo("pending-code-hash");
    }

    @Test
    @DisplayName("a release to another address voids the emailed code")
    void should_voidEmailedCode_when_releasedToAnotherAddress() {
        User user = withPendingResetCode("g@gmail.com");

        user.releaseProviderEmail("own@x.example");

        assertThat(user.getPasswordResetCodeHash()).isNull();
    }

    @Test
    @DisplayName("a release to the same address keeps the emailed code")
    void should_keepEmailedCode_when_releasedToTheSameAddress() {
        User user = withPendingResetCode("g@gmail.com");

        user.releaseProviderEmail("g@gmail.com");

        assertThat(user.getPasswordResetCodeHash()).isEqualTo("pending-code-hash");
    }
}
