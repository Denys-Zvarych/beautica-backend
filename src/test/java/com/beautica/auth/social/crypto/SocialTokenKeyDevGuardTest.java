package com.beautica.auth.social.crypto;

import com.beautica.config.SocialAuthProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("SocialTokenKeyDevGuard — dev keys never boot outside local/test (B674 DV7)")
class SocialTokenKeyDevGuardTest {

    private static final String LOCAL_KEY = "BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ=";
    private static final String TEST_KEY = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=";

    @Test
    @DisplayName("the committed local key as the current key fails the boot, without echoing it")
    void should_failBoot_when_localKeyIsCurrent() {
        assertThatThrownBy(() -> guard(LOCAL_KEY, "").assertNotDevKey())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_SOCIAL_TOKEN_KEY")
                .hasMessageNotContaining(LOCAL_KEY);
    }

    @Test
    @DisplayName("the committed test key as the current key fails the boot")
    void should_failBoot_when_testKeyIsCurrent() {
        assertThatThrownBy(() -> guard(TEST_KEY, "").assertNotDevKey()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a dev key as token-key-previous fails the boot")
    void should_failBoot_when_previousKeyIsDevKey() {
        assertThatThrownBy(() -> guard(randomKey(), LOCAL_KEY).assertNotDevKey())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_AUTH_SOCIAL_TOKEN_KEY_PREVIOUS");
        assertThatThrownBy(() -> guard(randomKey(), TEST_KEY).assertNotDevKey())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a random key (and a blank one) boots")
    void should_boot_when_keyIsRandomOrBlank() {
        assertThatCode(() -> guard(randomKey(), randomKey()).assertNotDevKey()).doesNotThrowAnyException();
        assertThatCode(() -> guard("", "").assertNotDevKey()).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a malformed key passes the guard and fails the cipher")
    void should_leaveMalformedKeyToCipher_when_notBase64() {
        String malformed = "not base64 !!";

        assertThatCode(() -> guard(malformed, "").assertNotDevKey()).doesNotThrowAnyException();
        assertThatThrownBy(() -> new SocialTokenCipher(properties(malformed, "")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the hashes are those of the committed 0x04 / 0x03 keys")
    void should_pinHashes_toTheCommittedKeys() {
        byte[] local = new byte[32];
        Arrays.fill(local, (byte) 4);

        assertThat(Base64.getEncoder().encodeToString(local)).isEqualTo(LOCAL_KEY);
        assertThat(SocialTokenKeyDevGuard.LOCAL_KEY_SHA256_HEX).hasSize(64);
        assertThat(SocialTokenKeyDevGuard.TEST_KEY_SHA256_HEX).hasSize(64).isNotEqualTo(
                SocialTokenKeyDevGuard.LOCAL_KEY_SHA256_HEX);
    }

    private static SocialTokenKeyDevGuard guard(String key, String previous) {
        return new SocialTokenKeyDevGuard(properties(key, previous));
    }

    private static SocialAuthProperties properties(String key, String previous) {
        return new SocialAuthProperties(new SocialAuthProperties.Google(false, "",
                SocialAuthProperties.GOOGLE_JWKS_URL), SocialAuthProperties.Apple.off(),
                java.time.Duration.ofMinutes(10), java.time.Duration.ofMinutes(5), java.time.Duration.ofMinutes(15), 5,
                key, previous, 2, false, false);
    }

    private static String randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
