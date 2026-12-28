package com.beautica.search.dto;

import java.util.UUID;

/**
 * One portfolio photo on a search result card (phase 755). The photo id and address are already public
 * through the provider's portfolio; no owner id and no upload name (§I).
 */
public record SearchCardPhoto(UUID id, String url) {
}
