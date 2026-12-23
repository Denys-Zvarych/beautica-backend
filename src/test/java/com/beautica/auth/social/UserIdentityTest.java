package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("UserIdentity — the email snapshot survives a token with no email claim (B687, D8)")
class UserIdentityTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");

    @Test
    @DisplayName("recordLogin(null) keeps the snapshot and stamps the login")
    void should_keepSnapshot_when_tokenHasNoEmail() {
        UserIdentity identity = UserIdentity.link(UUID.randomUUID(), SocialProvider.APPLE, "s", "a@b.c", true, false,
                NOW);

        identity.recordLogin(null, false, NOW.plusSeconds(10));

        assertThat(identity.getEmail()).isEqualTo("a@b.c");
        assertThat(identity.isEmailVerified()).isTrue();
        assertThat(identity.getLastLoginAt()).isEqualTo(NOW.plusSeconds(10));
    }

    @Test
    @DisplayName("a null email alone is not a snapshot change")
    void should_notNeedRecord_when_onlyEmailMissing() {
        UserIdentity identity = UserIdentity.link(UUID.randomUUID(), SocialProvider.APPLE, "s", "a@b.c", true, false,
                NOW);
        identity.recordLogin("a@b.c", true, NOW);

        assertThat(identity.needsLoginRecord(null, false, NOW.plusSeconds(60))).isFalse();
    }
}
