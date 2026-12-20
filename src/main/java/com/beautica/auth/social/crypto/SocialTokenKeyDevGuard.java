package com.beautica.auth.social.crypto;

import com.beautica.config.SocialAuthProperties;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;

/**
 * B674 (DV7) — refuses to boot any non-{@code local}/{@code test} profile with a development
 * {@code APP_AUTH_SOCIAL_TOKEN_KEY} (the 0x04 key committed in {@code application-local.yml}, the 0x03 key in
 * {@code application-test.yml}) as either the current key or {@code token-key-previous} — the
 * {@code GuestCancelTokenKeyDevGuard} / {@code OutboxKeyDevGuard} pattern. Only the SHA-256 of each decoded dev key
 * lives here; no key value is ever logged. A malformed key is left to {@link SocialTokenCipher}.
 */
@Component
@Profile("!local & !test")
public class SocialTokenKeyDevGuard {

    /** SHA-256 of the decoded 32 x 0x04 bytes (application-local.yml). */
    static final String LOCAL_KEY_SHA256_HEX = "9f4fb68f3e1dac82202f9aa581ce0bbf1f765df0e9ac3c8c57e20f685abab8ed";

    /** SHA-256 of the decoded 32 x 0x03 bytes (application-test.yml). */
    static final String TEST_KEY_SHA256_HEX = "648aa5c579fb30f38af744d97d6ec840c7a91277a499a0d780f3e7314eca090b";

    private static final Set<String> DEV_KEY_HASHES = Set.of(LOCAL_KEY_SHA256_HEX, TEST_KEY_SHA256_HEX);

    private final SocialAuthProperties properties;

    public SocialTokenKeyDevGuard(SocialAuthProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    void assertNotDevKey() {
        assertNotDevKey(properties.tokenKey(), "APP_AUTH_SOCIAL_TOKEN_KEY");
        assertNotDevKey(properties.tokenKeyPrevious(), "APP_AUTH_SOCIAL_TOKEN_KEY_PREVIOUS");
    }

    /** {@code name} is the env var reported in the boot failure; never the key itself. Blank = unset = fine. */
    static void assertNotDevKey(String b64Key, String name) {
        if (b64Key == null || b64Key.isBlank()) {
            return;
        }
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(b64Key);
        } catch (IllegalArgumentException e) {
            return; // SocialTokenCipher rejects a malformed key with its own message
        }
        if (DEV_KEY_HASHES.contains(sha256Hex(keyBytes))) {
            throw new IllegalStateException(name + " is a development default and must not be used outside the "
                    + "local/test profiles. Generate a unique key: openssl rand -base64 32");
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
