package com.beautica.auth.social;

import com.beautica.common.security.jwks.JwksUnavailableException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Header;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.Locator;
import io.jsonwebtoken.ProtectedHeader;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import com.beautica.common.security.jwks.JwksKeyCache;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * B671 (D7, D9) — the one hardened OIDC ID-token verifier (Google now, Apple in B674).
 *
 * <ul>
 *   <li>JWS only ({@code parseSignedClaims}): unsigned and JWE tokens are rejected;</li>
 *   <li>algorithm pinned to RS256; {@code jku}, {@code x5u} and {@code jwk} headers are never read — keys come only
 *       from {@link OidcSpec#keys()};</li>
 *   <li>required: {@code iss}, {@code aud}, {@code sub}, {@code exp}, {@code iat}; {@code aud} is one string equal to
 *       the audience, or an array of exactly that one value; {@code azp} is ignored;</li>
 *   <li>time from {@link OidcSpec#clock()}: ±60 s skew on {@code exp}, {@code nbf}, {@code iat}; {@code iat} not older
 *       than {@link OidcSpec#maxAge()}; optional exact {@code nonce}.</li>
 * </ul>
 *
 * <p>Every failure is a {@link SocialTokenInvalidException} (no cause text), except an unreachable JWKS →
 * {@link SocialProviderUnavailableException}. Nothing from the token is logged.
 */
@Component
public class OidcIdTokenVerifier {

    static final long CLOCK_SKEW_SECONDS = 60;
    static final int MAX_TOKEN_CHARS = 8 * 1024;
    private static final String ALGORITHM = "RS256";

    public VerifiedIdToken verify(String jwt, OidcSpec spec) {
        if (jwt == null || jwt.isBlank() || jwt.length() > MAX_TOKEN_CHARS) {
            throw new SocialTokenInvalidException();
        }
        Claims claims = parse(jwt, spec);
        Instant now = spec.clock().instant();
        requireIssuer(claims, spec);
        requireAudience(claims, spec.audience());
        String subject = spec.subjectRequired() ? requireSubject(claims) : claims.getSubject();
        Instant issuedAt = requireFreshIssuedAt(claims, now, spec.maxAge());
        Instant expiresAt = requireExpiry(claims);
        requireNonce(claims, spec.expectedNonce());
        return new VerifiedIdToken(subject, issuedAt, expiresAt, nonNullClaims(claims));
    }

    /** Built once per {@link OidcSpec}: RS256 pinned, key from the spec's JWKS, time from the spec's clock. */
    static JwtParser newParser(JwksKeyCache keys, Clock clock) {
        return Jwts.parser()
                .keyLocator(new PinnedKeyLocator(keys))
                .clock(() -> Date.from(clock.instant()))
                .clockSkewSeconds(CLOCK_SKEW_SECONDS)
                .build();
    }

    private Claims parse(String jwt, OidcSpec spec) {
        try {
            return spec.parser().parseSignedClaims(jwt).getPayload();
        } catch (JwksUnavailableException e) {
            throw new SocialProviderUnavailableException();
        } catch (JwtException | IllegalArgumentException e) {
            throw new SocialTokenInvalidException();
        }
    }

    private static Map<String, Object> nonNullClaims(Claims claims) {
        Map<String, Object> copy = new HashMap<>();
        claims.forEach((k, v) -> {
            if (v != null) {
                copy.put(k, v);
            }
        });
        return copy;
    }

    private static void requireIssuer(Claims claims, OidcSpec spec) {
        if (!(claims.get("iss") instanceof String iss) || !spec.issuers().contains(iss)) {
            throw new SocialTokenInvalidException();
        }
    }

    private static void requireAudience(Claims claims, String expected) {
        if (expected == null || expected.isEmpty()) {
            throw new SocialTokenInvalidException();
        }
        Object aud = claims.get("aud");
        boolean ok = switch (aud) {
            case String s -> s.equals(expected);
            case Collection<?> c -> c.size() == 1 && expected.equals(c.iterator().next());
            case null, default -> false;
        };
        if (!ok) {
            throw new SocialTokenInvalidException();
        }
    }

    private static String requireSubject(Claims claims) {
        if (!(claims.get("sub") instanceof String sub) || sub.isBlank()) {
            throw new SocialTokenInvalidException();
        }
        return sub;
    }

    private static Instant requireExpiry(Claims claims) {
        Date exp = claims.getExpiration();
        if (exp == null) {
            throw new SocialTokenInvalidException();
        }
        return exp.toInstant();
    }

    private static Instant requireFreshIssuedAt(Claims claims, Instant now, Duration maxAge) {
        Date iat = claims.getIssuedAt();
        if (iat == null) {
            throw new SocialTokenInvalidException();
        }
        Instant issuedAt = iat.toInstant();
        boolean tooOld = issuedAt.isBefore(now.minus(maxAge));
        boolean inFuture = issuedAt.isAfter(now.plusSeconds(CLOCK_SKEW_SECONDS));
        if (tooOld || inFuture) {
            throw new SocialTokenInvalidException();
        }
        return issuedAt;
    }

    private static void requireNonce(Claims claims, String expectedNonce) {
        if (expectedNonce == null) {
            return;
        }
        if (!(claims.get("nonce") instanceof String nonce)
                || !MessageDigest.isEqual(nonce.getBytes(StandardCharsets.UTF_8),
                expectedNonce.getBytes(StandardCharsets.UTF_8))) {
            throw new SocialTokenInvalidException();
        }
    }

    /** Pins RS256 and resolves the key from the spec's JWKS by {@code kid}; reads no other header. */
    private record PinnedKeyLocator(JwksKeyCache keys) implements Locator<Key> {

        @Override
        public Key locate(Header header) {
            if (!(header instanceof JwsHeader jws) || !ALGORITHM.equals(jws.getAlgorithm())) {
                throw new SocialTokenInvalidException();
            }
            String kid = ((ProtectedHeader) jws).getKeyId();
            return keys.keyFor(kid).orElseThrow(SocialTokenInvalidException::new);
        }
    }
}
