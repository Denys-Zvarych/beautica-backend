package com.beautica.clientnote.crypto;

import com.beautica.notification.crypto.OutboxPayloadCipher;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Phase 622 (D6, SUP-78) — seals the client-note text at rest: {@link OutboxPayloadCipher}'s AES-256-GCM (fresh IV per
 * call, 128-bit tag) over the dedicated {@code app.client-note.key}, with the owning note id as AES-GCM associated
 * data so a sealed value copied onto ANOTHER note does not open. Stored form {@code v1:<base64(IV ‖ ciphertext ‖ tag)>}
 * (the {@code v1:} prefix leaves room for a rotation). A bad key (missing, not Base64, not 32 bytes) fails boot — the
 * B435 guards live in {@link OutboxPayloadCipher#withKey}.
 *
 * <p>Neither the plaintext nor the sealed value is ever logged; exceptions never carry either.
 */
@Component
public class ClientNoteCipher {

    static final String KEY_PROPERTY = "app.client-note.key";

    private static final String VERSION_PREFIX = "v1:";
    private static final String OPEN_FAILED = "ClientNoteCipher open failed";
    private static final String AAD_TABLE = "client_notes:";

    private final OutboxPayloadCipher cipher;

    public ClientNoteCipher(ClientNoteCipherProperties properties) {
        String key = properties == null ? null : properties.key();
        this.cipher = OutboxPayloadCipher.withKey(key, KEY_PROPERTY, true);
    }

    /** Seals {@code text} bound to {@code noteId}; sealing the same text twice yields different values. */
    public String seal(UUID noteId, String text) {
        return VERSION_PREFIX + cipher.sealBound(text, associatedData(noteId));
    }

    /**
     * Opens a value produced by {@link #seal} for the SAME note.
     *
     * @throws IllegalStateException on a wrong key, tampering, a value moved from another note or an unknown version;
     *                               the message never names the text or the sealed value
     */
    public String open(UUID noteId, String sealed) {
        if (sealed == null || !sealed.startsWith(VERSION_PREFIX)) {
            throw new IllegalStateException(OPEN_FAILED + " — unrecognised version prefix");
        }
        return cipher.openBound(sealed.substring(VERSION_PREFIX.length()), associatedData(noteId));
    }

    private static byte[] associatedData(UUID noteId) {
        if (noteId == null) {
            throw new IllegalStateException("the owning note id must be given");
        }
        return (AAD_TABLE + noteId).getBytes(StandardCharsets.UTF_8);
    }
}
