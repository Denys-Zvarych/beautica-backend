package com.beautica.auth.social;

import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.common.security.jwks.JwksUnavailableException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jws;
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
 *   <li>required: {@code iss}, {@code aud}, {@code sub}, {@code exp} (B674 notifications excepted), {@code iat}; {@code aud} is one string equal to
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
            throw new SocialTokenInvalidException(Reason.MALFORMED);
        }
        Jws<Claims> jws = parse(jwt, spec);
        Claims claims = jws.getPayload();
        Instant now = spec.clock().instant();
        requireIssuer(claims, spec);
        requireAudience(claims, spec.audience());
        String subject = spec.subjectRequired() ? requireSubject(claims) : claims.getSubject();
        Instant issuedAt = requireFreshIssuedAt(claims, now, spec.maxAge());
        Instant expiresAt = expiry(claims, spec.expRequired());
        requireNonce(claims, spec.expectedNonce());
        return new VerifiedIdToken(subject, issuedAt, expiresAt, nonNullClaims(claims), jws.getDigest());
    }

    /** Built once per {@link OidcSpec}: RS256 pinned, key from the spec's JWKS, time from the spec's clock. */
    static JwtParser newParser(JwksKeyCache keys, Clock clock) {
        return Jwts.parser()
                .keyLocator(new PinnedKeyLocator(keys))
                .clock(() -> Date.from(clock.instant()))
                .clockSkewSeconds(CLOCK_SKEW_SECONDS)
                .build();
    }

    private Jws<Claims> parse(String jwt, OidcSpec spec) {
        try {
            return spec.parser().parseSignedClaims(jwt);
        } catch (JwksUnavailableException e) {
            throw new SocialProviderUnavailableException();
        } catch (ExpiredJwtException e) {
            throw new SocialTokenInvalidException(Reason.EXPIRED);
        } catch (io.jsonwebtoken.security.SecurityException e) {
            throw new SocialTokenInvalidException(Reason.SIGNATURE);
        } catch (JwtException | IllegalArgumentException e) {
            throw new SocialTokenInvalidException(Reason.MALFORMED);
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
            throw new SocialTokenInvalidException(Reason.ISS);
        }
    }

    private static void requireAudience(Claims claims, String expected) {
        if (expected == null || expected.isEmpty()) {
            throw new SocialTokenInvalidException(Reason.AUD);
        }
        Object aud = claims.get("aud");
        boolean ok = switch (aud) {
            case String s -> s.equals(expected);
            case Collection<?> c -> c.size() == 1 && expected.equals(c.iterator().next());
            case null, default -> false;
        };
        if (!ok) {
            throw new SocialTokenInvalidException(Reason.AUD);
        }
    }

    private static String requireSubject(Claims claims) {
        if (!(claims.get("sub") instanceof String sub) || sub.isBlank()) {
            throw new SocialTokenInvalidException(Reason.CLAIM_MISSING);
        }
        return sub;
    }

    /** A present {@code exp} is always enforced by the parser; an absent one is refused unless the spec allows it. */
    private static Instant expiry(Claims claims, boolean required) {
        Date exp = claims.getExpiration();
        if (exp == null) {
            if (required) {
                throw new SocialTokenInvalidException(Reason.CLAIM_MISSING);
            }
            return null;
        }
        return exp.toInstant();
    }

    private static Instant requireFreshIssuedAt(Claims claims, Instant now, Duration maxAge) {
        Date iat = claims.getIssuedAt();
        if (iat == null) {
            throw new SocialTokenInvalidException(Reason.CLAIM_MISSING);
        }
        Instant issuedAt = iat.toInstant();
        if (issuedAt.isBefore(now.minus(maxAge))) {
            throw new SocialTokenInvalidException(Reason.IAT_STALE);
        }
        if (issuedAt.isAfter(now.plusSeconds(CLOCK_SKEW_SECONDS))) {
            throw new SocialTokenInvalidException(Reason.IAT_FUTURE);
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
            throw new SocialTokenInvalidException(Reason.NONCE_MISMATCH);
        }
    }

    /** Pins RS256 and resolves the key from the spec's JWKS by {@code kid}; reads no other header. */
    private record PinnedKeyLocator(JwksKeyCache keys) implements Locator<Key> {

        @Override
        public Key locate(Header header) {
            if (!(header instanceof JwsHeader jws) || !ALGORITHM.equals(jws.getAlgorithm())) {
                throw new SocialTokenInvalidException(Reason.ALG);
            }
            String kid = ((ProtectedHeader) jws).getKeyId();
            return keys.keyFor(kid)
                    .orElseThrow(() -> new SocialTokenInvalidException(Reason.KID_UNKNOWN));
        }
    }
}
