package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SocialProfile.toString prints the provider only (B672)")
class SocialProfileTest {

    @Test
    void should_printOnlyProvider_when_toStringCalled() {
        SocialProfile profile = new SocialProfile(SocialProvider.GOOGLE, "SUB-CANARY", "mail-canary@example.com", true,
                "GIVEN-CANARY", "FAMILY-CANARY", "FULL-CANARY", Instant.EPOCH, Instant.EPOCH);

        String text = profile.toString();

        assertThat(text).contains("GOOGLE")
                .doesNotContain("SUB-CANARY").doesNotContain("mail-canary").doesNotContain("CANARY");
    }

    @Test
    void should_printNoPii_when_ticketIdentityOrVerifiedTokenToString() {
        SocialProfile profile = new SocialProfile(SocialProvider.GOOGLE, "SUB-CANARY", "mail-canary@example.com", true,
                "GIVEN-CANARY", "FAMILY-CANARY", "FULL-CANARY", Instant.EPOCH, Instant.EPOCH);
        var identity = SocialTicketIdentity.of(profile);
        var token = new VerifiedIdToken("SUB-CANARY", Instant.EPOCH, Instant.EPOCH,
                java.util.Map.of("email", "mail-canary@example.com"));

        assertThat(identity.toString()).contains("GOOGLE").doesNotContain("CANARY").doesNotContain("mail-canary");
        assertThat(token.toString()).doesNotContain("CANARY").doesNotContain("mail-canary");
    }
}
