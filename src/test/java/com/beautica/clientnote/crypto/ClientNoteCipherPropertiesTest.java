package com.beautica.clientnote.crypto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ClientNoteCipher + key guards — phase 622 (D6, SUP-78): every CLIENT_NOTE_KEY boot guard")
class ClientNoteCipherPropertiesTest {

    /** The deliberately public local-dev key committed in application-local.yml (never a staging/prod key). */
    private static final String DEV_KEY = "mU2pmJf2mhjyZSgpOTW2MEcYUJfePaOwwwP8p2YsTM4=";
    /** Base64 of 32 0x02 bytes — the test profile's key. */
    private static final String KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=";
    private static final String OTHER_KEY = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=";
    private static final String OUTBOX_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
    private static final String GUEST_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
    private static final String PLAINTEXT = "Алергія на латекс, не фарбувати брови";

    private static ClientNoteCipher cipher(String key) {
        return new ClientNoteCipher(new ClientNoteCipherProperties(key));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("boot fails when the key is missing or blank, naming the property and never a key")
    void should_failBoot_when_keyMissing(String key) {
        assertThatThrownBy(() -> cipher(key))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.client-note.key must be provided");
    }

    @Test
    @DisplayName("boot fails when the key is not valid Base64, without echoing it")
    void should_failBoot_when_keyNotBase64() {
        String malformed = "not*base64*key-with-secret-looking-bytes";

        assertThatThrownBy(() -> cipher(malformed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be valid Base64")
                .hasMessageNotContaining(malformed);
    }

    @Test
    @DisplayName("boot fails when the key does not decode to exactly 32 bytes (AES-256)")
    void should_failBoot_when_keyNot32Bytes() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        String longKey = Base64.getEncoder().encodeToString(new byte[33]);

        assertThatThrownBy(() -> cipher(shortKey)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly 32 bytes").hasMessageNotContaining(shortKey);
        assertThatThrownBy(() -> cipher(longKey)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exactly 32 bytes");
    }

    @Test
    @DisplayName("Bean Validation requires the key property at binding time")
    void should_rejectBlankKey_when_propertiesValidated() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        assertThat(validator.validate(new ClientNoteCipherProperties(" "))).hasSize(1);
        assertThat(validator.validate(new ClientNoteCipherProperties(KEY))).isEmpty();
    }

    @Test
    @DisplayName("the properties toString never prints the key")
    void should_redactKey_when_propertiesPrinted() {
        assertThat(new ClientNoteCipherProperties(KEY).toString()).doesNotContain(KEY).contains("REDACTED");
    }

    @Test
    @DisplayName("the committed local dev key is refused outside local/test (dev guard), any other key passes")
    void should_refuseDevKey_when_notLocalOrTest() {
        assertThatThrownBy(() -> ClientNoteKeyDevGuard.assertNotDevKey(DEV_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CLIENT_NOTE_KEY is the development default")
                .hasMessageNotContaining(DEV_KEY);

        assertThatCode(() -> ClientNoteKeyDevGuard.assertNotDevKey(KEY)).doesNotThrowAnyException();
        assertThatCode(() -> ClientNoteKeyDevGuard.assertNotDevKey("not*base64")).doesNotThrowAnyException();
        assertThatCode(() -> ClientNoteKeyDevGuard.assertNotDevKey(null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the dev key itself is a valid cipher key, so local and test boot with it")
    void should_boot_when_devKeyUsedLocally() {
        assertThatCode(() -> cipher(DEV_KEY)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("boot fails when the key equals OUTBOX_PAYLOAD_KEY or GUEST_CANCEL_TOKEN_KEY, without printing either")
    void should_failBoot_when_keyEqualsAnotherKey() {
        assertThatThrownBy(() -> ClientNoteKeyGuard.assertIndependent(OUTBOX_KEY, OUTBOX_KEY, GUEST_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CLIENT_NOTE_KEY must not equal OUTBOX_PAYLOAD_KEY")
                .hasMessageNotContaining(OUTBOX_KEY);
        assertThatThrownBy(() -> ClientNoteKeyGuard.assertIndependent(GUEST_KEY, OUTBOX_KEY, GUEST_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CLIENT_NOTE_KEY must not equal GUEST_CANCEL_TOKEN_KEY");
    }

    @Test
    @DisplayName("the independence comparison is on DECODED bytes: an unpadded spelling of the same key is caught")
    void should_failBoot_when_sameKeyBytesSpelledDifferently() {
        String unpadded = OUTBOX_KEY.substring(0, OUTBOX_KEY.length() - 1);

        assertThatThrownBy(() -> ClientNoteKeyGuard.assertIndependent(unpadded, OUTBOX_KEY, GUEST_KEY))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("distinct keys boot; a missing or malformed other key is left to its own cipher")
    void should_pass_when_keysDiffer() {
        assertThatCode(() -> ClientNoteKeyGuard.assertIndependent(KEY, OUTBOX_KEY, GUEST_KEY))
                .doesNotThrowAnyException();
        assertThatCode(() -> ClientNoteKeyGuard.assertIndependent(KEY, null, " ")).doesNotThrowAnyException();
        assertThatCode(() -> ClientNoteKeyGuard.assertIndependent(KEY, "not*base64", GUEST_KEY))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("seal produces v1:<base64> that never contains the plaintext, and open returns it")
    void should_roundTrip_when_sealedForTheSameNote() {
        UUID noteId = UUID.randomUUID();
        ClientNoteCipher cipher = cipher(KEY);

        String sealed = cipher.seal(noteId, PLAINTEXT);

        assertThat(sealed).startsWith("v1:").doesNotContain(PLAINTEXT);
        assertThat(cipher.open(noteId, sealed)).isEqualTo(PLAINTEXT);
    }

    @Test
    @DisplayName("sealing the same text twice yields different values (fresh IV)")
    void should_differ_when_sameTextSealedTwice() {
        UUID noteId = UUID.randomUUID();
        ClientNoteCipher cipher = cipher(KEY);

        assertThat(cipher.seal(noteId, PLAINTEXT)).isNotEqualTo(cipher.seal(noteId, PLAINTEXT));
    }

    @Test
    @DisplayName("a sealed value moved onto another note does not open (row-bound AAD), and the message leaks nothing")
    void should_failLoudly_when_valueMovedToAnotherNote() {
        ClientNoteCipher cipher = cipher(KEY);
        String sealed = cipher.seal(UUID.randomUUID(), PLAINTEXT);

        assertThatThrownBy(() -> cipher.open(UUID.randomUUID(), sealed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(PLAINTEXT)
                .hasMessageNotContaining(sealed);
    }

    @Test
    @DisplayName("a wrong key, a tampered body and an unknown version prefix all fail loudly, never silently")
    void should_failLoudly_when_wrongKeyTamperedOrUnknownVersion() {
        UUID noteId = UUID.randomUUID();
        String sealed = cipher(KEY).seal(noteId, PLAINTEXT);
        char last = sealed.charAt(sealed.length() - 5);
        String tampered = sealed.substring(0, sealed.length() - 5) + (last == 'A' ? 'B' : 'A')
                + sealed.substring(sealed.length() - 4);

        assertThatThrownBy(() -> cipher(OTHER_KEY).open(noteId, sealed)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher(KEY).open(noteId, tampered)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> cipher(KEY).open(noteId, "v2:" + sealed.substring(3)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("unrecognised version prefix");
        assertThatThrownBy(() -> cipher(KEY).open(noteId, null)).isInstanceOf(IllegalStateException.class);
    }
}
