package com.beautica.search.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Outbound projection record for the salon listing endpoint
 * (e.g. {@code GET /api/v1/salons/search}).
 *
 * <p>Returns the minimal public-facing salon view used in search and
 * directory listings: identity, display name, resolved locality labels,
 * and an optional avatar URL.</p>
 *
 * <p><b>Phase 10.5 — resolved locality labels:</b> the legacy free-text
 * {@code city} / {@code region} fields are replaced by {@code cityLabel} +
 * {@code districtLabel}, the taxonomy {@code name_uk} of the salon's discovery
 * locality (district when the salon's city is districted, else city),
 * batch-resolved by the {@code DiscoveryLocationResolver} M2 seam — <b>no
 * extra client round-trip</b>. {@code districtLabel} is {@code null} for
 * non-districted cities or unset locality. The internal city/district UUIDs
 * are intentionally NOT exposed (§I — {@code permitAll} endpoint).</p>
 *
 * <p><b>Phase 19.7 — salon price range (decision 5):</b> {@code priceMin} /
 * {@code priceMax} carry the price band across the salon's masters' active
 * services. {@code priceMin} is the lowest service floor
 * ({@code MIN(base_price)}); {@code priceMax} is the highest ceiling
 * ({@code MAX(price_max)} for {@code RANGE} services, else {@code base_price}
 * for {@code FIXED}) — mirroring the per-service pricing model used by
 * {@code masters.min_effective_price}. When the search carries a category
 * filter the aggregation is scoped to matching services; otherwise it is
 * salon-wide. <b>Both are {@code null}</b> when the salon has no active,
 * priced services (mobile renders no price). The two values are equal when the
 * band collapses to a single number — collapsing to one display value is a
 * mobile-rendering concern; the backend always returns both.</p>
 *
 * <p><b>{@code serviceNames} — service-name preview:</b> a short, capped
 * ({@code SERVICE_NAME_CAP}) list of the distinct active service names offered
 * across the salon's masters, surfaced so the result card can preview what the
 * salon does. Each name is the owner-set {@code service_definitions.name}. The
 * list is never {@code null}: a salon with no active, priced services yields an
 * empty list, serialised as {@code []} — mirroring the master
 * {@code serviceNames} contract. Carries no internal IDs, so it is safe on this
 * {@code permitAll} endpoint (§I).</p>
 *
 * <p><b>{@code street} / {@code buildingNo} / {@code locationNote} — AUTH-GATED
 * street address:</b> the salon's full street-level address
 * ({@code salons.street} / {@code salons.building_no} /
 * {@code salons.location_note}), returned <b>only to an authenticated
 * caller</b>. For an anonymous request all three are {@code null}; the public
 * {@code cityLabel}/{@code districtLabel} remain visible to everyone.
 * {@code locationNote} is a free-text arrival hint ("entrance from the yard")
 * and may be {@code null} even for an authenticated caller when the salon
 * recorded none. The values are always computed in SQL and cached on the full
 * object; the auth-gate (nulling for anon) happens per-request <em>after</em>
 * the cache read in the controller, so a warm cache can never leak addresses
 * across the anon/authenticated boundary. See {@code SearchController} for the
 * strip.</p>
 *
 * <p><b>{@code matchedServiceNames} — match preview (Phase 20.3, extended to
 * free text):</b> the capped ({@code SERVICE_NAME_CAP}), distinct list of the
 * salon's <em>bookable</em> service names that actually explain this row, so the
 * card can show <em>what</em> matched rather than the alphabetical top-3
 * {@code serviceNames}. Populated for a {@code serviceTypeSlugs} filter (the
 * services matching any selected slug), for a {@code q} query (the services
 * whose own name satisfied at least one token while every token was satisfied
 * through that same service — group-scoped, see {@link
 * com.beautica.salon.repository.SalonSearchSql}), and for both together as their
 * <b>intersection</b>. <b>Empty</b> (never {@code null}) when neither filter is
 * active, when the salon's own name carried the whole {@code q} match, or when
 * the two filters were satisfied by different services — the card then falls
 * back to {@code serviceNames}. Mirrors the master contract exactly. Carries
 * display strings only — safe on this {@code permitAll} endpoint (§I).</p>
 *
 * <p>This is a response DTO only — no Bean Validation annotations
 * apply. Assembled by the search service from a projection query;
 * the JPA entity is never exposed directly.</p>
 */
public record SalonSearchResult(
        UUID salonId,
        String name,
        String cityLabel,
        String districtLabel,
        String avatarUrl,
        BigDecimal priceMin,
        BigDecimal priceMax,
        List<String> serviceNames,
        String street,
        String buildingNo,
        String locationNote,
        List<String> matchedServiceNames,
        /**
         * Whether the CALLER has favourited this salon. Always {@code false} inside the search
         * cache (shared across callers) and for anonymous/non-CLIENT callers; set per request,
         * AFTER the cache read, by {@code ProviderFavoriteDecorator} with one batched query per
         * page (Phase 243 pattern).
         */
        @Schema(defaultValue = "false", description = "Whether the signed-in CLIENT has favourited "
                + "this salon. Always false for anonymous and non-CLIENT callers. Decorated "
                + "per request, after the cache read.")
        boolean isFavorite,
        /**
         * Up to 10 newest photos of the SALON's own portfolio (never its masters'), newest first; never
         * {@code null}. Always empty inside the search cache — set per request, AFTER the cache read, by
         * {@code ProviderPhotoDecorator}.
         */
        List<SearchCardPhoto> photos,
        /** How many portfolio photos the salon has in total; 0 inside the search cache. */
        int photoCount,
        /** Stored average rating; {@code null} when the salon has no reviews (as on the public profile). */
        BigDecimal avgRating,
        /** Stored number of reviews; 0 when none. */
        int reviewCount
) {

    /** Additive-field constructor: the caller-agnostic shape, {@code isFavorite = false}. */
    public SalonSearchResult(
            UUID salonId, String name, String cityLabel, String districtLabel, String avatarUrl,
            BigDecimal priceMin, BigDecimal priceMax, List<String> serviceNames, String street,
            String buildingNo, String locationNote, List<String> matchedServiceNames) {
        this(salonId, name, cityLabel, districtLabel, avatarUrl, priceMin, priceMax, serviceNames,
                street, buildingNo, locationNote, matchedServiceNames, false, List.of(), 0, null, 0);
    }

    /**
     * Returns a copy with the auth-gated street-level fields ({@code street},
     * {@code buildingNo}, {@code locationNote}) nulled out, for serving to
     * anonymous callers. All other fields — including the public locality
     * labels — are preserved.
     *
     * <p>Applied per-request in the controller <em>after</em> the
     * {@code @Cacheable} read so the cache always holds the full object and
     * never leaks addresses across the anon/authenticated boundary.</p>
     */
    public SalonSearchResult withoutStreetAddress() {
        return new SalonSearchResult(
                salonId, name, cityLabel, districtLabel, avatarUrl,
                priceMin, priceMax, serviceNames, null, null, null, matchedServiceNames,
                isFavorite, photos, photoCount, avgRating, reviewCount
        );
    }

    /** Returns a copy carrying the caller-specific {@code isFavorite} (post-cache only). */
    public SalonSearchResult withIsFavorite(boolean isFavorite) {
        return new SalonSearchResult(
                salonId, name, cityLabel, districtLabel, avatarUrl, priceMin, priceMax,
                serviceNames, street, buildingNo, locationNote, matchedServiceNames, isFavorite,
                photos, photoCount, avgRating, reviewCount
        );
    }

    /** Returns a copy carrying the freshly read work photos (post-cache only). */
    public SalonSearchResult withPhotos(List<SearchCardPhoto> photos, int photoCount) {
        return new SalonSearchResult(
                salonId, name, cityLabel, districtLabel, avatarUrl, priceMin, priceMax,
                serviceNames, street, buildingNo, locationNote, matchedServiceNames, isFavorite,
                photos, photoCount, avgRating, reviewCount
        );
    }
}
