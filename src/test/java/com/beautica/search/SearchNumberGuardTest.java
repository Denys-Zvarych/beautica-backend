package com.beautica.search;

import com.beautica.auth.JwtAuthenticationFilter;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.config.BookingSmsProperties;
import com.beautica.config.WebMvcTestSupport;
import com.beautica.favorite.repository.FavoriteRepository;
import com.beautica.favorite.service.ProviderFavoriteDecorator;
import com.beautica.media.service.ProviderPhotoDecorator;
import com.beautica.search.controller.SearchController;
import com.beautica.search.service.DatedSearchLimiter;
import com.beautica.search.service.DatedSearchService;
import com.beautica.search.service.SearchPeriodResolver;
import com.beautica.search.service.SearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The anonymous search decimals are rounded before validation: a huge exponent must be answered at once, never
 * expanded into its digits. The salon {@code minRating} cases are in {@code SalonSearchRequestTest}.
 */
@WebMvcTest(SearchController.class)
@TestPropertySource(properties = "app.frontend.base-url=http://localhost:3000")
@Import({WebMvcTestSupport.class, GlobalExceptionHandler.class, ProviderFavoriteDecorator.class})
class SearchNumberGuardTest {

    private static final String MASTERS = "/api/v1/search/masters";
    private static final String SALONS = "/api/v1/search/salons";
    private static final Duration LIMIT = Duration.ofSeconds(1);

    @TestConfiguration
    static class SecurityConfig {

        @Bean
        SearchPeriodResolver searchPeriodResolver() {
            return new SearchPeriodResolver(
                    Clock.fixed(Instant.parse("2027-03-01T08:00:00Z"), ZoneOffset.UTC),
                    new BookingSmsProperties());
        }

        @Bean
        SecurityFilterChain testSecurityFilterChain(HttpSecurity http, JwtAuthenticationFilter jwtFilter)
                throws Exception {
            return http
                    .csrf(csrf -> csrf.disable())
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                    .build();
        }
    }

    @Autowired private MockMvc mockMvc;

    @MockitoBean private SearchService searchService;
    @MockitoBean private DatedSearchService datedSearchService;
    @MockitoBean private DatedSearchLimiter datedSearchLimiter;
    @MockitoBean private FavoriteRepository favoriteRepository;
    @MockitoBean private JwtTokenProvider jwtTokenProvider;
    @MockitoBean private ProviderPhotoDecorator providerPhotoDecorator;

    @BeforeEach
    void setUp() throws Exception {
        when(searchService.searchMasters(any(), any(Pageable.class))).thenReturn(Page.empty());
        when(searchService.searchSalons(any(), any(Pageable.class))).thenReturn(Page.empty());
        when(providerPhotoDecorator.decorateMasters(anyList())).thenReturn(List.of());
        when(providerPhotoDecorator.decorateSalons(anyList())).thenReturn(List.of());
        // first request pays for the dispatcher and validator start-up, outside the timed limit
        mockMvc.perform(get(MASTERS).param("minPrice", "x"));
        mockMvc.perform(get(SALONS).param("minPrice", "x"));
    }

    private static Stream<Arguments> params() {
        return Stream.of(
                Arguments.of(MASTERS, "minPrice"), Arguments.of(MASTERS, "maxPrice"),
                Arguments.of(MASTERS, "minRating"), Arguments.of(SALONS, "minPrice"),
                Arguments.of(SALONS, "maxPrice"));
    }

    private static Stream<Arguments> absurd() {
        return params().flatMap(p -> Stream.of("1e50000000", "1e-50000000", "1e2147483647", "-1e50000000")
                .map(value -> Arguments.of(p.get()[0], p.get()[1], value)));
    }

    private static Stream<Arguments> zeros() {
        return params().flatMap(p -> Stream.of("0e50000000", "0e2147483647", "0e-2147483647")
                .map(value -> Arguments.of(p.get()[0], p.get()[1], value)));
    }

    @ParameterizedTest(name = "{0}?{1}={2} is 400")
    @MethodSource("absurd")
    void should_return400Fast_when_numberIsAbsurd(String url, String param, String value) {
        assertTimeoutPreemptively(LIMIT, () -> mockMvc.perform(get(url).param(param, value))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors." + param).exists()));

        verifyNoInteractions(searchService, datedSearchService);
    }

    @ParameterizedTest(name = "{0}?{1}={2} is zero, 200")
    @MethodSource("zeros")
    void should_return200Fast_when_zeroHasHugeExponent(String url, String param, String value) {
        assertTimeoutPreemptively(LIMIT, () -> mockMvc.perform(get(url).param(param, value))
                .andExpect(status().isOk()));
    }

    @Test
    void should_return400Fast_when_bothPriceBoundsAreAbsurd() {
        for (String url : List.of(MASTERS, SALONS)) {
            assertTimeoutPreemptively(LIMIT, () -> mockMvc
                    .perform(get(url).param("minPrice", "1e2147483647").param("maxPrice", "1e-50000000"))
                    .andExpect(status().isBadRequest()));
        }
    }

    @Test
    void should_return200_when_numberIsFloatArtifact() throws Exception {
        mockMvc.perform(get(MASTERS).param("minRating", "4.7000000000001").param("maxPrice", "1700.0000000000002"))
                .andExpect(status().isOk());
        mockMvc.perform(get(MASTERS).param("minPrice", "1700.0000000000002")).andExpect(status().isOk());
        mockMvc.perform(get(SALONS).param("minPrice", "1700.0000000000002")).andExpect(status().isOk());
        mockMvc.perform(get(SALONS).param("maxPrice", "1700.0000000000002")).andExpect(status().isOk());

        verify(searchService, times(2)).searchMasters(any(), any(Pageable.class));
        verify(searchService, times(2)).searchSalons(any(), any(Pageable.class));
    }

    @Test
    void should_boundPrices_when_atTheUpperLimit() throws Exception {
        for (String url : List.of(MASTERS, SALONS)) {
            for (String param : List.of("minPrice", "maxPrice")) {
                mockMvc.perform(get(url).param(param, "99999999.99")).andExpect(status().isOk());
                mockMvc.perform(get(url).param(param, "100000000"))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.errors." + param).exists());
            }
        }
    }
}
