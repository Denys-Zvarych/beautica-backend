package com.beautica.clientnote.crypto;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Phase 622 (SUP-78) — the dedicated AES-256 key that seals client-note text at rest ({@code client_notes.text_sealed}),
 * bound from {@code app.client-note.key} ({@code CLIENT_NOTE_KEY}). Separate from {@code OUTBOX_PAYLOAD_KEY} and
 * {@code GUEST_CANCEL_TOKEN_KEY} (boot fails when it equals either, {@link ClientNoteKeyGuard}). Length is validated
 * when {@link ClientNoteCipher} is built (boot fails fast); Bean Validation here only requires the value.
 *
 * <p>Key loss makes every note text unreadable; there is no rotation in this phase (the {@code v1:} prefix leaves room).
 */
@ConfigurationProperties(prefix = "app.client-note")
@Validated
public record ClientNoteCipherProperties(

        @NotBlank(message = "app.client-note.key must be provided (Base64-encoded 32-byte key)")
        String key
) {

    /** Never print the key (actuator configprops, debug logs, heap dumps). */
    @Override
    public String toString() {
        return "ClientNoteCipherProperties{key=[REDACTED]}";
    }
}
