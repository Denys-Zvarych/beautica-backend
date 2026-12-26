package com.beautica.auth.social.apple;

import com.beautica.auth.social.AuthReplayGuard;
import com.beautica.auth.social.ReplayGuardKind;
import com.beautica.auth.social.SocialTokenInvalidException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

/**
 * B674 (D1) — the server-issued, single-use Apple nonce. {@link #issue} hands the app a random raw nonce (32 bytes,
 * base64url) and remembers it for 10 min in {@code auth_replay_guard} (kind {@code APPLE_NONCE}; the guard stores the
 * SHA-256 of the raw value, never the raw one). The app gives Apple {@code sha256-hex(raw)} and posts the raw value
 * back: the token's {@code nonce} claim must equal {@link #expectedClaim} and {@link #consume} must succeed.
 */
@Service
public class AppleNonceService {

    static final Duration TTL = Duration.ofMinutes(10);
    private static final int RAW_BYTES = 32;

    /** The raw nonce for the app and when it stops being redeemable. */
    public record Issued(String nonce, Instant expiresAt) {
    }

    private final AuthReplayGuard replayGuard;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public AppleNonceService(AuthReplayGuard replayGuard, Clock clock) {
        this.replayGuard = replayGuard;
        this.clock = clock;
    }

    public Issued issue() {
        byte[] bytes = new byte[RAW_BYTES];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiresAt = clock.instant().plus(TTL);
        replayGuard.firstUse(ReplayGuardKind.APPLE_NONCE, raw, expiresAt);
        return new Issued(raw, expiresAt);
    }

    /**
     * The value the token's {@code nonce} claim must equal: lower-case hex SHA-256 of the raw nonce.
     *
     * @throws SocialTokenInvalidException when no raw nonce was sent
     */
    public String expectedClaim(String rawNonce) {
        if (rawNonce == null || rawNonce.isBlank()) {
            throw new SocialTokenInvalidException(SocialTokenInvalidException.Reason.NONCE_MISSING);
        }
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(rawNonce.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable — JVM is non-compliant", e);
        }
    }

    /** Redeems the nonce once; call only AFTER the token verified, so a bad token burns nothing. */
    public void consume(String rawNonce) {
        if (!replayGuard.consume(ReplayGuardKind.APPLE_NONCE, rawNonce)) {
            throw new SocialTokenInvalidException(SocialTokenInvalidException.Reason.NONCE_REPLAY);
        }
    }
}
