package com.beautica.clientnote.crypto;

import com.beautica.booking.crypto.GuestCancelTokenCipherProperties;
import com.beautica.notification.crypto.OutboxCipherProperties;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.util.Base64;

/**
 * Phase 622 — refuses to boot (every profile) when {@code CLIENT_NOTE_KEY} is the same key as
 * {@code OUTBOX_PAYLOAD_KEY} or {@code GUEST_CANCEL_TOKEN_KEY}: one leaking or being rotated must never expose or break
 * another's data. Compares the DECODED bytes in constant time; a value that does not decode is skipped here (the cipher
 * that owns it rejects it with its own message). No key value is ever logged or put in a message.
 */
@Component
@RequiredArgsConstructor
public class ClientNoteKeyGuard {

    private final ClientNoteCipherProperties noteKeys;
    private final OutboxCipherProperties outboxKeys;
    private final GuestCancelTokenCipherProperties guestKeys;

    @PostConstruct
    void assertIndependentOfOtherKeys() {
        assertIndependent(noteKeys.key(), outboxKeys.payloadKey(), guestKeys.key());
    }

    /** Package-private so the rule is unit-testable without a Spring context. */
    static void assertIndependent(String noteKey, String outboxKey, String guestKey) {
        byte[] note = decodeOrNull(noteKey);
        if (note == null) {
            return;
        }
        if (same(note, outboxKey)) {
            throw new IllegalStateException(
                    "CLIENT_NOTE_KEY must not equal OUTBOX_PAYLOAD_KEY — generate a dedicated key: "
                            + "openssl rand -base64 32");
        }
        if (same(note, guestKey)) {
            throw new IllegalStateException(
                    "CLIENT_NOTE_KEY must not equal GUEST_CANCEL_TOKEN_KEY — generate a dedicated key: "
                            + "openssl rand -base64 32");
        }
    }

    private static boolean same(byte[] key, String otherB64) {
        byte[] other = decodeOrNull(otherB64);
        return other != null && MessageDigest.isEqual(key, other);
    }

    private static byte[] decodeOrNull(String b64Key) {
        if (b64Key == null || b64Key.isBlank()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(b64Key);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
