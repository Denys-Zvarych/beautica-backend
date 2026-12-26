package com.beautica.auth.social.crypto;

import com.beautica.auth.social.SocialProvider;
import com.beautica.config.SocialAuthProperties;
import com.beautica.notification.crypto.OutboxPayloadCipher;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

/**
 * B674 (D6, R-BS16) — at-rest cipher for provider refresh tokens (Apple). REUSE-FIRST: the AES-256-GCM routine is
 * {@link OutboxPayloadCipher}'s bound mode (the same one {@code GuestCancelTokenCipher} / {@code ClientNoteCipher} use);
 * this class only owns the binary layout and the key versioning:
 *
 * <pre>[1 byte key version][12-byte IV][ciphertext ‖ 16-byte tag]</pre>
 *
 * <p>The AAD binds a value to its owner: {@code provider|subject} for a ticket / identity row, {@code provider|client_id}
 * for the revocation queue ({@link #aad}). The current key is {@code app.auth.social.token-key} at version
 * {@code token-key-version}; during a rotation {@code token-key-previous} opens version − 1 (decrypt-only). Blank
 * {@code token-key} builds the bean unavailable (Apple is dark); {@code SocialTokenKeyGuard} refuses to boot when a key
 * is required. Neither a token nor a sealed value is ever put in a message.
 */
@Component
public class SocialTokenCipher {

    static final String KEY_PROPERTY = "app.auth.social.token-key";
    static final String PREVIOUS_KEY_PROPERTY = "app.auth.social.token-key-previous";
    private static final String OPEN_FAILED = "SocialTokenCipher open failed";

    private final int version;
    private final OutboxPayloadCipher current;
    private final OutboxPayloadCipher previous;

    public SocialTokenCipher(SocialAuthProperties properties) {
        String key = properties.tokenKey();
        String previousKey = properties.tokenKeyPrevious();
        this.version = properties.tokenKeyVersion();
        this.current = isBlank(key) ? null : OutboxPayloadCipher.withKey(key, KEY_PROPERTY, true);
        if (isBlank(previousKey)) {
            this.previous = null;
        } else {
            if (current == null || version < 2 || sameKey(key, previousKey)) {
                throw new IllegalStateException(PREVIOUS_KEY_PROPERTY + " needs " + KEY_PROPERTY
                        + " with token-key-version >= 2 and a different key — unset it once the rotation is finished");
            }
            this.previous = OutboxPayloadCipher.withKey(previousKey, PREVIOUS_KEY_PROPERTY, true);
        }
    }

    /** The AAD for a value: {@code provider|owner}, where owner is the subject or the client ID. */
    public static String aad(SocialProvider provider, String owner) {
        return provider.name() + "|" + owner;
    }

    /** {@code false} while no {@code token-key} is configured (Apple dark). */
    public boolean available() {
        return current != null;
    }

    /** @throws IllegalStateException no key configured, or the cipher failed; never names the plaintext */
    public byte[] seal(String plaintext, String aad) {
        if (current == null) {
            throw new IllegalStateException(KEY_PROPERTY + " is not configured");
        }
        byte[] body = Base64.getDecoder().decode(current.sealBound(plaintext, aadBytes(aad)));
        byte[] out = new byte[body.length + 1];
        out[0] = (byte) version;
        System.arraycopy(body, 0, out, 1, body.length);
        return out;
    }

    /**
     * @throws IllegalStateException on a wrong AAD, tampering, an unknown key version or a missing key — one message,
     *                               no oracle
     */
    public String open(byte[] sealed, String aad) {
        if (sealed == null || sealed.length < 2) {
            throw new IllegalStateException(OPEN_FAILED);
        }
        int sealedVersion = sealed[0] & 0xFF;
        OutboxPayloadCipher cipher = sealedVersion == version ? current
                : (sealedVersion == version - 1 ? previous : null);
        if (cipher == null) {
            throw new IllegalStateException(OPEN_FAILED + " — unknown key version");
        }
        String body = Base64.getEncoder().encodeToString(Arrays.copyOfRange(sealed, 1, sealed.length));
        try {
            return cipher.openBound(body, aadBytes(aad));
        } catch (IllegalStateException e) {
            throw new IllegalStateException(OPEN_FAILED);
        }
    }

    private static byte[] aadBytes(String aad) {
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean sameKey(String a, String b) {
        try {
            return MessageDigest.isEqual(Base64.getDecoder().decode(a), Base64.getDecoder().decode(b));
        } catch (IllegalArgumentException e) {
            return false; // the cipher that owns the value rejects it with its own message
        }
    }
}
