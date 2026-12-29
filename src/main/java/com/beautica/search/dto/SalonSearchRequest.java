package com.beautica.search.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Inbound request DTO for {@code GET /api/v1/search/salons}.
 *
 * <p>Bound from query parameters via {@code @ModelAttribute} on the controller.
 * Every field is optional and may be {@code null}; validation only fires when
 * the caller actually supplies a value.</p>
 *
 * <p><b>Controller wiring:</b> the controller class binding to this record
 * MUST be annotated with {@link org.springframework.validation.annotation.Validated}
 * and the method parameter with {@code @Valid} for the constraints to fire on
 * {@code @ModelAttribute}-bound records — Bean Validation does not run on
 * plain {@code @RequestParam} method parameters by default.</p>
 *
 * <p><b>Phase 10.5 breaking change:</b> the legacy free-text {@code city} /
 * {@code region} query params are <b>removed</b> and replaced by the
 * structured {@link LocationFilter} object ({@code location.cityId} /
 * {@code location.districtId}) — an intended, documented pre-launch breaking
 * change to the search contract, mirroring {@link MasterSearchRequest}.</p>
 *
 * <p><b>Field-by-field rationale:</b></p>
 * <ul>
 *   <li>{@code location} — structured FK-based locality filter; see
 *       {@link LocationFilter}. {@code @Valid} cascades Bean Validation into
 *       the nested record. Optional: a {@code null} location means "no
 *       location filter".</li>
 *   <li>{@code category} — optional service-category filter (Phase 19.7,
 *       decision 5). When supplied it scopes the salon price-range aggregation
 *       ({@code priceMin}/{@code priceMax}) to matching active services;
 *       otherwise the range spans every active service across the salon's
 *       masters. Kept as a free {@code String} (max 100, mirroring
 *       {@code service_definitions.category VARCHAR(100)} from V6 and
 *       {@link MasterSearchRequest#category()}) rather than the
 *       {@code ServiceCategory} enum — enum binding fails with an opaque 400
 *       that leaks the full enum surface.</li>
 *   <li>{@code q} — free-text query, whitespace-tokenised and matched
 *       case-insensitively ({@code ILIKE %token%}) against the salon name and
 *       the names of the salon's <em>bookable</em> services (an owned service
 *       an active master actually performs). Every token must match one of
 *       those, so word order does not matter. Capped at 100 chars; the
 *       {@code @Pattern} bans control characters only (the {@code < > " '} ban
 *       rejected Ukrainian apostrophe names — see
 *       {@link MasterSearchRequest#q()}). The service escapes the {@code LIKE}
 *       wildcards in each token. Optional; a term whose longest token is under
 *       3 characters returns an explicit empty page plus a helper
 *       {@code message} rather than silently dropping the filter.</li>
 *   <li>{@code sort} — allow-listed ordering; see {@link SearchSort}. Bound to
 *       an enum so caller text never reaches the {@code ORDER BY}. Every value
 *       orders salons as it orders masters (price, rating, review count, each
 *       tie-broken by name and id); {@code null} defaults.</li>
 *   <li>{@code minRating} — optional lower bound on the salon's rating, validated
 *       as {@link MasterSearchRequest#minRating()}: a value that is 0 after rounding
 *       is read as absent, and a salon without reviews passes no other bound.</li>
 *   <li>{@code minPrice}, {@code maxPrice} — optional price-band filter against
 *       the salon's aggregate price range ({@code priceMin}/{@code priceMax}
 *       across the salon's masters' active services). A salon matches when its
 *       band overlaps the requested band ({@code priceMin <= maxPrice AND
 *       priceMax >= minPrice}); salons with no active priced service (both
 *       aggregates NULL) are excluded once either bound is supplied. Precision
 *       matches {@link MasterSearchRequest#minPrice()}. Cross-field min ≤ max is
 *       enforced by {@link #isPriceRangeValid()}.</li>
 *   <li>{@code page} — boxed {@code Integer}; {@code null} = use server default (0).
 *       Capped at 500 to bound offset-pagination memory usage: at the {@code size=100}
 *       ceiling that means at most ~50 000 results reachable via offset pagination.
 *       Deeper pagination requires keyset (cursor) pagination, deferred until
 *       phase-9 search overhaul. The previous cap of 10 000 allowed ~1 000 000-row
 *       offsets that degrade into a sort-and-discard scan in Postgres.</li>
 *   <li>{@code size} — boxed {@code Integer}; {@code null} = use server default (20).
 *       Capped at 100 to mirror the global page-size ceiling defined in
 *       {@code application.yml} ({@code spring.data.web.pageable.max-page-size: 100}).
 *       The Spring property only constrains Spring-resolved {@code Pageable}s; the
 *       explicit {@code @Max} on the DTO is the actual enforcement when the controller
 *       builds its own {@code PageRequest}.</li>
 * </ul>
 *
 * <p>Mirror of {@link MasterSearchRequest} for the salon search endpoint —
 * keeps the validation surface identical so callers see consistent 400s on
 * malformed input regardless of which discovery path they hit.</p>
 */
public record SalonSearchRequest(

        @Valid
        LocationFilter location,

        // Control characters ONLY — the `< > " '` ban was removed because it
        // rejected every Ukrainian apostrophe name (В'ячеслав, Мар'яна) with a
        // 400 while buying nothing: q is bound as a JDBC parameter (:q0…:q3),
        // never interpolated into SQL, and never reflected into HTML.
        // Mirrors MasterSearchRequest#q — see its Javadoc for the full rationale.
        // Unicode categories, not the ASCII-only \p{Cntrl} — see the identical
        // comment on MasterSearchRequest#q for the full reasoning (U+0085, C1,
        // U+200B, U+2028/9 and U+202E used to pass; \p{C} would over-reject Cn).
        @Size(max = 100, message = "q must be at most 100 characters")
        @Pattern(regexp = "^[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]*$",
                 message = "q must not contain control characters")
        String q,

        // Unicode categories, not the ASCII-only \p{Cntrl} — mirrors
        // MasterSearchRequest#category, see its comment for the full reasoning
        // (U+0085, C1, U+200B, U+2028/9 and U+202E used to pass). The `< > " '` ban
        // is deliberately RETAINED here (unlike on q): category is a fixed
        // vocabulary, so this pattern is strictly stricter than q's.
        @Size(max = 100, message = "category must be at most 100 characters")
        @Pattern(regexp = "^[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}<>\"']*$",
                 message = "category must not contain control characters or HTML special characters")
        String category,

        SearchSort sort,

        @DecimalMin(value = "0", message = "minPrice must be at least 0")
        @DecimalMax(value = "99999999.99", message = "minPrice must be at most 99999999.99")
        @Digits(integer = 8, fraction = 2, message = "minPrice must have at most 8 integer digits and 2 decimal places")
        BigDecimal minPrice,

        @DecimalMin(value = "0", message = "maxPrice must be at least 0")
        @DecimalMax(value = "99999999.99", message = "maxPrice must be at most 99999999.99")
        @Digits(integer = 8, fraction = 2, message = "maxPrice must have at most 8 integer digits and 2 decimal places")
        BigDecimal maxPrice,

        @DecimalMin(value = "0.0", message = "minRating must be between 0.0 and 5.0")
        @DecimalMax(value = "5.0", message = "minRating must be between 0.0 and 5.0")
        @Digits(integer = 1, fraction = 2, message = "minRating must have 1 integer digit and at most 2 decimal places")
        BigDecimal minRating,

        @PositiveOrZero(message = "page must be zero or positive")
        @Max(value = SearchResultWindow.MAX_PAGE_INDEX, message = "page must be at most 500")
        Integer page,

        @Positive(message = "size must be a positive number")
        @Max(value = SearchResultWindow.MAX_PAGE_SIZE, message = "size must be at most 100")
        Integer size,

        @Size(max = 20, message = "serviceTypeSlugs must contain at most 20 entries")
        List<
                @Size(max = 255, message = "each serviceTypeSlug must be at most 255 characters")
                @Pattern(regexp = "^[a-z0-9]+(?:-[a-z0-9]+)*$",
                         message = "each serviceTypeSlug must be a lowercase hyphenated slug")
                String> serviceTypeSlugs,

        // Phase 757: no annotations on purpose — SearchPeriodResolver holds every date rule.
        @Schema(type = "string", format = "date", description = "First Kyiv day, yyyy-MM-dd; needs dateTo")
        String dateFrom,

        @Schema(type = "string", format = "date", description = "Last Kyiv day (inclusive), yyyy-MM-dd")
        String dateTo
) implements FreeTextSearchRequest {

    /**
     * Compact constructor — normalizes the scale of the {@code @Digits}-bound
     * decimals (both price bounds and {@code minRating}) to scale 2
     * ({@link RoundingMode#HALF_UP}) <b>before</b> Jakarta Bean Validation runs.
     * Records bind via the canonical constructor, so this body executes ahead of
     * the {@code @Digits(fraction = 2)} check. Without it, a float-precision
     * artifact from the mobile price slider (e.g.
     * {@code maxPrice=1700.0000000000002}, 13 fraction digits) trips
     * {@code @Digits} and returns a spurious 400.
     *
     * <p>Rounding only collapses excess <em>fraction</em> digits — it never
     * relaxes a bound: a too-large or negative value still fails validation, and
     * an absurd one is not rounded at all (see {@code SearchNumbers}).</p>
     */
    public SalonSearchRequest {
        minPrice = SearchNumbers.toPriceScale(minPrice);
        maxPrice = SearchNumbers.toPriceScale(maxPrice);
        minRating = SearchNumbers.toPriceScale(minRating);
        // 0 filters nothing (phase 756 D4): absent, so it takes the same query path and cache entry.
        if (minRating != null && minRating.signum() == 0) {
            minRating = null;
        }
    }

    /**
     * Cross-field price-range guard mirroring
     * {@link MasterSearchRequest#isPriceRangeValid()} — evaluated at Spring MVC
     * argument-resolution time, before any {@code @Cacheable} proxy intercepts.
     * Returns {@code true} (valid) when either bound is absent: a null on either
     * side simply means "no lower/upper bound" and is not a cross-field
     * violation (the per-field {@code @DecimalMin} already rejects negatives).
     */
    @AssertTrue(message = "minPrice must be less than or equal to maxPrice")
    public boolean isPriceRangeValid() {
        if (minPrice == null || maxPrice == null) {
            return true;
        }
        return minPrice.compareTo(maxPrice) <= 0;
    }

    /**
     * Reachable-result-window guard mirroring
     * {@link MasterSearchRequest#isWithinResultWindow()} — {@code page * size + size}
     * must not exceed {@link SearchResultWindow#MAX_RESULT_WINDOW} (10 000 rows). This
     * path is the more expensive of the two (the salon {@code q} EXISTS is correlated),
     * so the window matters more here. See {@link SearchResultWindow}.
     */
    @AssertTrue(message = "page and size together request results beyond the 10000-result window "
            + "(page * size + size must not exceed 10000); narrow your filters or request a lower page")
    public boolean isWithinResultWindow() {
        return SearchResultWindow.isWithinWindow(page, size);
    }

    /**
     * Canonical {@code serviceTypeSlugs} view used for BOTH the {@code @Cacheable}
     * key and the service-layer filter (Phase 20.2): {@code null}-safe, trimmed,
     * lower-cased, blank-dropped, de-duplicated, and sorted — mirrors
     * {@link MasterSearchRequest#normalizedServiceTypeSlugs()}. Lower-casing
     * collapses casing variants onto one cache key (slugs are a fixed lowercase
     * vocabulary). Never {@code null}.
     */
    public List<String> normalizedServiceTypeSlugs() {
        if (serviceTypeSlugs == null) {
            return List.of();
        }
        return serviceTypeSlugs.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .map(slug -> slug.toLowerCase(Locale.ROOT))
                .filter(slug -> !slug.isEmpty())
                .distinct()
                .sorted()
                .toList();
    }
}
