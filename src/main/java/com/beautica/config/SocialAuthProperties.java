package com.beautica.config;

import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;

/**
 * B671 (D6, D7, D8) — social sign-in settings, prefix {@code app.auth.social}. Both providers default OFF.
 *
 * <p>Each environment has exactly ONE Google Web client ID ({@code APP_AUTH_GOOGLE_CLIENT_ID}); boot fails when it
 * contains a comma or whitespace, or when Google is enabled with an empty ID. B674 adds the rest of the Apple keys.
 *
 * @param google                  Google provider settings
 * @param apple                   Apple provider switch (built, OFF until B674)
 * @param maxTokenAge             D7 — a token whose {@code iat} is older than this is rejected
 * @param reauthMaxAge            D7 — AUTH-108 re-authentication window
 * @param ticketTtl               D8 — lifetime of a social signup ticket
 * @param ticketMaxFailedAttempts D8 — wrong link-login passwords before a ticket is burned
 */
@Validated
@ConfigurationProperties(prefix = "app.auth.social")
public record SocialAuthProperties(
        @NotNull @DefaultValue Google google,
        @NotNull @DefaultValue Apple apple,
        @NotNull @DefaultValue("10m") Duration maxTokenAge,
        @NotNull @DefaultValue("5m") Duration reauthMaxAge,
        @NotNull @DefaultValue("15m") Duration ticketTtl,
        @DefaultValue("5") int ticketMaxFailedAttempts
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

    /** @param enabled Apple sign-in switch; B674 adds the remaining keys */
    public record Apple(@DefaultValue("false") boolean enabled) {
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
        if (ticketMaxFailedAttempts < 1) {
            throw new IllegalStateException("app.auth.social.ticket-max-failed-attempts must be >= 1");
        }
    }
}
