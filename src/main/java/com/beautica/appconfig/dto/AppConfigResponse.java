package com.beautica.appconfig.dto;

import com.beautica.config.ClientVersionProperties;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Phase 437 — body of {@code GET /api/v1/app/config}. Additive only: {@code android} is never renamed or removed.
 * Phase 638 added {@code ios}, {@code null} until an App Store URL is configured. B672 added {@code socialProviders}.
 */
@Schema(description = "Client compatibility config")
public record AppConfigResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        AndroidAppConfig android,
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED,
                description = "iOS version window; null until configured")
        IosAppConfig ios,
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED,
                description = "B672 (AUTH-98): the ENABLED social sign-in providers, upper-case (e.g. GOOGLE); "
                        + "the app shows only these buttons. Empty when none is on; always sent, optional for older clients.")
        List<String> socialProviders
) {

    /** The pre-B672 shape: no social providers enabled. */
    public static AppConfigResponse from(ClientVersionProperties properties) {
        return from(properties, List.of());
    }

    public static AppConfigResponse from(ClientVersionProperties properties, List<String> socialProviders) {
        IosAppConfig ios = properties.ios().configured() ? IosAppConfig.from(properties.ios()) : null;
        return new AppConfigResponse(AndroidAppConfig.from(properties.android()), ios, List.copyOf(socialProviders));
    }
}
