package com.beautica.auth.social.crypto;

import com.beautica.auth.social.SocialProvider;
import com.beautica.config.SocialAuthProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("SocialTokenCipher — AES-GCM layout, AAD binding and key rotation (B674 D6)")
class SocialTokenCipherTest {

    private static final String KEY_1 = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String KEY_2 = Base64.getEncoder().encodeToString(filled(7));
    private static final String TOKEN = "r.refresh-token-value";
    private static final String AAD = SocialTokenCipher.aad(SocialProvider.APPLE, "001234.sub");

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private static SocialTokenCipher cipher(String key, String previous, int version) {
        return new SocialTokenCipher(new SocialAuthProperties(new SocialAuthProperties.Google(false, "",
                SocialAuthProperties.GOOGLE_JWKS_URL), SocialAuthProperties.Apple.off(),
                java.time.Duration.ofMinutes(10), java.time.Duration.ofMinutes(5), java.time.Duration.ofMinutes(15), 5,
                key, previous, version, false, false));
    }

    @Test
    @DisplayName("seal then open returns the plaintext, and the sealed bytes are not the plaintext")
    void should_roundTrip_when_sameAad() {
        SocialTokenCipher cipher = cipher(KEY_1, "", 1);

        byte[] sealed = cipher.seal(TOKEN, AAD);

        assertThat(cipher.open(sealed, AAD)).isEqualTo(TOKEN);
        assertThat(new String(sealed, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(TOKEN);
    }

    @Test
    @DisplayName("layout: 1 version byte, a 12-byte IV, then ciphertext and a 16-byte tag; fresh IV per call")
    void should_useVersionIvCiphertextLayout() {
        SocialTokenCipher cipher = cipher(KEY_1, "", 3);

        byte[] first = cipher.seal(TOKEN, AAD);
        byte[] second = cipher.seal(TOKEN, AAD);

        assertThat(first[0]).isEqualTo((byte) 3);
        assertThat(first).hasSize(1 + 12 + TOKEN.length() + 16);
        assertThat(Arrays.copyOfRange(first, 1, 13)).isNotEqualTo(Arrays.copyOfRange(second, 1, 13));
    }

    @Test
    @DisplayName("a different AAD (another owner) does not open")
    void should_fail_when_wrongAad() {
        SocialTokenCipher cipher = cipher(KEY_1, "", 1);
        byte[] sealed = cipher.seal(TOKEN, AAD);

        assertThatThrownBy(() -> cipher.open(sealed, SocialTokenCipher.aad(SocialProvider.APPLE, "other.sub")))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(TOKEN);
    }

    @Test
    @DisplayName("a flipped tag byte does not open")
    void should_fail_when_tagTampered() {
        SocialTokenCipher cipher = cipher(KEY_1, "", 1);
        byte[] sealed = cipher.seal(TOKEN, AAD);
        sealed[sealed.length - 1] ^= 0x01;

        assertThatThrownBy(() -> cipher.open(sealed, AAD)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("after a rotation (key 2, version 2, previous = key 1) a version-1 value still opens; new values are version 2")
    void should_openWithPreviousKey_when_rotated() {
        byte[] oldValue = cipher(KEY_1, "", 1).seal(TOKEN, AAD);
        SocialTokenCipher rotated = cipher(KEY_2, KEY_1, 2);

        assertThat(rotated.open(oldValue, AAD)).isEqualTo(TOKEN);
        assertThat(rotated.seal(TOKEN, AAD)[0]).isEqualTo((byte) 2);
    }

    @Test
    @DisplayName("an unknown key version does not open")
    void should_fail_when_unknownVersion() {
        byte[] sealed = cipher(KEY_1, "", 1).seal(TOKEN, AAD);
        sealed[0] = 9;

        assertThatThrownBy(() -> cipher(KEY_1, "", 1).open(sealed, AAD)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("without a key the bean builds but is unavailable and refuses to seal")
    void should_beUnavailable_when_noKey() {
        SocialTokenCipher cipher = cipher("", "", 1);

        assertThat(cipher.available()).isFalse();
        assertThatThrownBy(() -> cipher.seal(TOKEN, AAD)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a previous key with version 1, or equal to the current key, fails the boot")
    void should_failBoot_when_previousKeyInvalid() {
        assertThatThrownBy(() -> cipher(KEY_2, KEY_1, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher(KEY_1, KEY_1, 2)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a key that is not 32 bytes fails the boot")
    void should_failBoot_when_keyWrongLength() {
        assertThatThrownBy(() -> cipher(Base64.getEncoder().encodeToString(new byte[16]), "", 1))
                .isInstanceOf(IllegalStateException.class);
    }
}
