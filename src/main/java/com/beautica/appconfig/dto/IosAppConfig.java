package com.beautica.appconfig.dto;

import com.beautica.config.ClientVersionProperties;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Phase 638 — iOS block of {@code GET /api/v1/app/config}; served only when an App Store URL is configured.
 * Same stable-contract rule as {@link AndroidAppConfig}: fields are never renamed or removed.
 *
 * @param minBuildNumber    builds with a lower iOS build number (pubspec {@code +N}) must update
 * @param latestBuildNumber the newest build number on the App Store; lower builds may be offered an update
 * @param storeUrl          absolute {@code https://apps.apple.com/...} listing URL
 */
@Schema(description = "iOS build-number window")
public record IosAppConfig(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0",
                description = "Minimum supported iOS build number (pubspec +N)", example = "0")
        int minBuildNumber,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0",
                description = "Latest iOS build number on the App Store", example = "0")
        int latestBuildNumber,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED,
                description = "App Store listing URL",
                example = "https://apps.apple.com/ua/app/beautica/id0000000000")
        String storeUrl
) {

    public static IosAppConfig from(ClientVersionProperties.Ios ios) {
        return new IosAppConfig(ios.minBuildNumber(), ios.latestBuildNumber(), ios.storeUrl());
    }
}
