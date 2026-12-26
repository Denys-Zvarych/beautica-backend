package com.beautica.config;

import com.beautica.auth.social.apple.ApplePrivateKeys;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.List;

/**
 * B671 (D6, D7, D8) — social sign-in settings, prefix {@code app.auth.social}. Both providers default OFF.
 *
 * <p>Each environment has exactly ONE Google Web client ID ({@code APP_AUTH_GOOGLE_CLIENT_ID}); boot fails when it
 * contains a comma or whitespace, or when Google is enabled with an empty ID.
 *
 * <p>B674 (D9, D10): Apple is "configured" when {@code team-id} is set (server-to-server notifications and the
 * revocation job then run whatever {@code enabled} says); {@code enabled=true} additionally needs {@code key-id},
 * {@code private-key} (a parsable EC P-256 PKCS#8 PEM) and {@code client-ids}. {@code token-key} (D6) seals the Apple
 * refresh tokens; {@code SocialTokenKeyGuard} decides when it is mandatory. Secrets never appear in {@code toString}.
 *
 * @param google                  Google provider settings
 * @param apple                   Apple provider settings (built, OFF until the iOS launch)
 * @param maxTokenAge             D7 — a token whose {@code iat} is older than this is rejected
 * @param reauthMaxAge            D7 — AUTH-108 re-authentication window
 * @param ticketTtl               D8 — lifetime of a social signup ticket
 * @param ticketMaxFailedAttempts D8 — wrong link-login passwords before a ticket is burned
 * @param tokenKey                B674 D6 — Base64 32-byte AES key sealing provider refresh tokens; blank = none
 * @param tokenKeyPrevious        B674 D6 — decrypt-only key during a rotation; blank outside one
 * @param tokenKeyVersion         B674 D6 — the version byte of {@code tokenKey} (1..255); a rotation sets old+1, and
 *                                {@code tokenKeyPrevious} then serves version − 1
 * @param googleEmailAdoption     B689 D8 — Google may set the notifications email
 * @param appleEmailAdoption      B689 D8 — Apple may set the notifications email
 */
@Validated
@ConfigurationProperties(prefix = "app.auth.social")
public record SocialAuthProperties(
        @NotNull @DefaultValue Google google,
        @NotNull @DefaultValue Apple apple,
        @NotNull @DefaultValue("10m") Duration maxTokenAge,
        @NotNull @DefaultValue("5m") Duration reauthMaxAge,
        @NotNull @DefaultValue("15m") Duration ticketTtl,
        @DefaultValue("5") int ticketMaxFailedAttempts,
        @DefaultValue("") String tokenKey,
        @DefaultValue("") String tokenKeyPrevious,
        @DefaultValue("1") int tokenKeyVersion,
        @DefaultValue("false") boolean googleEmailAdoption,
        @DefaultValue("false") boolean appleEmailAdoption
) {

    public static final String GOOGLE_JWKS_URL = "https://www.googleapis.com/oauth2/v3/certs";

    /**
     * @param enabled  Google sign-in switch
     * @param clientId this environment's only Web client ID (the token's {@code aud})
     * @param jwksUrl  Google's signing keys; ITs point it at a WireMock stub
     */
    public record Google(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("") String clientId,
            @DefaultValue(GOOGLE_JWKS_URL) String jwksUrl
    ) {
        public Google {
            clientId = clientId == null ? "" : clientId;
            if (clientId.chars().anyMatch(c -> c == ',' || Character.isWhitespace(c))) {
                throw new IllegalStateException("app.auth.social.google.client-id (APP_AUTH_GOOGLE_CLIENT_ID) must be "
                        + "exactly one client ID: no comma, no whitespace");
            }
            if (enabled && clientId.isEmpty()) {
                throw new IllegalStateException("app.auth.social.google.client-id (APP_AUTH_GOOGLE_CLIENT_ID) must be "
                        + "set when app.auth.social.google.enabled is true");
            }
            if (!isAcceptableJwksUrl(jwksUrl)) {
                throw new IllegalStateException("app.auth.social.google.jwks-url must be an https:// URL "
                        + "(plain http only for a loopback test stub)");
            }
        }
    }

    /** https with a host and no userinfo, or http only for a loopback stub host (exactly localhost / 127.0.0.1). */
    private static boolean isAcceptableJwksUrl(String url) {
        if (url == null) {
            return false;
        }
        try {
            URI uri = new URI(url.strip());
            String host = uri.getHost();
            if (host == null || host.isBlank() || uri.getUserInfo() != null) {
                return false;
            }
            return "https".equalsIgnoreCase(uri.getScheme())
                    || ("http".equalsIgnoreCase(uri.getScheme()) && ("localhost".equals(host)
                    || "127.0.0.1".equals(host)));
        } catch (URISyntaxException e) {
            return false;
        }
    }

    public static final String APPLE_ISSUER = "https://appleid.apple.com";
    public static final String APPLE_JWKS_URL = "https://appleid.apple.com/auth/keys";
    public static final String APPLE_TOKEN_URL = "https://appleid.apple.com/auth/token";
    public static final String APPLE_REVOKE_URL = "https://appleid.apple.com/auth/revoke";

    /**
     * @param enabled    the Apple sign-in / link switch (D9); off = 403 on every Apple path, notifications keep running
     * @param clientIds  accepted bundle IDs ({@code aud}); the first one is only the fallback client ID for a token stored without one (DV1)
     * @param teamId     Apple Team ID; its presence means "Apple is configured"
     * @param keyId      the .p8 key ID ({@code kid} of the client secret)
     * @param privateKey the .p8 PEM (EC P-256, PKCS#8); {@code \n} escapes are accepted
     * @param jwksUrl    Apple's signing keys; ITs point it at a WireMock stub
     * @param tokenUrl   {@code /auth/token}; ITs point it at a WireMock stub
     * @param revokeUrl  {@code /auth/revoke}; ITs point it at a WireMock stub
     */
    public record Apple(
            @DefaultValue("false") boolean enabled,
            @DefaultValue List<String> clientIds,
            @DefaultValue("") String teamId,
            @DefaultValue("") String keyId,
            @DefaultValue("") String privateKey,
            @DefaultValue(APPLE_JWKS_URL) String jwksUrl,
            @DefaultValue(APPLE_TOKEN_URL) String tokenUrl,
            @DefaultValue(APPLE_REVOKE_URL) String revokeUrl
    ) {
        public Apple {
            clientIds = clientIds == null ? List.of()
                    : clientIds.stream().filter(id -> id != null && !id.isBlank()).map(String::strip).toList();
            teamId = teamId == null ? "" : teamId.strip();
            keyId = keyId == null ? "" : keyId.strip();
            privateKey = privateKey == null ? "" : privateKey;
            if (!privateKey.isBlank()) {
                ApplePrivateKeys.parse(privateKey);
            }
            boolean configured = !teamId.isEmpty();
            if ((enabled || configured)
                    && (teamId.isEmpty() || keyId.isEmpty() || privateKey.isBlank() || clientIds.isEmpty())) {
                throw new IllegalStateException("app.auth.social.apple enabled=true or a team-id requires team-id, "
                        + "key-id, a parsable private-key and client-ids (APP_AUTH_APPLE_TEAM_ID / _KEY_ID / _PRIVATE_KEY / _CLIENT_IDS)");
            }
            for (String url : List.of(jwksUrl, tokenUrl, revokeUrl)) {
                if (!isAcceptableJwksUrl(url)) {
                    throw new IllegalStateException("app.auth.social.apple jwks-url / token-url / revoke-url must be "
                            + "https:// URLs (plain http only for a loopback test stub)");
                }
            }
        }

        /** Apple switched off and unconfigured. */
        public static Apple off() {
            return new Apple(false, List.of(), "", "", "", APPLE_JWKS_URL, APPLE_TOKEN_URL, APPLE_REVOKE_URL);
        }

        /** D9: Apple is configured (notifications + revocation job run) as soon as the Team ID is set. */
        public boolean configured() {
            return !teamId.isEmpty();
        }

        /** The bundle ID that signs a revocation's {@code client_secret}; empty when none is configured. */
        public String primaryClientId() {
            return clientIds.isEmpty() ? "" : clientIds.get(0);
        }

        /** Never the key. */
        @Override
        public String toString() {
            return "Apple[enabled=" + enabled + ", configured=" + configured() + "]";
        }
    }

    /** Never the keys. */
    @Override
    public String toString() {
        return "SocialAuthProperties[google.enabled=" + google.enabled() + ", apple=" + apple + "]";
    }

    public SocialAuthProperties {
        if (maxTokenAge != null && (maxTokenAge.isZero() || maxTokenAge.isNegative())) {
            throw new IllegalStateException("app.auth.social.max-token-age must be positive");
        }
        if (reauthMaxAge != null && (reauthMaxAge.isZero() || reauthMaxAge.isNegative())) {
            throw new IllegalStateException("app.auth.social.reauth-max-age must be positive");
        }
        if (ticketTtl != null && (ticketTtl.isZero() || ticketTtl.isNegative())) {
            throw new IllegalStateException("app.auth.social.ticket-ttl must be positive");
        }
        if (tokenKeyVersion < 1 || tokenKeyVersion > 255) {
            throw new IllegalStateException("app.auth.social.token-key-version must be 1..255");
        }
        if (ticketMaxFailedAttempts < 1) {
            throw new IllegalStateException("app.auth.social.ticket-max-failed-attempts must be >= 1");
        }
    }
}
