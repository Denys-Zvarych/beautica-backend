package com.beautica.clientnote.crypto;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Phase 622 (D6) — refuses to boot any non-{@code local}/{@code test} profile with the development
 * {@code CLIENT_NOTE_KEY} committed in {@code application-local.yml} ({@code GuestCancelTokenKeyDevGuard} pattern).
 * Only the SHA-256 of the decoded dev key lives here; no key value is ever logged.
 */
@Component
@Profile("!local & !test")
@RequiredArgsConstructor
public class ClientNoteKeyDevGuard {

    /** SHA-256 of the decoded bytes of the dev key in {@code application-local.yml}. */
    static final String DEV_KEY_SHA256_HEX = "c4e83c02c87068f3c4e3530beb0c36930648d067221b9152b384ed32a88e5135";

    private final ClientNoteCipherProperties properties;

    @PostConstruct
    void assertNotDevKey() {
        assertNotDevKey(properties.key());
    }

    /** Package-private so the rule is unit-testable without a Spring context. */
    static void assertNotDevKey(String b64Key) {
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(b64Key);
        } catch (IllegalArgumentException | NullPointerException e) {
            return; // ClientNoteCipher rejects a missing / malformed key with the specific message
        }
        if (DEV_KEY_SHA256_HEX.equals(sha256Hex(keyBytes))) {
            throw new IllegalStateException(
                    "CLIENT_NOTE_KEY is the development default and must not be used outside "
                            + "the local/test profiles. Generate a unique key: openssl rand -base64 32");
        }
    }

    private static String sha256Hex(byte[] input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable — JVM is non-compliant", e);
        }
    }
}
