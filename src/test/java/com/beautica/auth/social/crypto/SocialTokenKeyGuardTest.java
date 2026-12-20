package com.beautica.auth.social.crypto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("SocialTokenKeyGuard — the token key is required when Apple is configured or encrypted rows exist (B674 D10)")
class SocialTokenKeyGuardTest {

    @Test
    @DisplayName("team-id set without a key fails the boot, and the DB is not even asked")
    void should_failBoot_when_appleConfiguredWithoutKey() {
        assertThatThrownBy(() -> SocialTokenKeyGuard.assertKeyPresent(true, "", () -> {
            throw new AssertionError("no query needed");
        })).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("encrypted rows present without a key fails the boot")
    void should_failBoot_when_encryptedRowsExistWithoutKey() {
        assertThatThrownBy(() -> SocialTokenKeyGuard.assertKeyPresent(false, null, () -> true))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("neither Apple configured nor encrypted rows boots without a key")
    void should_boot_when_noAppleAndNoRows() {
        assertThatCode(() -> SocialTokenKeyGuard.assertKeyPresent(false, "", () -> false)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("with a key it boots and never queries the database")
    void should_boot_when_keyPresent() {
        assertThatCode(() -> SocialTokenKeyGuard.assertKeyPresent(true, "a-key", () -> {
            throw new AssertionError("no query needed");
        })).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("no stored token of another version boots, with or without a previous key")
    void should_boot_when_allRowsAreCurrentVersion() {
        assertThatCode(() -> SocialTokenKeyGuard.assertVersionsReadable(2, false, List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("rows of version current-1 with the previous key set boot")
    void should_boot_when_previousKeyCoversOlderRows() {
        assertThatCode(() -> SocialTokenKeyGuard.assertVersionsReadable(2, true, List.of(1)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("rows of version current-1 without the previous key fail the boot (rotation stranding)")
    void should_failBoot_when_previousKeyUnsetButOlderRowsExist() {
        assertThatThrownBy(() -> SocialTokenKeyGuard.assertVersionsReadable(2, false, List.of(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_SOCIAL_TOKEN_KEY_PREVIOUS");
    }

    @Test
    @DisplayName("rows of a version that is neither current nor current-1 fail the boot, previous key or not")
    void should_failBoot_when_rowVersionNotCoverable() {
        assertThatThrownBy(() -> SocialTokenKeyGuard.assertVersionsReadable(3, true, List.of(1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("[1]");
        assertThatThrownBy(() -> SocialTokenKeyGuard.assertVersionsReadable(1, true, List.of(2)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SocialTokenKeyGuard.assertVersionsReadable(2, true, List.of(1, 7)))
                .isInstanceOf(IllegalStateException.class);
    }
}
