package com.beautica.search.controller;

import com.beautica.favorite.entity.FavoriteTargetType;
import com.beautica.favorite.repository.FavoriteRepository;
import com.beautica.favorite.service.ProviderFavoriteDecorator;
import com.beautica.media.service.ProviderPhotoDecorator;
import com.beautica.auth.JwtAuthenticationFilter;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.config.BookingSmsProperties;
import com.beautica.config.WebMvcTestSupport;
import com.beautica.search.dto.MasterSearchRequest;
import com.beautica.search.dto.MasterSearchResult;
import com.beautica.search.dto.SalonSearchRequest;
import com.beautica.search.dto.SalonSearchResult;
import com.beautica.search.service.DatedSearchLimiter;
import com.beautica.search.service.DatedSearchService;
import com.beautica.search.service.SearchPeriodResolver;
import com.beautica.search.service.SearchService;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code @WebMvcTest} slice for {@link SearchController}.
 *
 * <p>Mirrors the slice pattern established by {@link com.beautica.salon.SalonControllerTest}:
 * pass-through filters from {@link WebMvcTestSupport}, an inner
 * {@code @TestConfiguration} that permits the search paths to anonymous callers
 * (matching production {@code SecurityConfig}), and direct mocking of the
 * controller's collaborator.</p>
 *
 * <p>The class-level {@code @Validated} on the controller is the surface under
 * test for the negative cases — {@code page=-1}, oversize {@code city},
 * {@code size&gt;100}, etc. Without {@code @Validated}, those constraints would
 * be silently ignored on {@code @ModelAttribute} binding (the Phase 6.2
 * regression this slice locks down).</p>
 */
@WebMvcTest(SearchController.class)
@TestPropertySource(properties = "app.frontend.base-url=http://localhost:3000")
@Import({WebMvcTestSupport.class, GlobalExceptionHandler.class, ProviderFavoriteDecorator.class})
@DisplayName("SearchController — @WebMvcTest slice")
class SearchControllerTest {

    private static final Logger log = LoggerFactory.getLogger(SearchControllerTest.class);
    private static final String MASTERS_URL = "/api/v1/search/masters";
    private static final String SALONS_URL = "/api/v1/search/salons";

    /**
     * Minimal {@link SecurityFilterChain} for the search slice. Mirrors the
     * production {@code SecurityConfig} permit-all rule for
     * {@code GET /api/v1/search/**} so the slice exercises the real auth path
     * (anonymous → 200), not a wide-open "everything permitted" chain.
     */
    @TestConfiguration
    static class SecurityConfig {

        /** Phase 757: the real date rules on a pinned clock. */
        @Bean
        SearchPeriodResolver searchPeriodResolver() {
            return new SearchPeriodResolver(
                    Clock.fixed(Instant.parse("2027-03-01T08:00:00Z"), ZoneOffset.UTC),
                    new BookingSmsProperties());
        }

        @Bean
        SecurityFilterChain testSecurityFilterChain(HttpSecurity http,
                                                    JwtAuthenticationFilter jwtFilter) throws Exception {
            return http
                    .csrf(AbstractHttpConfigurer::disable)
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth
                            .requestMatchers(HttpMethod.GET, "/api/v1/search/**").permitAll()
                            .anyRequest().authenticated())
                    .exceptionHandling(ex -> ex
                            .authenticationEntryPoint((req, res, exc) ->
                                    res.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized")))
                    .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                    .build();
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SearchService searchService;

    @MockitoBean
    private DatedSearchService datedSearchService;

    @MockitoBean
    private DatedSearchLimiter datedSearchLimiter;

    /** Backs the real {@link ProviderFavoriteDecorator} the controller composes post-cache. */
    @MockitoBean
    private FavoriteRepository favoriteRepository;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private ProviderPhotoDecorator providerPhotoDecorator;

    @BeforeEach
    void passPhotoDecorationThrough() {
        when(providerPhotoDecorator.decorateMasters(anyList())).thenAnswer(returnsFirstArg());
        when(providerPhotoDecorator.decorateSalons(anyList())).thenAnswer(returnsFirstArg());
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static final String SAMPLE_STREET = "вул. Хрещатик";
    private static final String SAMPLE_BUILDING_NO = "22А";
    private static final String SAMPLE_LOCATION_NOTE = "Дзвоніть за 10 хв";

    private static MasterSearchResult sampleMasterResult() {
        return new MasterSearchResult(
                UUID.randomUUID(),
                "Olha",
                "Master",
                "Київ",
                "Голосіївський район",
                4.6,
                17,
                null,                               // avatarUrl
                new BigDecimal("250.00"),           // minEffectivePrice
                new BigDecimal("400.00"),           // priceMax (a genuine range: > min)
                List.of("Манікюр", "Педикюр"),      // serviceNames
                SAMPLE_STREET,                       // street (auth-gated)
                SAMPLE_BUILDING_NO,                  // buildingNo (auth-gated)
                SAMPLE_LOCATION_NOTE,                // locationNote (auth-gated)
                List.of()                            // matchedServiceNames (no service filter)
        );
    }

    private static SalonSearchResult sampleSalonResult() {
        return new SalonSearchResult(
                UUID.randomUUID(),
                "Salon Beautica",
                "Львів",
                null,                               // districtLabel
                null,                               // avatarUrl
                new BigDecimal("150.00"),           // priceMin
                new BigDecimal("600.00"),           // priceMax
                List.of("Стрижка", "Фарбування"),   // serviceNames (never null)
                SAMPLE_STREET,                       // street (auth-gated)
                SAMPLE_BUILDING_NO,                  // buildingNo (auth-gated)
                SAMPLE_LOCATION_NOTE,                // locationNote (auth-gated)
                List.of()                            // matchedServiceNames (no service filter)
        );
    }

    // ── GET /api/v1/search/masters ───────────────────────────────────────────

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 without authentication (public)")
    void should_return200_when_publicMasterSearch() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {}?location.cityId=<uuid> without auth — must be 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("location.cityId", UUID.randomUUID().toString())
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when every filter param is provided")
    void should_return200_when_allSearchFiltersProvided() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with location.cityId/districtId/category/min+maxPrice/minRating — must be 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("location.cityId", UUID.randomUUID().toString())
                        .param("location.districtId", UUID.randomUUID().toString())
                        .param("category", "MANICURE")
                        .param("minPrice", "100.00")
                        .param("maxPrice", "999.99")
                        .param("minRating", "4.0")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when page is negative (validates @PositiveOrZero)")
    void should_return400_when_negativePage() throws Exception {
        log.debug("Act: GET {} with page=-1 — must trigger Bean Validation and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "-1")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when location.cityId is not a valid UUID (generic 400, no surface leak); "
            + "Phase 331 audit — the GlobalExceptionHandler typeMismatch genericization applies to EVERY "
            + "@ModelAttribute endpoint, not only /search/suggestions, so this pins the raw value is never echoed here too")
    void should_return400_when_locationCityIdMalformed() throws Exception {
        log.debug("Act: GET {} with location.cityId=not-a-uuid — binder must reject with a generic 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("location.cityId", "not-a-uuid")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(
                        containsString("not-a-uuid"))))
                .andExpect(jsonPath("$.errors['location.cityId']").value(org.hamcrest.Matchers.not(
                        containsString("not-a-uuid"))));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when ?size exceeds 100 (@Max enforcement)")
    void should_return400_when_sizeExceedsMax() throws Exception {
        log.debug("Act: GET {} with size=101 — must fail @Max(100) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "101")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when ?page exceeds 500 (tightened cap in Phase 6.5)")
    void should_return400_when_pageExceedsTightenedCap() throws Exception {
        log.debug("Act: GET {} with page=501 — must fail @Max(500) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "501")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    // ── Boundary matrix: page / size @Max + @Positive/@PositiveOrZero edges ───

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when ?size is exactly 100 (at @Max ceiling, accepted)")
    void should_return200_when_sizeAtMaxCeiling() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 100), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with size=100 — exactly at @Max(100), must be accepted (200)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "100")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when ?size is exactly 1 (at @Positive lower edge, accepted)")
    void should_return200_when_sizeAtPositiveLowerEdge() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 1), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with size=1 — lowest @Positive value, must be accepted (200)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when ?page is the LAST page inside the 10000-result window (page=499, size=20)")
    void should_return200_when_pageAtResultWindowCeiling() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(499, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        // 499 * 20 + 20 == 10 000 — exactly ON the SearchResultWindow bound, so accepted.
        log.debug("Act: GET {} with page=499&size=20 — offset+size == 10000, must be accepted (200)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "499")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when page*size exceeds the 10000-result window (page=500, size=20)")
    void should_return400_when_pageAndSizeExceedResultWindow() throws Exception {
        // Both fields are individually legal (page <= @Max(500), size <= @Max(100)); it is the
        // PRODUCT that is rejected — 500 * 20 + 20 == 10 020 > 10 000. Must be a 400 in the
        // standard envelope, never a silent clamp to a 200 (see SearchResultWindow).
        log.debug("Act: GET {} with page=500&size=20 — offset+size == 10020, must be rejected (400)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "500")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when page*size exceeds the window at the size ceiling (page=100, size=100)")
    void should_return400_when_resultWindowExceededAtSizeCeiling() throws Exception {
        // 100 * 100 + 100 == 10 100 > 10 000. page=100 is far below @Max(500), so only the
        // product check can reject this — the per-field caps cannot.
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "100")
                        .param("size", "100")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when ?page=500 stays inside the window at size=1 (product, not ordinal, is the bound)")
    void should_return200_when_pageAtOrdinalCeilingButInsideWindow() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(500, 1), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        // 500 * 1 + 1 == 501, well inside the window — proves the window is enforced on the
        // PRODUCT and page's @Max(500) was not simply lowered.
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "500")
                        .param("size", "1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    // ── Boundary matrix: minPrice / maxPrice negative + precision (@DecimalMin / @Digits) ──

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when minPrice is negative (@DecimalMin(0))")
    void should_return400_when_minPriceNegative() throws Exception {
        log.debug("Act: GET {} with minPrice=-0.01 — must fail @DecimalMin(0) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "-0.01")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when maxPrice is negative (@DecimalMin(0))")
    void should_return400_when_maxPriceNegative() throws Exception {
        log.debug("Act: GET {} with maxPrice=-1 — must fail @DecimalMin(0) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("maxPrice", "-1")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when minPrice has excess fraction digits (compact ctor rounds to scale 2 before @Digits)")
    void should_return200_when_minPriceFractionRoundedToScale2() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with minPrice=1700.0000000000002 — float-slider artifact, must round to 1700.00 and return 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "1700.0000000000002")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when minPrice has 9 integer digits (@Digits integer=8)")
    void should_return400_when_minPriceExceedsIntegerPrecision() throws Exception {
        log.debug("Act: GET {} with minPrice=123456789 (9 int digits) — must fail @Digits(integer=8) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "123456789")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when minPrice has exactly 8 integer + 2 fraction digits (at @Digits ceiling)")
    void should_return200_when_minPriceAtDigitsCeiling() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with minPrice=12345678.90 — exactly NUMERIC(10,2), must be accepted (200)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "12345678.90")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when maxPrice has excess fraction digits (compact ctor rounds to scale 2 before @Digits)")
    void should_return200_when_maxPriceFractionRoundedToScale2() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        // The exact prod artifact from the mobile float price slider, mirrored on the
        // MAX bound. Pre-fix (no compact ctor) the 13-fraction-digit value trips
        // @Digits(fraction=2) → spurious 400; post-fix it rounds to 1700.00 → 200.
        log.debug("Act: GET {} with maxPrice=1700.0000000000002 — float-slider artifact, must round to 1700.00 and return 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("maxPrice", "1700.0000000000002")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when both price bounds round HALF_UP into the same scale-2 bucket (cross-field guard not tripped by raw values)")
    void should_return200_when_priceBoundsRoundHalfUpAndRangeStaysValid() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        // RAW minPrice (99.014) > RAW maxPrice (99.006): a pre-fix DTO would 400 on
        // @AssertTrue (min > max) AND on @Digits (3 fraction digits). The compact ctor
        // rounds BOTH HALF_UP into 99.01 (99.006 rounds UP, 99.014 rounds down), so the
        // cross-field guard sees 99.01 <= 99.01 → valid → 200. This pins ordering:
        // rounding happens before @Digits AND before @AssertTrue.
        log.debug("Act: GET {} with minPrice=99.014 & maxPrice=99.006 — both round HALF_UP to 99.01, range must stay valid → 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "99.014")
                        .param("maxPrice", "99.006")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when maxPrice rounds to 9 integer digits (magnitude guard survives rounding)")
    void should_return400_when_maxPriceRoundsToNineIntegerDigits() throws Exception {
        // Rounding collapses only excess FRACTION digits — it must never relax the
        // 8-integer-digit cap. 123456789.0000002 rounds to 123456789.00 (9 integer
        // digits) and still fails @Digits(integer=8) → 400.
        log.debug("Act: GET {} with maxPrice=123456789.0000002 — rounds to 9 int digits, must still fail @Digits(integer=8) → 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("maxPrice", "123456789.0000002")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when sub-half-cent negative minPrice rounds to 0.00 (intended benign edge)")
    void should_return200_when_subHalfCentNegativeMinPriceRoundsToZero() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        // Documented benign edge (accepted by security): a sub-half-cent negative
        // (|value| < 0.005) rounds HALF_UP to 0.00, which satisfies @DecimalMin(0) → 200.
        // This is NOT a negative-bypass: -0.01 (>= half a cent) still rounds to -0.01
        // and is rejected by should_return400_when_minPriceNegative.
        log.debug("Act: GET {} with minPrice=-0.001 — rounds to 0.00, intended benign edge → 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "-0.001")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    // ── Boundary matrix: minRating range 0.0..5.0 (@DecimalMin / @DecimalMax) ──

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when minRating is exactly 0.0 (at @DecimalMin lower edge)")
    void should_return200_when_minRatingAtLowerEdge() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with minRating=0.0 — exactly at @DecimalMin(0.0), must be accepted (200)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minRating", "0.0")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when minRating is exactly 5.0 (at @DecimalMax upper edge)")
    void should_return200_when_minRatingAtUpperEdge() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        log.debug("Act: GET {} with minRating=5.0 — exactly at @DecimalMax(5.0), must be accepted (200)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minRating", "5.0")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when minRating has excess fraction digits (compact ctor rounds to scale 2 before @Digits)")
    void should_return200_when_minRatingFractionRoundedToScale2() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        // Rating slider artifact mirroring the price case: 4.7000000000001 (13 fraction
        // digits) would trip @Digits(integer=1, fraction=2) pre-fix; the compact ctor
        // rounds it to 4.70 (still within 0.00–5.00) → 200.
        log.debug("Act: GET {} with minRating=4.7000000000001 — float artifact, must round to 4.70 and return 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minRating", "4.7000000000001")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when minRating exceeds 5.0 (@DecimalMax upper bound)")
    void should_return400_when_minRatingAboveUpperBound() throws Exception {
        log.debug("Act: GET {} with minRating=5.01 — must fail @DecimalMax(5.0) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minRating", "5.01")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when minRating is negative (@DecimalMin lower bound)")
    void should_return400_when_minRatingNegative() throws Exception {
        log.debug("Act: GET {} with minRating=-0.01 — must fail @DecimalMin(0.0) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minRating", "-0.01")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── salon minRating (phase 756 D4): same edges as the masters ────────────

    @ParameterizedTest(name = "GET /search/salons?minRating={0} → 200")
    @ValueSource(strings = {"0.0", "4.0", "5.0", "4.7000000000001"})
    void should_return200_when_salonMinRatingIsAccepted(String minRating) throws Exception {
        Page<SalonSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchSalons(any(), any(Pageable.class))).thenReturn(empty);

        mockMvc.perform(get(SALONS_URL)
                        .param("minRating", minRating)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @ParameterizedTest(name = "GET /search/salons?minRating={0} → 400")
    @ValueSource(strings = {"5.01", "-0.01", "abc"})
    void should_return400_when_salonMinRatingIsInvalid(String minRating) throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("minRating", minRating)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — paginated envelope is present in response JSON")
    void should_returnPaginatedResponse_when_resultPageReturned() throws Exception {
        MasterSearchResult one = sampleMasterResult();
        MasterSearchResult two = sampleMasterResult();
        // PageImpl clamps total when pageable.offset + pageSize > total on the last page,
        // so we use a small pageSize (2) to keep total=7 honored: offset(0)+pageSize(2) <= 7.
        Page<MasterSearchResult> page = new PageImpl<>(List.of(one, two), PageRequest.of(0, 2), 7L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        log.debug("Act: GET {} expecting PageResponse envelope (data/page/size/totalElements/totalPages)", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "2")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.data").isArray())
                .andExpect(jsonPath("$.data.data.length()").value(2))
                .andExpect(jsonPath("$.data.page").value(0))
                .andExpect(jsonPath("$.data.size").value(2))
                .andExpect(jsonPath("$.data.totalElements").value(7))
                .andExpect(jsonPath("$.data.totalPages").value(4));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — response must not contain userId (internal UUID must not leak to anonymous callers)")
    void should_not_expose_userId_in_publicMasterSearchResponse() throws Exception {
        MasterSearchResult result = sampleMasterResult();
        Page<MasterSearchResult> page = new PageImpl<>(List.of(result), PageRequest.of(0, 20), 1L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[*].userId").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when minPrice exceeds maxPrice (DTO @AssertTrue fires before @Cacheable)")
    void should_return400_when_minPriceExceedsMaxPrice() throws Exception {
        // No service stub — the @AssertTrue on MasterSearchRequest fires at MVC
        // argument-resolution time, before @Cacheable intercepts, so the mock
        // service is never called. Verifying this is the whole point of the fix:
        // the guard must work on cached paths too.
        log.debug("Act: GET {} with minPrice=500 > maxPrice=100 — DTO @AssertTrue must reject with 400 before service", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "500.00")
                        .param("maxPrice", "100.00")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 even on cached pages when minPrice exceeds maxPrice")
    void should_returnBadRequest_when_minPriceExceedsMaxPrice_cachedPath() throws Exception {
        // Arrange: warm the cache with a valid page-0 request.
        Page<MasterSearchResult> validPage = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(MasterSearchRequest.class), any(Pageable.class)))
                .thenReturn(validPage);

        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "100.00")
                        .param("maxPrice", "500.00")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());

        // Act: send an invalid range for the same page-0 (which @Cacheable would
        // otherwise serve from cache). The @AssertTrue on MasterSearchRequest fires
        // at argument-resolution, before @Cacheable, so this must be 400 — not a
        // cached 200 from the previous valid request.
        log.debug("Act: GET {} with minPrice=999 > maxPrice=1 on cached page-0 — must be 400, not a cached 200", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("minPrice", "999.00")
                        .param("maxPrice", "1.00")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── GET /api/v1/search/salons ───────────────────────────────────────────────────

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 without authentication (public)")
    void should_return200_when_publicSalonSearch() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(sampleSalonResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        log.debug("Act: GET {}?location.cityId=<uuid> without auth — must be 200", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("location.cityId", UUID.randomUUID().toString())
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.totalElements").value(1));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when page is negative (validates @PositiveOrZero)")
    void should_return400_when_negativePage_forSalonSearch() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "-1")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when ?size exceeds 100 (@Max enforcement)")
    void should_return400_when_sizeExceedsMax_forSalonSearch() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "0")
                        .param("size", "101")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when ?page exceeds 500 (tightened cap)")
    void should_return400_when_pageExceedsTightenedCap_forSalonSearch() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "501")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when ?size is exactly 100 (at @Max ceiling, accepted)")
    void should_return200_when_sizeAtMaxCeiling_forSalonSearch() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(), PageRequest.of(0, 100), 0L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        log.debug("Act: GET {} with size=100 — exactly at @Max(100), must be accepted (200)", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "0")
                        .param("size", "100")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when ?page is the LAST page inside the 10000-result window (page=499, size=20)")
    void should_return200_when_pageAtResultWindowCeiling_forSalonSearch() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(), PageRequest.of(499, 20), 0L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        log.debug("Act: GET {} with page=499&size=20 — offset+size == 10000, must be accepted (200)", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "499")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when page*size exceeds the 10000-result window (page=500, size=20)")
    void should_return400_when_pageAndSizeExceedResultWindow_forSalonSearch() throws Exception {
        // Mirrors the master boundary — the salon path is the more expensive of the two
        // (correlated q EXISTS), so the window matters at least as much here.
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "500")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when page*size exceeds the window at the size ceiling (page=100, size=100)")
    void should_return400_when_resultWindowExceededAtSizeCeiling_forSalonSearch() throws Exception {
        // Salon parity for the master-side case: page=100 is far below @Max(500), so only
        // the PRODUCT check can reject 100 * 100 + 100 == 10 100.
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "100")
                        .param("size", "100")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when ?page=500 stays inside the window at size=1 (product, not ordinal, is the bound)")
    void should_return200_when_pageAtOrdinalCeilingButInsideWindow_forSalonSearch() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(), PageRequest.of(500, 1), 0L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class)))
                .thenReturn(page);

        // 500 * 1 + 1 == 501, far inside the window. If the bound were on the page
        // ORDINAL rather than the product this would 400 — it must not.
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "500")
                        .param("size", "1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    // ── result window — the ERROR KEY and the no-clamp guarantee ───────────────
    //
    // The boundary matrix above asserts status codes only. Two properties were
    // unpinned: WHICH constraint rejected the request (a page=500&size=20 rejection
    // would look identical if it came from the page @Max, so the tests could not tell
    // the product bound from the ordinal one), and that an over-window request is
    // never quietly served from a clamped page.

    @Test
    @DisplayName("GET /api/v1/search/masters — the over-window 400 names the withinResultWindow constraint in the standard envelope")
    void should_reportWithinResultWindowErrorKey_when_masterRequestExceedsWindow() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "100")
                        .param("size", "100")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                // The @AssertTrue property name — this is what distinguishes the PRODUCT
                // bound from the per-field @Max(500)/@Max(100) caps, both of which pass here.
                .andExpect(jsonPath("$.errors.withinResultWindow").exists())
                .andExpect(jsonPath("$.errors.withinResultWindow").value(
                        containsString("10000")))
                .andExpect(jsonPath("$.errors.page").doesNotExist())
                .andExpect(jsonPath("$.errors.size").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — the over-window 400 names the withinResultWindow constraint too")
    void should_reportWithinResultWindowErrorKey_when_salonRequestExceedsWindow() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "100")
                        .param("size", "100")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errors.withinResultWindow").exists());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — an over-window request is REJECTED, never clamped: the service is not invoked at all")
    void should_notInvokeService_when_masterRequestExceedsWindow() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "500")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());

        // A silent clamp would return HTTP 200 with a page the caller never asked for,
        // so a client paging forward would see a full page, believe more pages exist and
        // loop. Validation must reject BEFORE the search runs.
        verify(searchService, never()).searchMasters(any(), any(Pageable.class));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — an over-window request is REJECTED, never clamped: the service is not invoked at all")
    void should_notInvokeService_when_salonRequestExceedsWindow() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "500")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());

        verify(searchService, never()).searchSalons(any(SalonSearchRequest.class), any(Pageable.class));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when ?size is zero (@Positive lower bound)")
    void should_return400_when_sizeIsZero_forSalonSearch() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("page", "0")
                        .param("size", "0")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when ?size is zero (@Positive lower bound)")
    void should_return400_when_sizeIsZero() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "0")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 with default paging when page and size are absent")
    void should_return200_with_defaultPaging_when_pageAndSizeAbsentFromRequest() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        mockMvc.perform(get(MASTERS_URL)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    // ── q / sort / serviceNames (Phase — search contract additions) ──────────

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when q and a valid sort are supplied (binds q + enum)")
    void should_return200_when_qAndSortProvided() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        mockMvc.perform(get(MASTERS_URL)
                        .param("q", "Olena")
                        .param("sort", "PRICE_ASC")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when sort is not in the allow-list (enum bind fails → generic 400)")
    void should_return400_when_unknownSort() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        .param("sort", "DROP_TABLE")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when q contains a control character (@Pattern)")
    void should_return400_when_qHasControlChar() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        // A real control character (BEL) is the ONLY character class the
                        // relaxed @Pattern still rejects.
                        .param("q", "abc" + (char) 7 + "def")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when q contains a Ukrainian apostrophe (the U+0027 ban was a real bug: В'ячеслав, Мар'яна)")
    void should_return200_when_qContainsUkrainianApostrophe() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        mockMvc.perform(get(MASTERS_URL)
                        .param("q", "В'ячеслав")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when q contains angle brackets / quotes: they are bound as a JDBC parameter, never interpolated or reflected into HTML")
    void should_return200_when_qHasHtmlSpecialCharacters() throws Exception {
        // The former @Pattern banned < > " ' as a "SQL-injection defence". It
        // bought nothing (q is bound as :q0…:q3 and the response is JSON) while
        // rejecting every Ukrainian apostrophe name, so the ban was removed.
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        mockMvc.perform(get(MASTERS_URL)
                        .param("q", "<script>")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 + empty page + the frozen Ukrainian helper message when q is below the 3-character floor")
    void should_return200WithHelperMessage_when_qBelowMinimumLength() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        .param("q", "Ру")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Введіть щонайменше 3 символи"))
                .andExpect(jsonPath("$.data.totalElements").value(0))
                .andExpect(jsonPath("$.data.data").isEmpty());

        // The search is never executed — the answer is known at the boundary.
        verify(searchService, never()).searchMasters(any(), any(Pageable.class));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when q exceeds 100 characters (@Size)")
    void should_return400_when_qTooLong() throws Exception {
        mockMvc.perform(get(MASTERS_URL)
                        .param("q", "a".repeat(101))
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — serviceNames array is present in the result DTO")
    void should_exposeServiceNames_inMasterSearchResponse() throws Exception {
        Page<MasterSearchResult> page = new PageImpl<>(
                List.of(sampleMasterResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].serviceNames").isArray())
                .andExpect(jsonPath("$.data.data[0].serviceNames[0]").value("Манікюр"));
    }

    // ── priceMax semantics (FIXED vs RANGE discriminator) ────────────────────

    @Test
    @DisplayName("GET /api/v1/search/masters — priceMax is present in the result DTO and exceeds minEffectivePrice for a range master")
    void should_exposePriceMax_aboveMin_forRangeMaster() throws Exception {
        // sampleMasterResult() seeds min=250.00, priceMax=400.00 — a genuine range.
        Page<MasterSearchResult> page = new PageImpl<>(
                List.of(sampleMasterResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].minEffectivePrice").value(250.00))
                .andExpect(jsonPath("$.data.data[0].priceMax").value(400.00));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — priceMax equals minEffectivePrice for a single FIXED-price master")
    void should_returnEqualPriceMaxAndMin_forFixedPriceMaster() throws Exception {
        MasterSearchResult fixed = new MasterSearchResult(
                UUID.randomUUID(), "Iryna", "Fixed", "Київ", null,
                4.9, 5, null,
                new BigDecimal("300.00"),   // minEffectivePrice
                new BigDecimal("300.00"),   // priceMax == min → FIXED single price
                List.of("Манікюр"),
                SAMPLE_STREET, SAMPLE_BUILDING_NO, SAMPLE_LOCATION_NOTE,
                List.of());
        Page<MasterSearchResult> page = new PageImpl<>(List.of(fixed), PageRequest.of(0, 20), 1L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].minEffectivePrice").value(300.00))
                .andExpect(jsonPath("$.data.data[0].priceMax").value(300.00));
    }

    // ── AUTH-GATE street address (security regression guard, pins SearchController.java:157) ─
    //
    // The mocked SearchService always returns a result WITH street + buildingNo
    // populated (the cache always holds the full object). The controller's
    // isAuthenticated() gate decides whether the per-request strip runs. These
    // four tests pin the exact behaviour so a future refactor to
    // `auth.isAuthenticated()` (which is TRUE for an AnonymousAuthenticationToken)
    // can never silently start leaking masters'/salons' home addresses to anon.

    @Test
    @DisplayName("GET /api/v1/search/masters — ANONYMOUS caller gets street, buildingNo AND locationNote nulled (no address leak)")
    void should_stripStreetAddress_forMasters_when_anonymous() throws Exception {
        Page<MasterSearchResult> page = new PageImpl<>(
                List.of(sampleMasterResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        // No authentication() post-processor → the test SecurityFilterChain admits
        // the request as anonymous (AnonymousAuthenticationToken), so the strip fires.
        mockMvc.perform(get(MASTERS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].street").value((Object) null))
                .andExpect(jsonPath("$.data.data[0].buildingNo").value((Object) null))
                .andExpect(jsonPath("$.data.data[0].locationNote").value((Object) null))
                // public locality labels must still be visible to anonymous callers
                .andExpect(jsonPath("$.data.data[0].cityLabel").value("Київ"));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — AUTHENTICATED caller gets street, buildingNo AND locationNote populated")
    void should_returnStreetAddress_forMasters_when_authenticated() throws Exception {
        Page<MasterSearchResult> page = new PageImpl<>(
                List.of(sampleMasterResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(MASTERS_URL)
                        .with(authentication(authenticatedClient()))
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].street").value(SAMPLE_STREET))
                .andExpect(jsonPath("$.data.data[0].buildingNo").value(SAMPLE_BUILDING_NO))
                .andExpect(jsonPath("$.data.data[0].locationNote").value(SAMPLE_LOCATION_NOTE));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — ANONYMOUS caller gets street, buildingNo AND locationNote nulled (no address leak)")
    void should_stripStreetAddress_forSalons_when_anonymous() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(
                List.of(sampleSalonResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(SALONS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].street").value((Object) null))
                .andExpect(jsonPath("$.data.data[0].buildingNo").value((Object) null))
                .andExpect(jsonPath("$.data.data[0].locationNote").value((Object) null))
                .andExpect(jsonPath("$.data.data[0].cityLabel").value("Львів"));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — AUTHENTICATED caller gets street, buildingNo AND locationNote populated")
    void should_returnStreetAddress_forSalons_when_authenticated() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(
                List.of(sampleSalonResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(SALONS_URL)
                        .with(authentication(authenticatedClient()))
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].street").value(SAMPLE_STREET))
                .andExpect(jsonPath("$.data.data[0].buildingNo").value(SAMPLE_BUILDING_NO))
                .andExpect(jsonPath("$.data.data[0].locationNote").value(SAMPLE_LOCATION_NOTE));
    }

    // ── salon serviceNames contract (never null) ─────────────────────────────

    @Test
    @DisplayName("GET /api/v1/search/salons — serviceNames is a present array for a salon with priced services")
    void should_exposeServiceNames_inSalonSearchResponse() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(
                List.of(sampleSalonResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(SALONS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].serviceNames").isArray())
                .andExpect(jsonPath("$.data.data[0].serviceNames.length()").value(2))
                .andExpect(jsonPath("$.data.data[0].serviceNames[0]").value("Стрижка"));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — serviceNames serialises as [] (never null) for a salon with no services")
    void should_serialiseEmptyServiceNames_asArray_forSalonWithNoServices() throws Exception {
        SalonSearchResult noServices = new SalonSearchResult(
                UUID.randomUUID(), "Empty Salon", "Київ", null, null,
                null, null,                 // priceMin / priceMax null
                List.of(),                  // serviceNames empty (never null per the contract)
                null, null, null,           // street / buildingNo / locationNote
                List.of());                 // matchedServiceNames (no service filter)
        Page<SalonSearchResult> page = new PageImpl<>(List.of(noServices), PageRequest.of(0, 20), 1L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(SALONS_URL)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].serviceNames").isArray())
                .andExpect(jsonPath("$.data.data[0].serviceNames.length()").value(0));
    }

    /**
     * Builds a non-anonymous {@link org.springframework.security.core.Authentication}
     * for the authenticated-caller auth-gate tests. A
     * {@link org.springframework.security.authentication.UsernamePasswordAuthenticationToken}
     * with authorities is authenticated AND is NOT an
     * {@link org.springframework.security.authentication.AnonymousAuthenticationToken},
     * so {@code SearchController.isAuthenticated()} returns {@code true} and the
     * street-address strip is skipped.
     */
    private static org.springframework.security.core.Authentication authenticatedClient() {
        return new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "client@test.com",
                "n/a",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_CLIENT")));
    }

    // ── salon q / sort / price filter binding ────────────────────────────────

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when q, sort and price band are supplied")
    void should_return200_when_salonQSortPriceProvided() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(
                List.of(sampleSalonResult()), PageRequest.of(0, 20), 1L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        mockMvc.perform(get(SALONS_URL)
                        .param("q", "Glow")
                        .param("sort", "PRICE_DESC")
                        .param("minPrice", "100.00")
                        .param("maxPrice", "500.00")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when minPrice exceeds maxPrice (@AssertTrue)")
    void should_return400_when_salonMinPriceExceedsMaxPrice() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("minPrice", "500.00")
                        .param("maxPrice", "100.00")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when minPrice is negative (@DecimalMin)")
    void should_return400_when_salonMinPriceNegative() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("minPrice", "-1")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when minPrice has excess fraction digits (compact ctor rounds to scale 2 before @Digits)")
    void should_return200_when_salonMinPriceFractionRoundedToScale2() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        // Salon parity for the prod float-slider artifact on the MIN bound.
        log.debug("Act: GET {} with minPrice=1700.0000000000002 — must round to 1700.00 and return 200", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("minPrice", "1700.0000000000002")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when maxPrice has excess fraction digits (compact ctor rounds to scale 2 before @Digits)")
    void should_return200_when_salonMaxPriceFractionRoundedToScale2() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        // The exact prod artifact, mirrored on the salon MAX bound.
        log.debug("Act: GET {} with maxPrice=1700.0000000000002 — must round to 1700.00 and return 200", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("maxPrice", "1700.0000000000002")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 200 when both price bounds round HALF_UP into the same scale-2 bucket (cross-field guard not tripped by raw values)")
    void should_return200_when_salonPriceBoundsRoundHalfUpAndRangeStaysValid() throws Exception {
        Page<SalonSearchResult> page = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(page);

        // RAW minPrice (99.014) > RAW maxPrice (99.006) — both round HALF_UP to 99.01,
        // so the cross-field @AssertTrue sees a valid range. Pre-fix this 400s on both
        // @Digits (3 fraction digits) and @AssertTrue (raw min > raw max).
        log.debug("Act: GET {} with minPrice=99.014 & maxPrice=99.006 — both round HALF_UP to 99.01, range must stay valid → 200", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("minPrice", "99.014")
                        .param("maxPrice", "99.006")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when maxPrice rounds to 9 integer digits (magnitude guard survives rounding)")
    void should_return400_when_salonMaxPriceRoundsToNineIntegerDigits() throws Exception {
        log.debug("Act: GET {} with maxPrice=123456789.0000002 — rounds to 9 int digits, must still fail @Digits(integer=8) → 400", SALONS_URL);
        mockMvc.perform(get(SALONS_URL)
                        .param("maxPrice", "123456789.0000002")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── serviceTypeSlugs validation (Phase 20.1–20.2 — @Size limit + @Pattern) ─

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when serviceTypeSlugs exceeds the 20-entry limit (@Size(max=20))")
    void should_return400_when_serviceTypeSlugsExceedLimit() throws Exception {
        String[] slugs = new String[21];
        for (int i = 0; i < slugs.length; i++) {
            slugs[i] = "slug-" + i;   // each individually pattern-valid; the LIST size is the violation
        }
        log.debug("Act: GET {} with 21 serviceTypeSlugs — must fail @Size(max=20) and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("serviceTypeSlugs", slugs)
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 400 when a serviceTypeSlug violates the lowercase-hyphenated @Pattern")
    void should_return400_when_serviceTypeSlugViolatesPattern() throws Exception {
        log.debug("Act: GET {} with serviceTypeSlugs=Not_A_Slug — must fail the slug @Pattern and return 400", MASTERS_URL);
        mockMvc.perform(get(MASTERS_URL)
                        .param("serviceTypeSlugs", "Not_A_Slug")   // upper-case + underscore → invalid
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — 400 when a serviceTypeSlug violates the lowercase-hyphenated @Pattern (salon parity)")
    void should_return400_when_salonServiceTypeSlugViolatesPattern() throws Exception {
        mockMvc.perform(get(SALONS_URL)
                        .param("serviceTypeSlugs", "Bad Slug!")   // space + bang → invalid
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — 200 when serviceTypeSlugs holds valid lowercase-hyphenated slugs (binds the list)")
    void should_return200_when_serviceTypeSlugsValid() throws Exception {
        Page<MasterSearchResult> empty = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0L);
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(empty);

        mockMvc.perform(get(MASTERS_URL)
                        .param("serviceTypeSlugs", "hair-treatment-keratin", "injection-mesotherapy")
                        .param("page", "0")
                        .param("size", "20")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    // ── isFavorite — per-caller, post-cache, one batched query per page ──────

    private static org.springframework.security.core.Authentication clientWithId(UUID clientId) {
        var token = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "client@test.com", "n/a",
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_CLIENT")));
        token.setDetails(clientId);
        return token;
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — CLIENT: isFavorite flags the page from ONE batched favourites query")
    void should_flagFavoritedMastersWithOneQuery_when_clientSearches() throws Exception {
        UUID clientId = UUID.randomUUID();
        MasterSearchResult favorited = sampleMasterResult();
        MasterSearchResult other = sampleMasterResult();
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(
                new PageImpl<>(List.of(favorited, other), PageRequest.of(0, 20), 2L));
        when(favoriteRepository.findFavoritedTargetIds(
                clientId, FavoriteTargetType.MASTER, List.of(favorited.masterId(), other.masterId())))
                .thenReturn(java.util.Set.of(favorited.masterId()));

        mockMvc.perform(get(MASTERS_URL)
                        .with(authentication(clientWithId(clientId)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].isFavorite").value(true))
                .andExpect(jsonPath("$.data.data[1].isFavorite").value(false));

        verify(favoriteRepository, times(1)).findFavoritedTargetIds(any(), any(), any());
        verifyNoMoreInteractions(favoriteRepository);
    }

    @Test
    @DisplayName("GET /api/v1/search/salons — CLIENT: isFavorite flags the page from ONE batched favourites query")
    void should_flagFavoritedSalonsWithOneQuery_when_clientSearches() throws Exception {
        UUID clientId = UUID.randomUUID();
        SalonSearchResult favorited = sampleSalonResult();
        SalonSearchResult other = sampleSalonResult();
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(
                new PageImpl<>(List.of(favorited, other), PageRequest.of(0, 20), 2L));
        when(favoriteRepository.findFavoritedTargetIds(
                clientId, FavoriteTargetType.SALON, List.of(favorited.salonId(), other.salonId())))
                .thenReturn(java.util.Set.of(other.salonId()));

        mockMvc.perform(get(SALONS_URL)
                        .with(authentication(clientWithId(clientId)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].isFavorite").value(false))
                .andExpect(jsonPath("$.data.data[1].isFavorite").value(true));

        verify(favoriteRepository, times(1)).findFavoritedTargetIds(any(), any(), any());
        verifyNoMoreInteractions(favoriteRepository);
    }

    @Test
    @DisplayName("GET /api/v1/search/masters — anonymous: isFavorite=false on every card, no favourites query")
    void should_returnIsFavoriteFalse_when_anonymousSearchesMasters() throws Exception {
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(
                new PageImpl<>(List.of(sampleMasterResult()), PageRequest.of(0, 20), 1L));

        mockMvc.perform(get(MASTERS_URL).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.data[0].isFavorite").value(false));

        verifyNoInteractions(favoriteRepository);
    }

    @Test
    @DisplayName("GET /api/v1/search/masters + /salons — per-viewer body: Cache-Control: no-store and Vary: Authorization")
    void should_setNoStoreAndVaryAuthorization_when_searching() throws Exception {
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(
                new PageImpl<>(List.of(sampleMasterResult()), PageRequest.of(0, 20), 1L));
        when(searchService.searchSalons(any(SalonSearchRequest.class), any(Pageable.class))).thenReturn(
                new PageImpl<>(List.of(sampleSalonResult()), PageRequest.of(0, 20), 1L));

        for (String url : List.of(MASTERS_URL, SALONS_URL)) {
            mockMvc.perform(get(url).accept(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().stringValues("Vary", hasItem(
                            containsString("Authorization"))));
        }
    }
}
