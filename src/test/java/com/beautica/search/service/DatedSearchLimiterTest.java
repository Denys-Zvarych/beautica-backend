package com.beautica.search.service;

import com.beautica.auth.filter.AuthRateLimitFilter;
import com.beautica.auth.filter.RateLimitName;
import com.beautica.auth.filter.RateLimitRefusals;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.FieldValidationException;
import com.beautica.common.exception.SearchRateLimitedException;
import com.beautica.config.BookingSmsProperties;
import com.beautica.config.RateLimitConfig;
import com.beautica.favorite.service.ProviderFavoriteDecorator;
import com.beautica.media.service.ProviderPhotoDecorator;
import com.beautica.search.controller.SearchController;
import com.beautica.search.dto.MasterSearchRequest;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.BandwidthBuilder;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("DatedSearchLimiter — 60 dated searches a minute per account (SRCH-48)")
class DatedSearchLimiterTest {

    private static final long CAPACITY = 60;
    private static final String TODAY = "2027-03-01";
    private static final String LAST_OF_31 = "2027-03-31";

    private final LoadingCache<String, Bucket> buckets = buckets();
    private final RateLimitRefusals refusals = mock(RateLimitRefusals.class);
    private final DatedSearchLimiter limiter = new DatedSearchLimiter(buckets, refusals);

    private static LoadingCache<String, Bucket> buckets() {
        RateLimitConfig config = new RateLimitConfig();
        ReflectionTestUtils.setField(config, "datedSearchCapacity", CAPACITY);
        return config.datedSearchBuckets();
    }

    @AfterEach
    void clearSession() {
        SecurityContextHolder.clearContext();
    }

    private long left(UUID account) {
        return buckets.get(account.toString()).getAvailableTokens();
    }

    private SearchController controller() {
        SearchService searchService = mock(SearchService.class);
        DatedSearchService datedSearchService = mock(DatedSearchService.class);
        Page<Object> empty = new PageImpl<>(List.of());
        when(searchService.searchMasters(any(), any())).thenReturn((Page) empty);
        when(datedSearchService.searchMasters(any(), any(), any(), any())).thenReturn((Page) empty);
        SearchPeriodResolver resolver = new SearchPeriodResolver(
                Clock.fixed(Instant.parse("2027-03-01T08:00:00Z"), ZoneOffset.UTC), new BookingSmsProperties());
        return new SearchController(searchService, resolver, datedSearchService, limiter,
                mock(ProviderFavoriteDecorator.class), mock(ProviderPhotoDecorator.class));
    }

    private static void signIn(UUID account) {
        var token = new UsernamePasswordAuthenticationToken("user@test", null, List.of());
        token.setDetails(account);
        SecurityContextHolder.getContext().setAuthentication(token);
    }

    private static MasterSearchRequest request(String from, String to) {
        return new MasterSearchRequest(null, null, null, null, null, null, null, null, null, null, from, to);
    }

    @Test
    void should_refuseWithRetryAfter_when_sixtyFirstRequestInAMinute() {
        UUID account = UUID.randomUUID();
        for (int i = 0; i < CAPACITY; i++) {
            limiter.consume(account);
        }
        verifyNoInteractions(refusals);

        assertThatThrownBy(() -> limiter.consume(account))
                .isInstanceOfSatisfying(SearchRateLimitedException.class,
                        ex -> assertThat(ex.getRetryAfterSeconds()).isBetween(1L, 60L));
        limiter.consume(UUID.randomUUID());
        verify(refusals).record(RateLimitName.DATED_SEARCH, account.toString());
    }

    @Test
    void should_chargeOneToken_when_oneDayOrThirtyOneDays() {
        UUID account = UUID.randomUUID();
        signIn(account);
        SearchController controller = controller();

        controller.searchMasters(request(TODAY, TODAY));
        assertThat(left(account)).isEqualTo(CAPACITY - 1);

        controller.searchMasters(request(TODAY, LAST_OF_31));
        assertThat(left(account)).isEqualTo(CAPACITY - 2);
    }

    @Test
    void should_chargeNothing_when_datesAreInvalidOrAbsent() {
        UUID account = UUID.randomUUID();
        signIn(account);
        SearchController controller = controller();

        assertThatThrownBy(() -> controller.searchMasters(request(TODAY, null)))
                .isInstanceOf(FieldValidationException.class);
        controller.searchMasters(request(null, null));

        assertThat(left(account)).isEqualTo(CAPACITY);
    }

    @Test
    void should_answer401AndChargeNothing_when_noSession() {
        SearchController controller = controller();

        assertThatThrownBy(() -> controller.searchMasters(request(TODAY, TODAY)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus().value()).isEqualTo(401));
        assertThat(buckets.asMap()).isEmpty();
    }

    @Test
    void should_chargeSamePricePerAddress_when_searchCarriesDates() throws Exception {
        String[] dated = {"dateFrom", TODAY, "dateTo", LAST_OF_31};

        assertThat(allowedPerAddress("0")).as("first page, without dates").isEqualTo(PER_ADDRESS);
        assertThat(allowedPerAddress("0", dated)).as("first page, dated").isEqualTo(PER_ADDRESS);
        assertThat(allowedPerAddress("1", dated)).as("deep page, dated").isEqualTo(PER_ADDRESS / 2);
    }

    private static final int PER_ADDRESS = 240;

    /** Requests the real per-address filter lets through from one address before its first 429. */
    private static int allowedPerAddress(String page, String... params) throws Exception {
        AuthRateLimitFilter filter = addressFilter();
        for (int allowed = 0; allowed <= PER_ADDRESS; allowed++) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/search/masters");
            request.setRemoteAddr("10.0.0.7");
            request.addParameter("page", page);
            for (int i = 0; i < params.length; i += 2) {
                request.addParameter(params[i], params[i + 1]);
            }
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, new MockFilterChain());
            if (response.getStatus() == 429) {
                return allowed;
            }
        }
        throw new AssertionError("never throttled");
    }

    /** The search-address bucket is built inside the filter; every constructor bucket is irrelevant here. */
    private static AuthRateLimitFilter addressFilter() throws Exception {
        LoadingCache<String, Bucket> unused = Caffeine.newBuilder().build(key -> Bucket.builder()
                .addLimit(BandwidthBuilder.builder().capacity(1_000_000)
                        .refillIntervally(1_000_000, Duration.ofMinutes(1)).build())
                .build());
        var constructor = java.util.Arrays.stream(AuthRateLimitFilter.class.getConstructors())
                .max(java.util.Comparator.comparingInt(java.lang.reflect.Constructor::getParameterCount))
                .orElseThrow();
        Object[] args = new Object[constructor.getParameterCount()];
        java.util.Arrays.fill(args, unused);
        return (AuthRateLimitFilter) constructor.newInstance(args);
    }
}
