package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ProviderEmailAuthority — which provider emails qualify (B689 D1)")
class ProviderEmailAuthorityTest {

    private static UserIdentity identity(SocialProvider provider, String email, boolean verified) {
        return UserIdentity.link(UUID.randomUUID(), provider, "sub", email, verified, false, Instant.EPOCH);
    }

    @ParameterizedTest
    @DisplayName("a verified Gmail address from Google qualifies")
    @ValueSource(strings = {"a@gmail.com", "A@GMAIL.COM", " a@gmail.com "})
    void should_adopt_when_googleGmailVerified(String email) {
        assertThat(ProviderEmailAuthority.isAdoptable(identity(SocialProvider.GOOGLE, email, true))).isTrue();
    }

    @ParameterizedTest
    @DisplayName("a Google address outside gmail.com does not qualify")
    @NullSource
    @ValueSource(strings = {"", "  ", "a@evilgmail.com", "a@sub.gmail.com", "a@gmail.com.evil.example",
            "a@googlemail.com", "a@salon.ua", "@gmail.com", "x@privaterelay.appleid.com"})
    void should_refuse_when_googleEmailNotGmail(String email) {
        assertThat(ProviderEmailAuthority.isAdoptable(identity(SocialProvider.GOOGLE, email, true))).isFalse();
    }

    @ParameterizedTest
    @DisplayName("a verified Apple relay address qualifies")
    @ValueSource(strings = {"x@privaterelay.appleid.com", "X@PrivateRelay.AppleID.com"})
    void should_adopt_when_appleRelayVerified(String email) {
        assertThat(ProviderEmailAuthority.isAdoptable(identity(SocialProvider.APPLE, email, true))).isTrue();
    }

    @ParameterizedTest
    @DisplayName("an Apple ID's real address does not qualify")
    @ValueSource(strings = {"a@icloud.com", "a@me.com", "a@gmail.com", "x@privaterelay.appleid.com.evil.example"})
    void should_refuse_when_appleRealAddress(String email) {
        assertThat(ProviderEmailAuthority.isAdoptable(identity(SocialProvider.APPLE, email, true))).isFalse();
    }

    @ParameterizedTest
    @DisplayName("an unverified address does not qualify")
    @ValueSource(strings = {"GOOGLE:a@gmail.com", "APPLE:x@privaterelay.appleid.com"})
    void should_refuse_when_unverified(String pair) {
        String[] parts = pair.split(":");

        assertThat(ProviderEmailAuthority.isAdoptable(
                identity(SocialProvider.valueOf(parts[0]), parts[1], false))).isFalse();
    }

    @ParameterizedTest
    @DisplayName("a relay with forwarding switched off does not qualify")
    @ValueSource(booleans = {true})
    void should_refuse_when_appleRelayDisabled(boolean disabled) {
        UserIdentity identity = identity(SocialProvider.APPLE, "x@privaterelay.appleid.com", true);
        identity.setEmailRelayDisabled(disabled, Instant.EPOCH);

        assertThat(ProviderEmailAuthority.isAdoptable(identity)).isFalse();
    }
}
