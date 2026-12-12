package com.beautica.appconfig.dto;

import com.beautica.config.ClientVersionProperties;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Phase 437 — body of {@code GET /api/v1/app/config}. Additive only: {@code android} is never renamed or removed.
 * Phase 638 added {@code ios}, {@code null} until an App Store URL is configured.
 */
@Schema(description = "Client compatibility config")
public record AppConfigResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
        AndroidAppConfig android,
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED,
                description = "iOS version window; null until configured")
        IosAppConfig ios
) {

    public static AppConfigResponse from(ClientVersionProperties properties) {
        IosAppConfig ios = properties.ios().configured() ? IosAppConfig.from(properties.ios()) : null;
        return new AppConfigResponse(AndroidAppConfig.from(properties.android()), ios);
    }
}
