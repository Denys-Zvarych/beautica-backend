package com.beautica.auth;

import com.beautica.config.JwtConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Component
public class JwtTokenProvider {

    private static final String CLAIM_EMAIL = "email";
    private static final String CLAIM_ROLE = "role";
    private static final String CLAIM_TYPE = "type";
    private static final String TYPE_ACCESS = "access";
    private static final String TYPE_REFRESH = "refresh";

    private final SecretKey signingKey;
    private final JwtParser jwtParser;
    private final long accessTokenExpirationMs;
    private final long refreshTokenExpirationMs;
    private final Clock clock;

    public JwtTokenProvider(JwtConfig jwtConfig, Clock clock) {
        this.signingKey = Keys.hmacShaKeyFor(jwtConfig.secret().getBytes(StandardCharsets.UTF_8));
        this.clock = clock;
        // Drive JJWT's expiry/not-before checks off the same injected Clock as minting, so
        // expiry is deterministic under a pinned test Clock (the parser otherwise reads the
        // system wall clock, which would never match a Clock.fixed() in tests — §G). The
        // io.jsonwebtoken.Clock lambda is re-read on every parse, so production behaviour is
        // unchanged: ClockConfig.systemClock() is Clock.system(UTC).
        this.jwtParser = Jwts.parser()
                .verifyWith(signingKey)
                .clock(() -> Date.from(clock.instant()))
                .build();
        this.accessTokenExpirationMs = jwtConfig.accessTokenExpiration();
        this.refreshTokenExpirationMs = jwtConfig.refreshTokenExpiration();
    }

    public String generateAccessToken(UUID userId, String email, Role role) {
        return generateAccessToken(userId, email, role, clock.instant());
    }

    /**
     * Same token with an explicit {@code iat} (I5): the unlink issues the caller's fresh pair with the stamp rounded up
     * to a whole second, so the {@code tokens_valid_after} comparison accepts it. {@code exp} = {@code issuedAt} + TTL.
     */
    public String generateAccessToken(UUID userId, String email, Role role, Instant issuedAt) {
        var now = Date.from(issuedAt);
        var expiry = new Date(now.getTime() + accessTokenExpirationMs);

        return Jwts.builder()
                .subject(userId.toString())
                .id(UUID.randomUUID().toString())
                .claim(CLAIM_EMAIL, email)
                .claim(CLAIM_ROLE, role.name())
                .claim(CLAIM_TYPE, TYPE_ACCESS)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    public String generateRefreshToken(UUID userId) {
        var now = Date.from(clock.instant());
        var expiry = new Date(now.getTime() + refreshTokenExpirationMs);

        return Jwts.builder()
                .subject(userId.toString())
                .id(UUID.randomUUID().toString())
                .claim(CLAIM_TYPE, TYPE_REFRESH)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    // Each String-overload calls parseAllClaims internally. When multiple claims are
    // needed from the same token, prefer the Claims-overload variants (parseAllClaims
    // once, then pass the Claims object) to avoid parsing the token multiple times.

    public boolean isAccessToken(Claims claims) {
        return TYPE_ACCESS.equals(claims.get(CLAIM_TYPE, String.class));
    }

    public boolean isAccessToken(String token) {
        return isAccessToken(parseAllClaims(token));
    }

    public UUID getUserIdFromToken(Claims claims) {
        String subject = claims.getSubject();
        if (subject == null) {
            throw new MalformedJwtException("Missing subject claim");
        }
        try {
            return UUID.fromString(subject);
        } catch (IllegalArgumentException ex) {
            throw new MalformedJwtException("Invalid subject claim: not a valid UUID");
        }
    }

    public UUID getUserIdFromToken(String token) {
        return getUserIdFromToken(parseAllClaims(token));
    }

    public String getEmailFromToken(Claims claims) {
        return claims.get(CLAIM_EMAIL, String.class);
    }

    public String getEmailFromToken(String token) {
        return getEmailFromToken(parseAllClaims(token));
    }

    public Role getRoleFromToken(Claims claims) {
        String roleStr = claims.get(CLAIM_ROLE, String.class);
        if (roleStr == null) {
            throw new MalformedJwtException("Missing role claim");
        }
        try {
            return Role.valueOf(roleStr);
        } catch (IllegalArgumentException ex) {
            throw new MalformedJwtException("Unknown role claim");
        }
    }

    public Role getRoleFromToken(String token) {
        return getRoleFromToken(parseAllClaims(token));
    }

    /**
     * Returns the token's {@code jti} (registered JWT ID) claim, or {@code null} if
     * absent. Every access token generated by {@link #generateAccessToken} carries a
     * random UUID here — it is the key used by {@link AccessTokenDenylist} to revoke
     * a single token on logout without invalidating every other token issued to the
     * same user.
     */
    public String getJti(Claims claims) {
        return claims.getId();
    }

    public String getJti(String token) {
        return getJti(parseAllClaims(token));
    }

    /**
     * Returns the token's {@code iat} (issued-at) claim as an {@link Instant}, or
     * {@code null} if absent. Every token generated by {@link #generateAccessToken} /
     * {@link #generateRefreshToken} carries this — it is what
     * {@link TokensValidAfterCache} compares against {@code User.tokensValidAfter} to
     * reject an access token minted before a password reset.
     */
    public Instant getIssuedAt(Claims claims) {
        Date issuedAt = claims.getIssuedAt();
        return issuedAt != null ? issuedAt.toInstant() : null;
    }

    public Instant getIssuedAt(String token) {
        return getIssuedAt(parseAllClaims(token));
    }

    public Claims parseAllClaims(String token) {
        return jwtParser.parseSignedClaims(token).getPayload();
    }
}
