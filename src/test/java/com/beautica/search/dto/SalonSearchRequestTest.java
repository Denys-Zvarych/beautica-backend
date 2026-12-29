package com.beautica.search.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Pure unit tests for the {@link SalonSearchRequest} compact constructor.
 *
 * <p>The price bounds and {@code minRating} are normalized to scale 2 ({@code HALF_UP}); the rating
 * bounds are validated as on the master request (phase 756 D4). Mirrors {@link MasterSearchRequestTest}
 * to keep the two request DTOs' normalization contract provably identical.</p>
 */
@DisplayName("SalonSearchRequest — compact-constructor scale normalization")
class SalonSearchRequestTest {

    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();

    private static SalonSearchRequest withPrices(BigDecimal minPrice, BigDecimal maxPrice) {
        return new SalonSearchRequest(
                null,        // location
                null,        // q
                null,        // category
                null,        // sort
                minPrice,
                maxPrice,
                null,        // minRating
                null,        // page
                null,        // size
                null, null, null);       // serviceTypeSlugs
    }

    @Test
    @DisplayName("minPrice float-slider artifact (1700.0000000000002) is normalized to 1700.00 at scale 2")
    void should_normalizeMinPriceToScale2_when_constructedWithFloatArtifact() {
        SalonSearchRequest request = withPrices(new BigDecimal("1700.0000000000002"), null);

        assertThat(request.minPrice())
                .as("minPrice normalized to scale 2, value=%s", request.minPrice())
                .isEqualTo(new BigDecimal("1700.00"));
        assertThat(request.minPrice().scale()).isEqualTo(2);
    }

    @Test
    @DisplayName("maxPrice float-slider artifact (1700.0000000000002) is normalized to 1700.00 at scale 2")
    void should_normalizeMaxPriceToScale2_when_constructedWithFloatArtifact() {
        SalonSearchRequest request = withPrices(null, new BigDecimal("1700.0000000000002"));

        assertThat(request.maxPrice())
                .as("maxPrice normalized to scale 2, value=%s", request.maxPrice())
                .isEqualTo(new BigDecimal("1700.00"));
        assertThat(request.maxPrice().scale()).isEqualTo(2);
    }

    @Test
    @DisplayName("rounding is HALF_UP: a third fraction digit of 5 rounds the bound up (99.005 → 99.01)")
    void should_roundHalfUp_when_thirdFractionDigitIsFive() {
        SalonSearchRequest request = withPrices(new BigDecimal("99.005"), null);

        assertThat(request.minPrice())
                .as("99.005 rounds HALF_UP to 99.01, value=%s", request.minPrice())
                .isEqualTo(new BigDecimal("99.01"));
    }

    @Test
    @DisplayName("null price bounds are preserved as null (no rounding of absent filters)")
    void should_preserveNull_when_priceBoundsAbsent() {
        SalonSearchRequest request = withPrices(null, null);

        assertThat(request.minPrice()).isNull();
        assertThat(request.maxPrice()).isNull();
    }

    // ── minRating (phase 756 D4): the masters' six cases ─────────────────────

    private static SalonSearchRequest withRating(String minRating) {
        return new SalonSearchRequest(null, null, null, null, null, null,
                minRating == null ? null : new BigDecimal(minRating), null, null, null, null, null);
    }

    private static List<String> violations(SalonSearchRequest request) {
        return FACTORY.getValidator().validate(request).stream()
                .map(violation -> violation.getPropertyPath().toString())
                .toList();
    }

    @ParameterizedTest(name = "minRating={0} is accepted")
    @ValueSource(strings = {"0.0", "4.0", "5.0"})
    void should_acceptMinRating_when_insideRange(String minRating) {
        assertThat(violations(withRating(minRating))).isEmpty();
    }

    @Test
    void should_normalizeMinRatingToScale2_when_constructedWithFloatArtifact() {
        SalonSearchRequest request = withRating("4.7000000000001");

        assertThat(request.minRating()).isEqualTo(new BigDecimal("4.70"));
        assertThat(violations(request)).isEmpty();
    }

    @ParameterizedTest(name = "minRating={0} is rejected")
    @ValueSource(strings = {"5.01", "-0.01"})
    void should_rejectMinRating_when_outsideRange(String minRating) {
        assertThat(violations(withRating(minRating))).contains("minRating");
    }

    @Test
    void should_preserveNullMinRating_when_absent() {
        assertThat(withRating(null).minRating()).isNull();
    }

    @ParameterizedTest(name = "minRating={0} is rejected without expanding the number")
    @ValueSource(strings = {"1e50000000", "1e-50000000", "1e2147483647", "-1e50000000"})
    void should_rejectMinRatingFast_when_numberIsAbsurd(String minRating) {
        assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> assertThat(violations(withRating(minRating))).contains("minRating"));
    }

    @ParameterizedTest(name = "minRating={0} is read as absent")
    @ValueSource(strings = {"0", "0.0", "0.004", "-0.004", "0e50000000", "0e2147483647"})
    void should_dropMinRating_when_zero(String minRating) {
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            SalonSearchRequest request = withRating(minRating);

            assertThat(request.minRating()).isNull();
            assertThat(violations(request)).isEmpty();
        });
    }
}
