package com.beautica.auth.filter;

import com.beautica.support.MutableTestClock;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import java.time.Instant;
import jakarta.servlet.FilterChain;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.beautica.config.BookingInfoWorkerProperties;
import com.beautica.config.ClientIpProperties;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AuthRateLimitFilter — unit")
class AuthRateLimitFilterTest {

    private static final Logger log = LoggerFactory.getLogger(AuthRateLimitFilterTest.class);

    private static final ConsumptionProbe ALLOW = ConsumptionProbe.consumed(1, 0);
    // Rejected with no usable refill hint: the filter falls back to the per-bucket window constant.
    private static final ConsumptionProbe DENY = ConsumptionProbe.rejected(0, 0, 0);

    private static final String REMOTE_ADDR = "10.0.0.1";

    // ── mocks ──────────────────────────────────────────────────────────────────
    @Mock private LoadingCache<String, Bucket> registerBuckets;
    @Mock private LoadingCache<String, Bucket> loginBuckets;
    @Mock private LoadingCache<String, Bucket> refreshBuckets;
    @Mock private LoadingCache<String, Bucket> verifyEmailBuckets;
    @Mock private LoadingCache<String, Bucket> slotsBuckets;
    @Mock private LoadingCache<String, Bucket> deviceTokenBuckets;
    @Mock private LoadingCache<String, Bucket> mediaUploadBuckets;
    @Mock private LoadingCache<String, Bucket> profileUpdateBuckets;
    @Mock private LoadingCache<String, Bucket> resendVerificationBuckets;
    @Mock private LoadingCache<String, Bucket> forgotPasswordBuckets;
    @Mock private LoadingCache<String, Bucket> resetPasswordBuckets;
    @Mock private LoadingCache<String, Bucket> categoryRequestBuckets;
    @Mock private LoadingCache<String, Bucket> suggestServiceTypeBuckets;
    @Mock private LoadingCache<String, Bucket> bulkServiceSetupBuckets;
    @Mock private LoadingCache<String, Bucket> supportContactBuckets;
    @Mock private LoadingCache<String, Bucket> otpSendBuckets;
    @Mock private LoadingCache<String, Bucket> verifyPasswordResetOtpBuckets;
    @Mock private LoadingCache<String, Bucket> changePasswordOtpBuckets;
    @Mock private LoadingCache<String, Bucket> serviceWriteBuckets;
    @Mock private LoadingCache<String, Bucket> inviteValidateBuckets;
    @Mock private LoadingCache<String, Bucket> inviteAcceptBuckets;
    @Mock private LoadingCache<String, Bucket> catalogueBrowseBuckets;
    @Mock private LoadingCache<String, Bucket> inviteBuckets;
    @Mock private LoadingCache<String, Bucket> reviewDecisionBuckets;
    @Mock private LoadingCache<String, Bucket> reviewPageBuckets;
    @Mock private Bucket                        bucket;

    // ── subject ────────────────────────────────────────────────────────────────
    private AuthRateLimitFilter filter;

    @BeforeEach
    void setUp() {
        filter = new AuthRateLimitFilter(
                registerBuckets, loginBuckets, refreshBuckets, verifyEmailBuckets,
                slotsBuckets, deviceTokenBuckets, mediaUploadBuckets, profileUpdateBuckets,
                resendVerificationBuckets, forgotPasswordBuckets, resetPasswordBuckets,
                categoryRequestBuckets, suggestServiceTypeBuckets, bulkServiceSetupBuckets,
                supportContactBuckets, otpSendBuckets, verifyPasswordResetOtpBuckets,
                changePasswordOtpBuckets, serviceWriteBuckets,
                inviteValidateBuckets, inviteAcceptBuckets, catalogueBrowseBuckets, inviteBuckets, reviewDecisionBuckets, reviewPageBuckets);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private static LoadingCache<String, Bucket> realBuckets(long capacity) {
        return com.github.benmanes.caffeine.cache.Caffeine.newBuilder().build(key -> Bucket.builder()
                .addLimit(io.github.bucket4j.BandwidthBuilder.builder()
                        .capacity(capacity)
                        .refillIntervally(capacity, java.time.Duration.ofMinutes(1))
                        .build())
                .build());
    }

    /** Real filter whose media bucket holds {@code mediaCapacity} tokens; all 21 other buckets permissive. */
    private static AuthRateLimitFilter filterWithMediaCapacity(long mediaCapacity) {
        long open = 1_000_000;
        return new AuthRateLimitFilter(
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(mediaCapacity), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open));
    }

    /**
     * Real filter built through the Spring constructor (so the forwarded-header trust flag is explicit) with real
     * login and otp-send buckets of the given capacities; every other bucket is permissive.
     */
    private static AuthRateLimitFilter realFilter(long loginCapacity, long otpSendCapacity,
                                                  boolean trustForwardedHeaders) {
        long open = 1_000_000;
        return new AuthRateLimitFilter(
                realBuckets(open), realBuckets(loginCapacity), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(otpSendCapacity),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                new BookingInfoWorkerProperties(),
                new ClientIpResolver(new ClientIpProperties(trustForwardedHeaders)));
    }

    /**
     * Real filter (full Spring-shaped constructor) whose per-IP portfolio backstop is {@code portfolioIpBuckets}
     * and whose media bucket is the {@code mediaUploadBuckets} mock; every other bucket is permissive.
     */
    private AuthRateLimitFilter filterWithPortfolioIpBuckets(LoadingCache<String, Bucket> portfolioIpBuckets) {
        long open = 1_000_000;
        return new AuthRateLimitFilter(
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), mediaUploadBuckets, realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                new BookingInfoWorkerProperties(),
                new ClientIpResolver(new ClientIpProperties(true)),
                com.beautica.config.AuthLimitsProperties.defaults(),
                portfolioIpBuckets);
    }

    private MockHttpServletRequest postRequest(String uri) {
        var req = new MockHttpServletRequest("POST", uri);
        req.setRemoteAddr(REMOTE_ADDR);
        return req;
    }

    private MockHttpServletRequest getRequest(String uri) {
        var req = new MockHttpServletRequest("GET", uri);
        req.setRemoteAddr(REMOTE_ADDR);
        return req;
    }

    private MockHttpServletRequest deleteRequest(String uri) {
        var req = new MockHttpServletRequest("DELETE", uri);
        req.setRemoteAddr(REMOTE_ADDR);
        return req;
    }

    private void doFilter(MockHttpServletRequest request,
                          MockHttpServletResponse response,
                          MockFilterChain chain) throws ServletException, IOException {
        filter.doFilterInternal(request, response, chain);
    }

    // ==========================================================================
    @Nested
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("bucket refusals: counted every time, logged at most once per bucket per 60 s (B687, I3)")
    class RefusalVisibility {

        private final MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-23T10:00:00Z"));
        private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

        private AuthRateLimitFilter filterWithSocialCapacity(long capacity) {
            long open = 1_000_000;
            return new AuthRateLimitFilter(
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    realBuckets(open), realBuckets(open), realBuckets(open), realBuckets(open),
                    new BookingInfoWorkerProperties(),
                    new ClientIpResolver(new ClientIpProperties(true)),
                    new com.beautica.config.AuthLimitsProperties(3, 5, 5, 10, java.time.Duration.ofMinutes(15), 10, 10,
                            10, 60, capacity),
                    realBuckets(open),
                    new RateLimitRefusals(registry, clock));
        }

        private int signIn(AuthRateLimitFilter target, FilterChain chain) throws Exception {
            var response = new MockHttpServletResponse();
            target.doFilterInternal(postRequest("/api/v1/auth/social/google"), response, chain);
            return response.getStatus();
        }

        private java.util.List<String> lines(CapturedOutput output) {
            return output.getAll().lines().filter(line -> line.contains("rate_limited bucket=")).toList();
        }

        private double count() {
            var counter = registry.find("auth.rate_limited").tag("bucket", "social_signin").counter();
            return counter == null ? 0 : counter.count();
        }

        @Test
        @DisplayName("2 refusals in 60 s: 1 line, count 2; 60 s later the next line reports suppressed=1")
        void should_sampleLineAndCountEveryRefusal_when_bucketRefuses(CapturedOutput output) throws Exception {
            AuthRateLimitFilter target = filterWithSocialCapacity(1);
            signIn(target, new MockFilterChain());

            assertThat(signIn(target, new MockFilterChain())).isEqualTo(429);
            assertThat(signIn(target, new MockFilterChain())).isEqualTo(429);

            assertThat(lines(output)).singleElement().asString()
                    .endsWith("rate_limited bucket=social_signin suppressed=0");
            assertThat(count()).isEqualTo(2);

            // the bucket4j refill runs on real time, so the bucket stays empty while the log clock moves
            clock.advance(java.time.Duration.ofSeconds(60));
            assertThat(signIn(target, new MockFilterChain())).isEqualTo(429);

            assertThat(lines(output)).hasSize(2).last().asString()
                    .endsWith("rate_limited bucket=social_signin suppressed=1");
            assertThat(count()).isEqualTo(3);
        }

        @Test
        @DisplayName("a 429 written downstream is neither logged nor counted")
        void should_ignoreDownstream429_when_bucketAllowed(CapturedOutput output) throws Exception {
            FilterChain downstream = (request, response) ->
                    ((jakarta.servlet.http.HttpServletResponse) response).setStatus(429);

            assertThat(signIn(filterWithSocialCapacity(10), downstream)).isEqualTo(429);

            assertThat(lines(output)).isEmpty();
            assertThat(count()).isZero();
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/login")
    class LoginEndpoint {

        @Test
        @DisplayName("passes through when bucket has tokens")
        void should_passThrough_when_loginBucketHasTokens() throws Exception {
            log.debug("Arrange: loginBuckets returns bucket that allows consumption");
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/login");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/login when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when login bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("returns 429 when bucket is exhausted")
        void should_return429_when_loginBucketExhausted() throws Exception {
            log.debug("Arrange: loginBuckets returns bucket that denies consumption");
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/login");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/login when login bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when login bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 login response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /auth/refresh")
    class RefreshEndpoint {

        @Test
        @DisplayName("passes through when bucket has tokens")
        void should_passThrough_when_refreshBucketHasTokens() throws Exception {
            log.debug("Arrange: refreshBuckets returns bucket that allows consumption");
            when(refreshBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/refresh");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/refresh when refresh bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when refresh bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(loginBuckets);
        }

        @Test
        @DisplayName("returns 429 when bucket is exhausted")
        void should_return429_when_refreshBucketExhausted() throws Exception {
            log.debug("Arrange: refreshBuckets returns bucket that denies consumption");
            when(refreshBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/refresh");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/refresh when refresh bucket is exhausted");
            doFilter(request, response, chain);


            assertThat(response.getStatus())
                    .as("status must be 429 when refresh bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 refresh response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(loginBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("/api/v1/devices/token — POST and DELETE")
    class DeviceTokenEndpoint {

        @Test
        @DisplayName("POST routes to deviceTokenBuckets and not loginBuckets/refreshBuckets")
        void should_routeToDeviceTokenBuckets_when_postDevicesToken() throws Exception {
            log.debug("Arrange: deviceTokenBuckets returns bucket that allows consumption");
            when(deviceTokenBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/devices/token");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /devices/token when deviceToken bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when deviceToken bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(deviceTokenBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
            verifyNoInteractions(slotsBuckets);
        }

        @Test
        @DisplayName("DELETE routes to deviceTokenBuckets and not loginBuckets/refreshBuckets")
        void should_routeToDeviceTokenBuckets_when_deleteDevicesToken() throws Exception {
            log.debug("Arrange: deviceTokenBuckets returns bucket that allows consumption");
            when(deviceTokenBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = deleteRequest("/api/v1/devices/token");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for DELETE /devices/token when deviceToken bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when deviceToken bucket allows the DELETE request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(deviceTokenBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
            verifyNoInteractions(slotsBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("/api/v1/media/* — POST and DELETE")
    class MediaUploadEndpoint {

        @Test
        @DisplayName("POST /api/v1/media/avatar routes to mediaUploadBuckets and not the other 4 buckets")
        void should_routeToMediaUploadBuckets_when_postMediaAvatar() throws Exception {
            log.debug("Arrange: mediaUploadBuckets returns bucket that allows consumption");
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/media/avatar");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /api/v1/media/avatar when mediaUpload bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when mediaUpload bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(mediaUploadBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
            verifyNoInteractions(slotsBuckets);
            verifyNoInteractions(deviceTokenBuckets);
        }

        @Test
        @DisplayName("Phase 618: the four portfolio routes (POST + DELETE) hit portfolioUploadIpBuckets and never mediaUploadBuckets")
        void should_routeToPortfolioIpBuckets_when_portfolioPostOrDelete() throws Exception {
            var portfolioIp = realBuckets(1_000);
            AuthRateLimitFilter portfolioFilter = filterWithPortfolioIpBuckets(portfolioIp);
            String salon = "/api/v1/salons/" + java.util.UUID.randomUUID() + "/portfolio";
            String[] paths = {
                    "/api/v1/media/portfolio", "/api/v1/media/portfolio/" + java.util.UUID.randomUUID(),
                    salon, salon + "/" + java.util.UUID.randomUUID()};

            for (String path : paths) {
                var postResponse = new MockHttpServletResponse();
                var deleteResponse = new MockHttpServletResponse();
                portfolioFilter.doFilter(postRequest(path), postResponse, new MockFilterChain());
                portfolioFilter.doFilter(deleteRequest(path), deleteResponse, new MockFilterChain());

                assertThat(postResponse.getStatus()).as("POST " + path).isEqualTo(200);
                assertThat(deleteResponse.getStatus()).as("DELETE " + path).isEqualTo(200);
            }

            assertThat(portfolioIp.get(REMOTE_ADDR).getAvailableTokens())
                    .as("8 requests drained the portfolio IP bucket")
                    .isEqualTo(1_000 - 8);
            verifyNoInteractions(mediaUploadBuckets);
        }

        @Test
        @DisplayName("Phase 618: portfolio IP backstop 429 carries an integer Retry-After >= 1 and the JSON body")
        void should_return429WithRetryAfter_when_portfolioIpBackstopExhausted() throws Exception {
            AuthRateLimitFilter portfolioFilter = filterWithPortfolioIpBuckets(realBuckets(1));
            portfolioFilter.doFilter(postRequest("/api/v1/media/portfolio"), new MockHttpServletResponse(),
                    new MockFilterChain());
            var denied = new MockHttpServletResponse();

            portfolioFilter.doFilter(deleteRequest("/api/v1/media/portfolio/" + java.util.UUID.randomUUID()),
                    denied, new MockFilterChain());

            assertThat(denied.getStatus()).isEqualTo(429);
            assertThat(Integer.parseInt(denied.getHeader("Retry-After"))).isGreaterThanOrEqualTo(1);
            assertThat(denied.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            verifyNoInteractions(mediaUploadBuckets);
        }

        @Test
        @DisplayName("Phase 618 audit: two addresses in one IPv6 /64 share one portfolio IP bucket")
        void should_shareOneBucket_when_portfolioCallersShareIpv6Prefix() throws Exception {
            AuthRateLimitFilter portfolioFilter = filterWithPortfolioIpBuckets(realBuckets(1));
            var first = new MockHttpServletRequest("POST", "/api/v1/media/portfolio");
            first.setRemoteAddr("2001:db8:1:2::a");
            var second = new MockHttpServletRequest("POST", "/api/v1/media/portfolio");
            second.setRemoteAddr("2001:db8:1:2:ffff:ffff:ffff:fffe");
            var firstResponse = new MockHttpServletResponse();
            var secondResponse = new MockHttpServletResponse();

            portfolioFilter.doFilter(first, firstResponse, new MockFilterChain());
            portfolioFilter.doFilter(second, secondResponse, new MockFilterChain());

            assertThat(firstResponse.getStatus()).isNotEqualTo(429);
            assertThat(secondResponse.getStatus()).as("same /64 -> same bucket").isEqualTo(429);
        }

        @Test
        @DisplayName("Phase 618: GET portfolio listings and avatar/service-photo routes keep their old buckets")
        void should_keepOldBuckets_when_nonPortfolioMediaRoutes() throws Exception {
            var portfolioIp = realBuckets(1_000);
            AuthRateLimitFilter portfolioFilter = filterWithPortfolioIpBuckets(portfolioIp);
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            portfolioFilter.doFilter(postRequest("/api/v1/media/avatar"), new MockHttpServletResponse(), new MockFilterChain());
            portfolioFilter.doFilter(deleteRequest("/api/v1/media/avatar"), new MockHttpServletResponse(), new MockFilterChain());
            portfolioFilter.doFilter(postRequest("/api/v1/services/" + java.util.UUID.randomUUID() + "/photo"),
                    new MockHttpServletResponse(), new MockFilterChain());
            portfolioFilter.doFilter(postRequest("/api/v1/salons/" + java.util.UUID.randomUUID() + "/media/logo"),
                    new MockHttpServletResponse(), new MockFilterChain());
            portfolioFilter.doFilter(getRequest("/api/v1/salons/" + java.util.UUID.randomUUID() + "/portfolio"),
                    new MockHttpServletResponse(), new MockFilterChain());

            verify(mediaUploadBuckets, times(4)).get(REMOTE_ADDR);
            assertThat(portfolioIp.asMap()).as("portfolio IP bucket untouched").isEmpty();
        }

        @Test
        @DisplayName("Phase 343: POST and DELETE /api/v1/salons/{id}/media/{slot} route to mediaUploadBuckets")
        void should_routeToMediaUploadBuckets_when_salonImagePostOrDelete() throws Exception {
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);
            String path = "/api/v1/salons/" + java.util.UUID.randomUUID() + "/media/cover";

            doFilter(postRequest(path), new MockHttpServletResponse(), new MockFilterChain());
            doFilter(deleteRequest(path), new MockHttpServletResponse(), new MockFilterChain());

            verify(mediaUploadBuckets, org.mockito.Mockito.times(2)).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(slotsBuckets);
        }

        @Test
        @DisplayName("Phase 343: isSalonImagePath matches exactly /salons/{id}/media/{slot}")
        void should_matchOnlySalonImageShape_when_isSalonImagePathChecked() {
            String id = java.util.UUID.randomUUID().toString();

            assertThat(AuthRateLimitFilter.isSalonImagePath("/api/v1/salons/" + id + "/media/logo")).isTrue();
            assertThat(AuthRateLimitFilter.isSalonImagePath("/api/v1/salons/" + id + "/media/cover")).isTrue();
            assertThat(AuthRateLimitFilter.isSalonImagePath("/api/v1/salons/" + id + "/media/")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonImagePath("/api/v1/salons/" + id + "/media/logo/x")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonImagePath("/api/v1/salons/" + id + "/portfolio")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonImagePath("/api/v1/salons//media/logo")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonImagePath(null)).isFalse();
        }

        @Test
        @DisplayName("Phase 362: isSalonPortfolioPath matches exactly /salons/{id}/portfolio[/{mediaId}]")
        void should_matchOnlySalonPortfolioShape_when_isSalonPortfolioPathChecked() {
            String id = java.util.UUID.randomUUID().toString();
            String mediaId = java.util.UUID.randomUUID().toString();

            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons/" + id + "/portfolio")).isTrue();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons/" + id + "/portfolio/" + mediaId))
                    .isTrue();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons/" + id + "/portfolio/")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons/" + id + "/portfolio/x/y")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons/" + id + "/portfolios")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons/" + id + "/media/logo")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath("/api/v1/salons//portfolio")).isFalse();
            assertThat(AuthRateLimitFilter.isSalonPortfolioPath(null)).isFalse();
        }

        @Test
        @DisplayName("Phase 342: POST /api/v1/services/{id}/photo returns 429 when mediaUploadBuckets is exhausted")
        void should_return429_when_servicePhotoUploadExceedsBucket() throws Exception {
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(postRequest("/api/v1/services/" + java.util.UUID.randomUUID() + "/photo"), response, chain);

            assertThat(response.getStatus())
                    .as("an exhausted media bucket must 429 the service photo upload")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(serviceWriteBuckets);
        }

        @Test
        @DisplayName("Phase 342: DELETE /api/v1/services/{id}/photo routes to mediaUploadBuckets, not serviceWriteBuckets")
        void should_routeToMediaUploadBuckets_when_deleteServicePhoto() throws Exception {
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);
            var chain = new MockFilterChain();

            doFilter(deleteRequest("/api/v1/services/" + java.util.UUID.randomUUID() + "/photo"),
                    new MockHttpServletResponse(), chain);

            assertThat(chain.getRequest()).isNotNull();
            verify(mediaUploadBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(serviceWriteBuckets);
        }

        @Test
        @DisplayName("Phase 342: PATCH/DELETE /api/v1/services/{id} stay on serviceWriteBuckets")
        void should_routeToServiceWriteBuckets_when_serviceDefMutateWithoutPhoto() throws Exception {
            when(serviceWriteBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);
            String path = "/api/v1/services/" + java.util.UUID.randomUUID();
            var patch = new MockHttpServletRequest("PATCH", path);
            patch.setRemoteAddr(REMOTE_ADDR);

            doFilter(patch, new MockHttpServletResponse(), new MockFilterChain());
            doFilter(deleteRequest(path), new MockHttpServletResponse(), new MockFilterChain());

            verify(serviceWriteBuckets, times(2)).get(REMOTE_ADDR);
            verifyNoInteractions(mediaUploadBuckets);
        }

        @org.junit.jupiter.params.ParameterizedTest(name = "POST {0} is charged to mediaUploadBuckets")
        @org.junit.jupiter.params.provider.ValueSource(strings = {
                "/api/v1/services/DEF/photo/",
                "/api/v1/services/DEF/photo;jsessionid=abc",
                "/api/v1/services/DEF;x=1/photo",
                "/api/v1/services/DEF/phot%6f",
                "/api/v1/services/DEF%2Fphoto",
                "/api/v1/services/DEF/./photo",
                "/api/v1/services/DEF/x/../photo",
                "/api/v1//services/DEF//photo"
        })
        @DisplayName("Phase 342: encoded / trailing-slash / matrix / dot-segment spellings cannot bypass the media bucket")
        void should_return429_when_servicePhotoPathVariantExceedsBucket(String template) throws Exception {
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(postRequest(template.replace("DEF", java.util.UUID.randomUUID().toString())), response, chain);

            assertThat(response.getStatus())
                    .as("%s must normalise onto the service photo route and hit the exhausted media bucket", template)
                    .isEqualTo(429);
            assertThat(chain.getRequest()).isNull();
        }

        @Test
        @DisplayName("Phase 342: isServicePhotoPath matches exactly /services/{id}/photo")
        void should_matchOnlyServicePhotoShape_when_isServicePhotoPathChecked() {
            String id = java.util.UUID.randomUUID().toString();

            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services/" + id + "/photo")).isTrue();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services/" + id + "/photo/")).isTrue();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services/" + id)).isFalse();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services/" + id + "/photos")).isFalse();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services/" + id + "/photo/x")).isFalse();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services//photo")).isFalse();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/services/photo")).isFalse();
            assertThat(AuthRateLimitFilter.isServicePhotoPath("/api/v1/service-types/" + id + "/photo")).isFalse();
            assertThat(AuthRateLimitFilter.isServicePhotoPath(null)).isFalse();
        }

        @Test
        @DisplayName("Phase 342: service photo uploads share ONE per-IP bucket with avatar uploads")
        void should_shareMediaBucketWithAvatar_when_avatarAndServicePhotoUploadsAreMixed() throws Exception {
            // Real 2-token media bucket; every other bucket is permissive, so a 429 can only come
            // from mediaUploadBuckets. Rotating avatar -> service photo must not double the budget.
            AuthRateLimitFilter realFilter = filterWithMediaCapacity(2);
            String photoPath = "/api/v1/services/" + java.util.UUID.randomUUID() + "/photo";
            realFilter.doFilterInternal(postRequest("/api/v1/media/avatar"),
                    new MockHttpServletResponse(), new MockFilterChain());
            realFilter.doFilterInternal(postRequest(photoPath),
                    new MockHttpServletResponse(), new MockFilterChain());
            var third = new MockHttpServletResponse();

            realFilter.doFilterInternal(postRequest(photoPath), third, new MockFilterChain());

            assertThat(third.getStatus())
                    .as("avatar + service photo must drain the same capacity-2 media bucket")
                    .isEqualTo(429);
        }

        @Test
        @DisplayName("GET /api/v1/salons/{id}/portfolio passes through without touching ANY bucket (not under /api/v1/media/)")
        void should_passThrough_when_getSalonsPortfolio() throws Exception {
            // Public read endpoint at /api/v1/salons/{id}/portfolio is NOT under /api/v1/media/
            // and uses GET, so none of the upload/auth/slot/device-token branches must fire.
            // The slots branch is similarly inapplicable because the path does not end in /slots.
            log.debug("Arrange: GET /api/v1/salons/{id}/portfolio — outside the /api/v1/media/ prefix, GET method, not /slots suffix");
            var request  = getRequest("/api/v1/salons/" + java.util.UUID.randomUUID() + "/portfolio");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal — public portfolio listing must bypass every rate-limit branch");
            doFilter(request, response, chain);

            assertThat(chain.getRequest())
                    .as("chain must be forwarded — public portfolio listing is not rate-limited")
                    .isNotNull();
            verifyNoInteractions(mediaUploadBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
            verifyNoInteractions(slotsBuckets);
            verifyNoInteractions(deviceTokenBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("Non-POST methods — bypass rate limiting")
    class NonPostMethod {

        @Test
        @DisplayName("GET on /auth/login passes through without touching any bucket")
        void should_passThrough_when_getRequestOnLoginPath() throws Exception {
            log.debug("Arrange: GET /auth/login request (method not POST)");
            var request  = getRequest("/api/v1/auth/login");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for GET /auth/login — non-POST method bypasses rate limiting");
            doFilter(request, response, chain);

            assertThat(chain.getRequest())
                    .as("chain must be forwarded — GET method is not rate-limited")
                    .isNotNull();
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/register and /register/independent-master")
    class RegisterEndpoint {

        @Test
        @DisplayName("passes through when registerBucket has tokens")
        void should_passThrough_when_registerBucketHasTokens() throws Exception {
            log.debug("Arrange: registerBuckets returns bucket that allows consumption");
            when(registerBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/register");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/register when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when register bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(registerBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("returns 429 when registerBucket is exhausted for POST /auth/register")
        void should_return429_when_registerCalledMoreThanCapacity() throws Exception {
            log.debug("Arrange: registerBuckets returns bucket that denies consumption");
            when(registerBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/register");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/register when register bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when register bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 register response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("returns 429 when registerBucket is exhausted for POST /auth/register/independent-master")
        void should_return429_when_independentMasterRegisterCalledMoreThanCapacity() throws Exception {
            log.debug("Arrange: registerBuckets returns bucket that denies consumption for IM path");
            when(registerBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/register/independent-master");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/register/independent-master when register bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when register bucket is exhausted for /register/independent-master")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(refreshBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("IP resolution — rightmost X-Forwarded-For")
    class IpResolution {

        private static final String CLIENT_IP    = "5.6.7.8";
        private static final String DIFFERENT_IP    = "99.99.99.99";

        @Test
        @DisplayName("falls back to getRemoteAddr when X-Forwarded-For is absent")
        void should_useRemoteAddr_when_xForwardedForAbsent() throws Exception {
            log.debug("Arrange: no XFF header — filter must fall back to getRemoteAddr");
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/login");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal without XFF header");
            doFilter(request, response, chain);

            verify(loginBuckets).get(REMOTE_ADDR);
            assertThat(chain.getRequest())
                    .as("chain must be forwarded when remoteAddr bucket allows the request")
                    .isNotNull();
        }

        @Test
        @DisplayName("keys on rightmost XFF entry — rotating the leftmost (client-supplied) entry cannot bypass the limiter")
        void should_return429_when_xForwardedForRotatesLeftEntryButRightmostIsTheSame() throws Exception {
            // Railway appends the real client IP as the rightmost XFF entry.
            // An attacker trying to bypass rate limiting by cycling spoofed leftmost entries
            // cannot get a fresh bucket because the filter always keys on the rightmost (proxy-set) IP.
            log.debug("Arrange: bucket keyed on rightmost XFF entry {}", CLIENT_IP);
            when(loginBuckets.get(CLIENT_IP)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            String[] rotatingLeftEntries = {
                "fake1", "fake2", "fake3", "fake4", "fake5"
            };

            MockHttpServletResponse lastResponse = null;
            MockFilterChain lastChain = null;

            log.debug("Act: send 5 requests each with a different leftmost (spoofed) XFF entry but the same rightmost ({})", CLIENT_IP);
            for (String leftIp : rotatingLeftEntries) {
                var request  = postRequest("/api/v1/auth/login");
                request.addHeader("X-Forwarded-For", leftIp + ", " + CLIENT_IP);
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();

                doFilter(request, lastResponse, lastChain);
            }

            assertThat(lastResponse.getStatus())
                    .as("5th request must be 429 — rightmost XFF entry is always used as the bucket key")
                    .isEqualTo(429);
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(loginBuckets, times(5)).get(CLIENT_IP);
        }

        @Test
        @DisplayName("same rightmost XFF from requests with different spoofed leftmost entries is still rate-limited on the same bucket")
        void should_return429_when_sameRightmostXffUsedAcrossDifferentSpoofedLeftEntries() throws Exception {
            log.debug("Arrange: second request uses a different leftmost (spoofed) XFF entry but identical rightmost ({})", CLIENT_IP);
            when(loginBuckets.get(CLIENT_IP)).thenReturn(bucket);
            // First request exhausts the bucket; second request is denied.
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW).thenReturn(DENY);

            var firstRequest = postRequest("/api/v1/auth/login");
            firstRequest.addHeader("X-Forwarded-For", "spoofed1, " + CLIENT_IP);
            doFilter(firstRequest, new MockHttpServletResponse(), new MockFilterChain());

            var secondRequest  = postRequest("/api/v1/auth/login");
            secondRequest.addHeader("X-Forwarded-For", "spoofed2, " + CLIENT_IP);
            var secondResponse = new MockHttpServletResponse();
            var secondChain    = new MockFilterChain();

            log.debug("Act: second request with different leftmost (spoofed) but same rightmost XFF");
            doFilter(secondRequest, secondResponse, secondChain);

            assertThat(secondResponse.getStatus())
                    .as("must be 429 — both requests share the same rightmost XFF, so the same bucket is used")
                    .isEqualTo(429);
            assertThat(secondChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(loginBuckets, times(2)).get(CLIENT_IP);
        }

        @Test
        @DisplayName("different rightmost XFF entry uses a different bucket and is not rate-limited")
        void should_passThrough_when_rightmostXffIsDifferent() throws Exception {
            log.debug("Arrange: a fresh bucket for a different rightmost XFF IP ({})", DIFFERENT_IP);
            Bucket differentBucket = org.mockito.Mockito.mock(Bucket.class);
            when(loginBuckets.get(DIFFERENT_IP)).thenReturn(differentBucket);
            when(differentBucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/login");
            request.addHeader("X-Forwarded-For", "1.2.3.4, " + DIFFERENT_IP);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: request with different rightmost XFF entry — should not be rate-limited");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 200 — different rightmost XFF entry maps to a fresh bucket")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(loginBuckets).get(DIFFERENT_IP);
        }

        @Test
        @DisplayName("skips trailing whitespace-only XFF segment and keys on the next non-blank rightmost entry")
        void should_fallBackToRemoteAddr_when_xffTrailingSegmentIsWhitespaceOnly() throws Exception {
            // XFF: "5.6.7.8,   " — trailing segment is whitespace only.
            // Scanning right-to-left, the blank trailing segment is skipped and "5.6.7.8"
            // is the first non-blank rightmost entry, so the bucket is keyed on that value.
            // REMOTE_ADDR is used only when ALL segments are blank.
            log.debug("Arrange: XFF has trailing whitespace-only segment; first non-blank from right is {}", CLIENT_IP);
            when(loginBuckets.get(CLIENT_IP)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            // Exhaust the bucket using requests with the whitespace-trailing header.
            for (int i = 0; i < 5; i++) {
                var req = postRequest("/api/v1/auth/login");
                req.addHeader("X-Forwarded-For", CLIENT_IP + ",   ");
                doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
            }

            // A clean request from the same REMOTE_ADDR but without XFF must also be
            // rate-limited because it falls back to REMOTE_ADDR, which is a different key
            // from CLIENT_IP — so it gets its own fresh bucket (not yet exhausted).
            // The important invariant we assert here is: with the trailing-whitespace header
            // the bucket key is CLIENT_IP, not an empty string and not REMOTE_ADDR.
            var throttledRequest  = postRequest("/api/v1/auth/login");
            throttledRequest.addHeader("X-Forwarded-For", CLIENT_IP + ",   ");
            var throttledResponse = new MockHttpServletResponse();
            var throttledChain    = new MockFilterChain();

            log.debug("Act: 6th request with whitespace-trailing XFF — bucket keyed on {} must be exhausted", CLIENT_IP);
            doFilter(throttledRequest, throttledResponse, throttledChain);

            assertThat(throttledResponse.getStatus())
                    .as("6th request must be 429 — bucket keyed on leftmost non-blank XFF entry (CLIENT_IP) is exhausted")
                    .isEqualTo(429);
            assertThat(throttledChain.getRequest())
                    .as("filter chain must not be forwarded when the bucket is exhausted")
                    .isNull();

            // A request with a genuinely different remote addr is NOT rate-limited.
            Bucket freshBucket = org.mockito.Mockito.mock(Bucket.class);
            when(loginBuckets.get(DIFFERENT_IP)).thenReturn(freshBucket);
            when(freshBucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var differentRequest = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            differentRequest.setRemoteAddr(DIFFERENT_IP);
            differentRequest.addHeader("X-Forwarded-For", DIFFERENT_IP + ",   ");
            var differentResponse = new MockHttpServletResponse();
            var differentChain    = new MockFilterChain();

            doFilter(differentRequest, differentResponse, differentChain);

            assertThat(differentResponse.getStatus())
                    .as("request from a different IP must not be rate-limited — it has its own fresh bucket")
                    .isEqualTo(200);
            verify(loginBuckets, times(6)).get(CLIENT_IP);
            verify(loginBuckets).get(DIFFERENT_IP);
        }

        @Test
        @DisplayName("falls back to getRemoteAddr when X-Forwarded-For header value is empty")
        void should_fallBackToRemoteAddr_when_xffHeaderIsEmpty() throws Exception {
            log.debug("Arrange: XFF header present but value is empty string; must fall back to REMOTE_ADDR ({})", REMOTE_ADDR);
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = postRequest("/api/v1/auth/login");
            request.addHeader("X-Forwarded-For", "");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal with empty XFF header value");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 200 — bucket keyed on REMOTE_ADDR was not exhausted")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(loginBuckets).get(REMOTE_ADDR);
        }

        @Test
        @DisplayName("keys on the single XFF entry when the header has no comma")
        void should_useXffEntry_when_xffContainsSingleEntry() throws Exception {
            log.debug("Arrange: XFF header with single entry {} — no comma", CLIENT_IP);
            when(loginBuckets.get(CLIENT_IP)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            // Two requests from the same single-entry XFF share the same bucket.
            var first = postRequest("/api/v1/auth/login");
            first.addHeader("X-Forwarded-For", CLIENT_IP);
            doFilter(first, new MockHttpServletResponse(), new MockFilterChain());

            var second  = postRequest("/api/v1/auth/login");
            second.addHeader("X-Forwarded-For", CLIENT_IP);
            var secondResponse = new MockHttpServletResponse();
            var secondChain    = new MockFilterChain();

            log.debug("Act: third request with single-entry XFF — bucket must be exhausted");
            var third  = postRequest("/api/v1/auth/login");
            third.addHeader("X-Forwarded-For", CLIENT_IP);
            var thirdResponse = new MockHttpServletResponse();
            var thirdChain    = new MockFilterChain();
            doFilter(second, secondResponse, secondChain);
            doFilter(third, thirdResponse, thirdChain);

            assertThat(thirdResponse.getStatus())
                    .as("third request must be 429 — single-entry XFF bucket is exhausted")
                    .isEqualTo(429);
            assertThat(thirdChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();

            // A different single-entry XFF maps to a different (fresh) bucket.
            Bucket freshBucket = org.mockito.Mockito.mock(Bucket.class);
            when(loginBuckets.get(DIFFERENT_IP)).thenReturn(freshBucket);
            when(freshBucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var differentRequest = postRequest("/api/v1/auth/login");
            differentRequest.addHeader("X-Forwarded-For", DIFFERENT_IP);
            var differentResponse = new MockHttpServletResponse();
            var differentChain    = new MockFilterChain();
            doFilter(differentRequest, differentResponse, differentChain);

            assertThat(differentResponse.getStatus())
                    .as("request from a different single-entry XFF must not be rate-limited")
                    .isEqualTo(200);
            verify(loginBuckets, times(3)).get(CLIENT_IP);
            verify(loginBuckets).get(DIFFERENT_IP);
        }

        @Test
        @DisplayName("keys on rightmost XFF entry — IPv6 address in leftmost position is not used as bucket key")
        void should_useRightmostEntry_when_xffContainsIPv6AddressOnLeft() throws Exception {
            String ipv6 = "::1";
            String realClientIp = "1.2.3.4";
            log.debug("Arrange: XFF = '{}, {}' — rightmost entry is the real client IP", ipv6, realClientIp);
            when(loginBuckets.get(realClientIp)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = postRequest("/api/v1/auth/login");
            request.addHeader("X-Forwarded-For", ipv6 + ", " + realClientIp);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal with rightmost XFF entry as real client IP");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 200 — bucket keyed on rightmost XFF entry was not exhausted")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(loginBuckets).get(realClientIp);
        }

        @Test
        @DisplayName("uses XFF value when rightmost XFF entry is a valid 45-character IP literal (boundary: accepted, not replaced by REMOTE_ADDR)")
        void should_useXffValue_when_xffEntryIsExactly45Chars() throws Exception {
            // 45 chars is the guard boundary: length > 45 triggers fallback, so a valid exactly-45 literal
            // must be accepted and NOT replaced by REMOTE_ADDR. The key is its canonical form.
            String exactly45Chars = "2001:0db8:0000:0000:0000:0000:192.168.100.228";
            // AUTH-D27 (e): the login bucket keys an IPv6 client on its /64 — the canonical address's prefix.
            String canonical = "2001:db8:0:0:0:0:0:0/64";
            log.debug("Arrange: XFF rightmost entry is exactly {} chars — must be used as bucket key, not REMOTE_ADDR",
                    exactly45Chars.length());
            when(loginBuckets.get(canonical)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = postRequest("/api/v1/auth/login");
            request.addHeader("X-Forwarded-For", exactly45Chars);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal with exactly-45-char XFF entry — guard must accept it");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 200 — bucket keyed on the 45-char XFF value was not exhausted")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded — 45-char XFF entry is within the accepted length")
                    .isNotNull();
            // Bucket must be keyed on the XFF value, NOT on REMOTE_ADDR (10.0.0.1)
            verify(loginBuckets).get(canonical);
            verify(loginBuckets, never()).get(REMOTE_ADDR);
        }

        @Test
        @DisplayName("falls back to getRemoteAddr when rightmost XFF entry exceeds 45 characters (max IPv6 length)")
        void should_fallBackToRemoteAddr_when_xffEntryExceedsMaxIpLength() throws Exception {
            String oversizedIp = "a".repeat(46);
            log.debug("Arrange: XFF rightmost entry is {} chars (> 45 max) — must fall back to REMOTE_ADDR ({})",
                    oversizedIp.length(), REMOTE_ADDR);
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = postRequest("/api/v1/auth/login");
            request.addHeader("X-Forwarded-For", oversizedIp);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal with oversized XFF entry — guard must reject it and fall back to REMOTE_ADDR");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 200 — bucket keyed on REMOTE_ADDR was not exhausted")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the REMOTE_ADDR bucket allows the request")
                    .isNotNull();
            verify(loginBuckets).get(REMOTE_ADDR);
        }

        @Test
        @DisplayName("two distinct remote addresses use independent buckets and both succeed")
        void should_useIndependentBuckets_when_twoDistinctRemoteAddresses() throws Exception {
            String firstIp  = "11.11.11.11";
            String secondIp = "22.22.22.22";
            log.debug("Arrange: two independent buckets for {} and {}", firstIp, secondIp);

            Bucket firstBucket  = org.mockito.Mockito.mock(Bucket.class);
            Bucket secondBucket = org.mockito.Mockito.mock(Bucket.class);
            when(loginBuckets.get(firstIp)).thenReturn(firstBucket);
            when(loginBuckets.get(secondIp)).thenReturn(secondBucket);
            when(firstBucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);
            when(secondBucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var firstRequest = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            firstRequest.setRemoteAddr(firstIp);
            var firstResponse = new MockHttpServletResponse();
            var firstChain    = new MockFilterChain();

            var secondRequest = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            secondRequest.setRemoteAddr(secondIp);
            var secondResponse = new MockHttpServletResponse();
            var secondChain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for two requests from distinct IPs");
            doFilter(firstRequest, firstResponse, firstChain);
            doFilter(secondRequest, secondResponse, secondChain);

            assertThat(firstResponse.getStatus())
                    .as("first IP must receive 200 — its bucket was not exhausted")
                    .isEqualTo(200);
            assertThat(secondResponse.getStatus())
                    .as("second IP must receive 200 — it has its own independent bucket")
                    .isEqualTo(200);
            verify(loginBuckets).get(firstIp);
            verify(loginBuckets).get(secondIp);
        }

        @Test
        @DisplayName("returns 429 when XFF refresh endpoint is throttled based on rightmost XFF entry")
        void should_return429_when_xffRefreshEndpointThrottled() throws Exception {
            // rightmost entry is CLIENT_IP (appended by Railway's proxy)
            log.debug("Arrange: refresh bucket keyed on rightmost XFF entry {} is exhausted", CLIENT_IP);
            when(refreshBuckets.get(CLIENT_IP)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = postRequest("/api/v1/auth/refresh");
            request.addHeader("X-Forwarded-For", "spoofed-ip, " + CLIENT_IP);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/refresh with exhausted XFF-keyed refresh bucket");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 429 — refresh bucket keyed on rightmost XFF entry is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(chain.getRequest())
                    .as("filter chain must not be forwarded when the refresh bucket is exhausted")
                    .isNull();
            verify(refreshBuckets).get(CLIENT_IP);
            verifyNoInteractions(loginBuckets);
        }

        @Test
        @DisplayName("Rate limit is applied to rightmost XFF IP — client-supplied leftmost entry cannot spoof a different bucket")
        void should_rateLimit_when_attackerSpoofsFakeLeftmostXffEntry() throws Exception {
            // An attacker sends X-Forwarded-For: fake-ip-{i}, 203.0.113.50.
            // The rightmost entry (203.0.113.50) is the Railway-appended real IP and is
            // always the bucket key — cycling the leftmost spoofed entry has no effect.
            String realClientIp = "203.0.113.50";
            log.debug("Arrange: bucket keyed on rightmost (real) XFF entry {}", realClientIp);
            when(loginBuckets.get(realClientIp)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            MockHttpServletResponse lastResponse = null;
            MockFilterChain lastChain = null;

            log.debug("Act: 6 requests each with a different leftmost spoofed entry but the same rightmost ({})", realClientIp);
            for (int i = 0; i < 6; i++) {
                var request = postRequest("/api/v1/auth/login");
                request.addHeader("X-Forwarded-For", "fake-ip-" + i + ", " + realClientIp);
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);
            }

            assertThat(lastResponse.getStatus())
                    .as("6th request must be 429 — all requests share the same rightmost XFF bucket key")
                    .isEqualTo(429);
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(loginBuckets, times(6)).get(realClientIp);
        }

        @Test
        @DisplayName("falls back to getRemoteAddr when all XFF segments are whitespace")
        void should_keyOnAllWhitespaceXff_when_allXffSegmentsAreWhitespace() throws Exception {
            // XFF = "  ,   ,  " — outer isBlank() does NOT fire because the full header value
            // is not blank (it contains commas). The segment loop iterates all three segments;
            // each is blank after trim, so no segment is accepted. The filter falls through to
            // getRemoteAddr() as the bucket key.
            log.debug("Arrange: XFF = '  ,   ,  ' — all segments whitespace; filter must fall back to REMOTE_ADDR ({})", REMOTE_ADDR);
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = postRequest("/api/v1/auth/login");
            request.addHeader("X-Forwarded-For", "  ,   ,  ");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal with all-whitespace XFF segments — must key on REMOTE_ADDR");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("must be 200 — bucket keyed on REMOTE_ADDR was not exhausted")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the REMOTE_ADDR bucket allows the request")
                    .isNotNull();
            verify(loginBuckets).get(REMOTE_ADDR);
            verify(loginBuckets, never()).get("");
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/verify-email")
    class VerifyEmailEndpoint {

        @Test
        @DisplayName("passes through when verifyEmail bucket has tokens")
        void should_passThrough_when_verifyEmailBucketHasTokens() throws Exception {
            log.debug("Arrange: verifyEmailBuckets returns bucket that allows consumption");
            when(verifyEmailBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/verify-email");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/verify-email when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when verifyEmail bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(verifyEmailBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("returns 429 when verifyEmail bucket is exhausted")
        void should_return429_when_verifyEmailBucketExhausted() throws Exception {
            log.debug("Arrange: verifyEmailBuckets returns bucket that denies consumption");
            when(verifyEmailBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/verify-email");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/verify-email when verifyEmail bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when verifyEmail bucket is exhausted")
                    .isEqualTo(429);
            // verify-email bucket window is 15 minutes — Retry-After must reflect 900 s
            assertThat(response.getHeader("Retry-After")).isEqualTo("900");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 verify-email response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("Retry-After reflects the real time-to-refill (rounded up), not the 900 s window")
        void should_sendRealRefillSeconds_when_verifyEmailBucketRefillsSoon() throws Exception {
            when(verifyEmailBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ConsumptionProbe.rejected(0, 20_200_000_000L, 20_200_000_000L));
            var response = new MockHttpServletResponse();

            doFilter(postRequest("/api/v1/auth/verify-email"), response, new MockFilterChain());

            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("21");
        }

        @Test
        @DisplayName("Retry-After is at least 1 s when the refill is sub-second")
        void should_sendMinimumOneSecond_when_refillIsSubSecond() throws Exception {
            when(verifyEmailBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ConsumptionProbe.rejected(0, 1_000_000L, 1_000_000L));
            var response = new MockHttpServletResponse();

            doFilter(postRequest("/api/v1/auth/verify-email"), response, new MockFilterChain());

            assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        }

        @Test
        @DisplayName("computeRetryAfterSeconds — Long.MAX_VALUE (never refills) falls back to the window, no overflow")
        void should_returnFallback_when_nanosIsLongMax() {
            var probe = ConsumptionProbe.rejected(0, Long.MAX_VALUE, Long.MAX_VALUE);

            assertThat(AuthRateLimitFilter.computeRetryAfterSeconds(probe, 900)).isEqualTo(900);
        }

        @Test
        @DisplayName("computeRetryAfterSeconds — an exact whole second is not rounded up")
        void should_returnExactSeconds_when_nanosOnSecondBoundary() {
            assertThat(AuthRateLimitFilter.computeRetryAfterSeconds(
                    ConsumptionProbe.rejected(0, 20_000_000_000L, 20_000_000_000L), 900)).isEqualTo(20);
        }

        @Test
        @DisplayName("computeRetryAfterSeconds — one nanosecond past a whole second rounds UP")
        void should_roundUp_when_nanosOneOverSecondBoundary() {
            assertThat(AuthRateLimitFilter.computeRetryAfterSeconds(
                    ConsumptionProbe.rejected(0, 20_000_000_001L, 20_000_000_001L), 900)).isEqualTo(21);
        }

        @Test
        @DisplayName("computeRetryAfterSeconds — a huge finite refill is capped at one day")
        void should_capAtOneDay_when_refillIsHuge() {
            assertThat(AuthRateLimitFilter.computeRetryAfterSeconds(
                    ConsumptionProbe.rejected(0, Long.MAX_VALUE - 1, Long.MAX_VALUE - 1), 900)).isEqualTo(86_400);
        }

        @Test
        @DisplayName("computeRetryAfterSeconds — cap is raised to the window when the window exceeds one day")
        void should_capAtFallback_when_fallbackExceedsOneDay() {
            long hundredThousandSeconds = 100_000L * 1_000_000_000L;

            assertThat(AuthRateLimitFilter.computeRetryAfterSeconds(
                    ConsumptionProbe.rejected(0, hundredThousandSeconds, hundredThousandSeconds), 172_800))
                    .as("100 000 s is below a 2-day window cap and must not be clipped to 86 400")
                    .isEqualTo(100_000);
        }

        @Test
        @DisplayName("real 10/15-min bucket: 11th verify-email 880 s into the window gets Retry-After 20, not 900")
        void should_sendRemainingWindowSeconds_when_realVerifyEmailBucketExhaustedLateInWindow() throws Exception {
            // Mirrors RateLimitConfig#verifyEmailBuckets (10 tokens, refillIntervally over 15 min) with a
            // controllable clock, so the probe is Bucket4j's real computation rather than a stub.
            long[] nowNanos = {0L};
            io.github.bucket4j.TimeMeter clock = new io.github.bucket4j.TimeMeter() {
                @Override public long currentTimeNanos() { return nowNanos[0]; }
                @Override public boolean isWallClockBased() { return false; }
            };
            LoadingCache<String, Bucket> verifyEmail = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .build(key -> Bucket.builder()
                            .withCustomTimePrecision(clock)
                            .addLimit(io.github.bucket4j.BandwidthBuilder.builder()
                                    .capacity(10)
                                    .refillIntervally(10, java.time.Duration.ofMinutes(15))
                                    .build())
                            .build());
            when(verifyEmailBuckets.get(REMOTE_ADDR)).thenAnswer(inv -> verifyEmail.get(REMOTE_ADDR));
            for (int i = 0; i < 10; i++) {
                var ok = new MockHttpServletResponse();
                doFilter(postRequest("/api/v1/auth/verify-email"), ok, new MockFilterChain());
                assertThat(ok.getStatus()).as("request %s within capacity", i + 1).isEqualTo(200);
            }
            nowNanos[0] = java.time.Duration.ofSeconds(880).toNanos();
            var response = new MockHttpServletResponse();

            doFilter(postRequest("/api/v1/auth/verify-email"), response, new MockFilterChain());

            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(response.getHeader("Retry-After"))
                    .as("Retry-After must be the 20 s left in the window, not the 900 s constant")
                    .isEqualTo("20");
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/resend-verification")
    class ResendVerificationEndpoint {

        @Test
        @DisplayName("passes through when resend-verification bucket has tokens")
        void should_allowRequest_when_resendVerificationWithinLimit() throws Exception {
            log.debug("Arrange: resendVerificationBuckets returns bucket that allows consumption");
            when(resendVerificationBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/resend-verification");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/resend-verification when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when resend-verification bucket allows the request")
                    .isNotEqualTo(429);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(resendVerificationBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
            verifyNoInteractions(verifyEmailBuckets);
        }

        @Test
        @DisplayName("returns 429 when resend-verification rate limit exceeded")
        void should_return429_when_resendVerificationRateLimitExceeded() throws Exception {
            log.debug("Arrange: resendVerificationBuckets returns bucket that denies consumption");
            when(resendVerificationBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/resend-verification");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/resend-verification when bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when resend-verification bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).isEqualTo("60");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 resend-verification response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest())
                    .as("filter chain must NOT be forwarded when the bucket is exhausted")
                    .isNull();
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
            verifyNoInteractions(verifyEmailBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/forgot-password")
    class ForgotPasswordEndpoint {

        @Test
        @DisplayName("passes through when forgot-password bucket has tokens")
        void should_passThrough_when_forgotPasswordBucketHasTokens() throws Exception {
            log.debug("Arrange: forgotPasswordBuckets returns bucket that allows consumption");
            when(forgotPasswordBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/forgot-password");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/forgot-password when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when forgot-password bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(forgotPasswordBuckets).get(REMOTE_ADDR);
            // Decoupling invariant: forgot-password must NOT touch the reset-password bucket.
            verifyNoInteractions(resetPasswordBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(verifyEmailBuckets);
        }

        @Test
        @DisplayName("returns 429 with 3600s Retry-After when forgot-password bucket is exhausted")
        void should_return429_when_forgotPasswordBucketExhausted() throws Exception {
            log.debug("Arrange: forgotPasswordBuckets returns bucket that denies consumption");
            when(forgotPasswordBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/forgot-password");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/forgot-password when bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when forgot-password bucket is exhausted")
                    .isEqualTo(429);
            // 60-minute window — Retry-After must reflect 3600 s.
            assertThat(response.getHeader("Retry-After")).isEqualTo("3600");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 forgot-password response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(resetPasswordBuckets);
            verifyNoInteractions(loginBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/reset-password")
    class ResetPasswordEndpoint {

        @Test
        @DisplayName("passes through when reset-password bucket has tokens")
        void should_passThrough_when_resetPasswordBucketHasTokens() throws Exception {
            log.debug("Arrange: resetPasswordBuckets returns bucket that allows consumption");
            when(resetPasswordBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/reset-password");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/reset-password when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when reset-password bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(resetPasswordBuckets).get(REMOTE_ADDR);
            // Decoupling invariant: reset-password must NOT touch the forgot-password bucket.
            verifyNoInteractions(forgotPasswordBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(verifyEmailBuckets);
        }

        @Test
        @DisplayName("returns 429 with 3600s Retry-After when reset-password bucket is exhausted")
        void should_return429_when_resetPasswordBucketExhausted() throws Exception {
            log.debug("Arrange: resetPasswordBuckets returns bucket that denies consumption");
            when(resetPasswordBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/reset-password");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/reset-password when bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when reset-password bucket is exhausted")
                    .isEqualTo(429);
            // 60-minute window — Retry-After must reflect 3600 s.
            assertThat(response.getHeader("Retry-After")).isEqualTo("3600");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 reset-password response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(forgotPasswordBuckets);
            verifyNoInteractions(loginBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/auth/verify-password-reset-otp")
    class VerifyPasswordResetOtpEndpoint {

        @Test
        @DisplayName("passes through when verifyPasswordResetOtp bucket has tokens")
        void should_passThrough_when_verifyPasswordResetOtpBucketHasTokens() throws Exception {
            log.debug("Arrange: verifyPasswordResetOtpBuckets returns bucket that allows consumption");
            when(verifyPasswordResetOtpBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/auth/verify-password-reset-otp");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/verify-password-reset-otp when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when verifyPasswordResetOtp bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(verifyPasswordResetOtpBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(verifyEmailBuckets);
            verifyNoInteractions(forgotPasswordBuckets);
            verifyNoInteractions(resetPasswordBuckets);
        }

        @Test
        @DisplayName("returns 429 with 900s Retry-After when verifyPasswordResetOtp bucket is exhausted")
        void should_return429_when_verifyPasswordResetOtpBucketExhausted() throws Exception {
            log.debug("Arrange: verifyPasswordResetOtpBuckets returns bucket that denies consumption");
            when(verifyPasswordResetOtpBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/verify-password-reset-otp");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /auth/verify-password-reset-otp when bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when verifyPasswordResetOtp bucket is exhausted")
                    .isEqualTo(429);
            // 15-minute window — Retry-After must reflect 900 s.
            assertThat(response.getHeader("Retry-After")).isEqualTo("900");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 verify-password-reset-otp response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(verifyEmailBuckets);
            verifyNoInteractions(forgotPasswordBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/users/me/change-password/request-otp")
    class ChangePasswordOtpEndpoint {

        @Test
        @DisplayName("passes through when changePasswordOtp bucket has tokens")
        void should_passThrough_when_changePasswordOtpBucketHasTokens() throws Exception {
            log.debug("Arrange: changePasswordOtpBuckets returns bucket that allows consumption");
            when(changePasswordOtpBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/users/me/change-password/request-otp");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /users/me/change-password/request-otp when bucket allows consumption");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when changePasswordOtp bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
            verify(changePasswordOtpBuckets).get(REMOTE_ADDR);
            // Decoupling invariant: change-password-otp must NOT touch the forgot-password bucket.
            verifyNoInteractions(forgotPasswordBuckets);
            verifyNoInteractions(loginBuckets);
        }

        @Test
        @DisplayName("returns 429 with 3600s Retry-After when changePasswordOtp bucket is exhausted")
        void should_return429_when_changePasswordOtpBucketExhausted() throws Exception {
            log.debug("Arrange: changePasswordOtpBuckets returns bucket that denies consumption");
            when(changePasswordOtpBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/users/me/change-password/request-otp");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /users/me/change-password/request-otp when bucket is exhausted");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when changePasswordOtp bucket is exhausted")
                    .isEqualTo(429);
            // 60-minute window — Retry-After must reflect 3600 s.
            assertThat(response.getHeader("Retry-After")).isEqualTo("3600");
            assertThat(response.getContentType())
                    .as("Content-Type must be application/json on 429 change-password-otp response")
                    .startsWith("application/json");
            assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(chain.getRequest()).isNull();
            verifyNoInteractions(forgotPasswordBuckets);
            verifyNoInteractions(loginBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("Security headers on 429 responses")
    class SecurityHeadersOn429 {

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 login response")
        void should_setXContentTypeOptionsNosniff_when_loginBucketExhausted() throws Exception {
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/login");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when login bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 refresh response")
        void should_setXContentTypeOptionsNosniff_when_refreshBucketExhausted() throws Exception {
            when(refreshBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/refresh");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when refresh bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 register response")
        void should_setXContentTypeOptionsNosniff_when_registerBucketExhausted() throws Exception {
            when(registerBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/register");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when register bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 verify-email response (15-min window)")
        void should_setXContentTypeOptionsNosniff_when_verifyEmailBucketExhausted() throws Exception {
            when(verifyEmailBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/verify-email");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when verifyEmail bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 forgot-password response (60-min window)")
        void should_setXContentTypeOptionsNosniff_when_forgotPasswordBucketExhausted() throws Exception {
            when(forgotPasswordBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = postRequest("/api/v1/auth/forgot-password");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when forgotPassword bucket is exhausted")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 media-upload response (DELETE path)")
        void should_setXContentTypeOptionsNosniff_when_mediaUploadBucketExhausted() throws Exception {
            when(mediaUploadBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = deleteRequest("/api/v1/media/avatar");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when mediaUpload bucket is exhausted on DELETE")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 device-token response (DELETE path)")
        void should_setXContentTypeOptionsNosniff_when_deviceTokenBucketExhausted() throws Exception {
            when(deviceTokenBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request  = deleteRequest("/api/v1/devices/token");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when deviceToken bucket is exhausted on DELETE")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }

        @Test
        @DisplayName("X-Content-Type-Options: nosniff is present on 429 profile-update response (PATCH path)")
        void should_setXContentTypeOptionsNosniff_when_profileUpdateBucketExhausted() throws Exception {
            when(profileUpdateBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var req = new MockHttpServletRequest("PATCH", "/api/v1/users/me");
            req.setRemoteAddr(REMOTE_ADDR);
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            doFilter(req, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 429 when profileUpdate bucket is exhausted on PATCH")
                    .isEqualTo(429);
            assertThat(response.getHeader("X-Content-Type-Options"))
                    .as("X-Content-Type-Options must be nosniff on every 429 response from the filter")
                    .isEqualTo("nosniff");
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("PATCH /api/v1/masters/me/profile")
    class MastersMeProfileEndpoint {

        @Test
        @DisplayName("returns 429 when SALON_MASTER exceeds rate limit on /api/v1/masters/me/profile")
        void should_return429_when_salonMasterExceedsRateLimitOnMastersMeProfile() throws Exception {
            log.debug("Arrange: profileUpdateBuckets returns bucket that allows 10 then denies the 11th");
            when(profileUpdateBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            MockHttpServletResponse lastResponse = null;
            MockFilterChain         lastChain    = null;

            log.debug("Act: send 11 PATCH requests to /api/v1/masters/me/profile from SALON_MASTER IP");
            for (int i = 0; i < 11; i++) {
                var request = new MockHttpServletRequest("PATCH", "/api/v1/masters/me/profile");
                request.setRemoteAddr(REMOTE_ADDR);
                request.addHeader("Authorization", "Bearer mock-salon-master-token");
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);

                if (i < 10) {
                    assertThat(lastResponse.getStatus())
                            .as("request %d must not be 429 — bucket not yet exhausted", i + 1)
                            .isNotEqualTo(429);
                }
            }

            assertThat(lastResponse.getStatus())
                    .as("11th request must be 429 — profileUpdateBuckets exhausted for /api/v1/masters/me/profile")
                    .isEqualTo(429);
            assertThat(lastResponse.getHeader("Retry-After")).isEqualTo("60");
            assertThat(lastResponse.getContentType())
                    .as("Content-Type must be application/json on 429 response")
                    .startsWith("application/json");
            assertThat(lastResponse.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/service-categories/requests — 5/hr inbox-flood guard")
    class CategoryRequestEndpoint {

        @Test
        @DisplayName("routes to categoryRequestBuckets and passes through when within limit")
        void should_routeToCategoryRequestBuckets_when_withinLimit() throws Exception {
            log.debug("Arrange: categoryRequestBuckets returns bucket that allows consumption");
            when(categoryRequestBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/service-categories/requests");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /service-categories/requests within limit");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when category-request bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(categoryRequestBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("returns 429 with 3600s Retry-After on the 6th request within the window")
        void should_return429_when_sixthCategoryRequestWithinWindow() throws Exception {
            // 5/hr cap: first five pass, the sixth is throttled. Retry-After mirrors the
            // 60-minute category-request window (3600 s).
            log.debug("Arrange: categoryRequestBuckets allows 5 then denies the 6th");
            when(categoryRequestBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            MockHttpServletResponse lastResponse = null;
            MockFilterChain         lastChain    = null;

            log.debug("Act: send 6 POSTs to /service-categories/requests from the same IP");
            for (int i = 0; i < 6; i++) {
                var request = postRequest("/api/v1/service-categories/requests");
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);

                if (i < 5) {
                    assertThat(lastResponse.getStatus())
                            .as("request %d must not be 429 — bucket not yet exhausted", i + 1)
                            .isNotEqualTo(429);
                }
            }

            assertThat(lastResponse.getStatus())
                    .as("6th request must be 429 — category-request bucket exhausted (5/hr)")
                    .isEqualTo(429);
            assertThat(lastResponse.getHeader("Retry-After"))
                    .as("Retry-After must reflect the 60-minute category-request window")
                    .isEqualTo("3600");
            assertThat(lastResponse.getContentType())
                    .as("Content-Type must be application/json on 429 category-request response")
                    .startsWith("application/json");
            assertThat(lastResponse.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(categoryRequestBuckets, times(6)).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
            verifyNoInteractions(refreshBuckets);
        }

        @Test
        @DisplayName("GET /api/v1/service-categories/requests is not rate-limited (POST-only)")
        void should_passThrough_when_getCategoryRequests() throws Exception {
            log.debug("Arrange: GET on the category-request path — non-POST bypasses the limiter");
            var request  = getRequest("/api/v1/service-categories/requests");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for GET /service-categories/requests");
            doFilter(request, response, chain);

            assertThat(chain.getRequest())
                    .as("chain must be forwarded — GET on the category-request path is not rate-limited")
                    .isNotNull();
            verifyNoInteractions(categoryRequestBuckets);
        }
    }

    // ==========================================================================
    // Phase 16.7 — POST /api/v1/service-types/suggest emails the admin on every
    // successful suggestion, so it is an inbox-flood surface throttled at 5/hr
    // (mirrors the category-request limiter). Window is 60 minutes → Retry-After 3600.
    @Nested
    @DisplayName("POST /api/v1/service-types/suggest — 5/hr inbox-flood guard")
    class SuggestServiceTypeEndpoint {

        @Test
        @DisplayName("routes to suggestServiceTypeBuckets and passes through when within limit")
        void should_routeToSuggestServiceTypeBuckets_when_withinLimit() throws Exception {
            log.debug("Arrange: suggestServiceTypeBuckets returns a bucket that allows consumption");
            when(suggestServiceTypeBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/service-types/suggest");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /service-types/suggest within limit");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when suggest bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(suggestServiceTypeBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(categoryRequestBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
        }

        @Test
        @DisplayName("returns 429 with 3600s Retry-After on the 6th request within the window")
        void should_return429_when_sixthSuggestWithinWindow() throws Exception {
            // 5/hr cap: first five pass, the sixth is throttled. Retry-After mirrors the
            // 60-minute suggest-service-type window (3600 s).
            log.debug("Arrange: suggestServiceTypeBuckets allows 5 then denies the 6th");
            when(suggestServiceTypeBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            MockHttpServletResponse lastResponse = null;
            MockFilterChain         lastChain    = null;

            log.debug("Act: send 6 POSTs to /service-types/suggest from the same IP");
            for (int i = 0; i < 6; i++) {
                var request = postRequest("/api/v1/service-types/suggest");
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);

                if (i < 5) {
                    assertThat(lastResponse.getStatus())
                            .as("request %d must not be 429 — bucket not yet exhausted", i + 1)
                            .isNotEqualTo(429);
                }
            }

            assertThat(lastResponse.getStatus())
                    .as("6th request must be 429 — suggest-service-type bucket exhausted (5/hr)")
                    .isEqualTo(429);
            assertThat(lastResponse.getHeader("Retry-After"))
                    .as("Retry-After must reflect the 60-minute suggest-service-type window")
                    .isEqualTo("3600");
            assertThat(lastResponse.getContentType())
                    .as("Content-Type must be application/json on 429 suggest response")
                    .startsWith("application/json");
            assertThat(lastResponse.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(suggestServiceTypeBuckets, times(6)).get(REMOTE_ADDR);
            verifyNoInteractions(categoryRequestBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
        }

        @Test
        @DisplayName("GET /api/v1/service-types/suggest is not rate-limited (POST-only)")
        void should_passThrough_when_getSuggestServiceType() throws Exception {
            log.debug("Arrange: GET on the suggest path — non-POST bypasses the limiter");
            var request  = getRequest("/api/v1/service-types/suggest");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for GET /service-types/suggest");
            doFilter(request, response, chain);

            assertThat(chain.getRequest())
                    .as("chain must be forwarded — GET on the suggest path is not rate-limited")
                    .isNotNull();
            verifyNoInteractions(suggestServiceTypeBuckets);
        }
    }

    // ==========================================================================
    // POST /api/v1/support/contact emails the support inbox on every successful
    // request, so it is an email-bomb / outbound-quota surface throttled at 5/hr
    // (mirrors the category-request limiter). Window is 60 minutes → Retry-After 3600.
    @Nested
    @DisplayName("POST /api/v1/support/contact — 5/hr email-bomb guard")
    class SupportContactEndpoint {

        @Test
        @DisplayName("routes to supportContactBuckets and passes through when within limit")
        void should_routeToSupportContactBuckets_when_withinLimit() throws Exception {
            log.debug("Arrange: supportContactBuckets returns a bucket that allows consumption");
            when(supportContactBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/support/contact");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /support/contact within limit");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when support-contact bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(supportContactBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(categoryRequestBuckets);
            verifyNoInteractions(suggestServiceTypeBuckets);
            verifyNoInteractions(loginBuckets);
        }

        @Test
        @DisplayName("returns 429 with 3600s Retry-After when supportContact called over the limit")
        void should_return429_when_supportContactCalledOverLimit() throws Exception {
            // 5/hr cap: first five pass, the sixth is throttled. Retry-After mirrors the
            // 60-minute support-contact window (3600 s).
            log.debug("Arrange: supportContactBuckets allows 5 then denies the 6th");
            when(supportContactBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            MockHttpServletResponse lastResponse = null;
            MockFilterChain         lastChain    = null;

            log.debug("Act: send 6 POSTs to /support/contact from the same IP");
            for (int i = 0; i < 6; i++) {
                var request = postRequest("/api/v1/support/contact");
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);

                if (i < 5) {
                    assertThat(lastResponse.getStatus())
                            .as("request %d must not be 429 — bucket not yet exhausted", i + 1)
                            .isNotEqualTo(429);
                }
            }

            assertThat(lastResponse.getStatus())
                    .as("6th request must be 429 — support-contact bucket exhausted (5/hr)")
                    .isEqualTo(429);
            assertThat(lastResponse.getHeader("Retry-After"))
                    .as("Retry-After must reflect the 60-minute support-contact window")
                    .isEqualTo("3600");
            assertThat(lastResponse.getContentType())
                    .as("Content-Type must be application/json on 429 support-contact response")
                    .startsWith("application/json");
            assertThat(lastResponse.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(supportContactBuckets, times(6)).get(REMOTE_ADDR);
            verifyNoInteractions(categoryRequestBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(registerBuckets);
        }

        @Test
        @DisplayName("GET /api/v1/support/contact is not rate-limited (POST-only)")
        void should_passThrough_when_getSupportContact() throws Exception {
            log.debug("Arrange: GET on the support-contact path — non-POST bypasses the limiter");
            var request  = getRequest("/api/v1/support/contact");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for GET /support/contact");
            doFilter(request, response, chain);

            assertThat(chain.getRequest())
                    .as("chain must be forwarded — GET on the support-contact path is not rate-limited")
                    .isNotNull();
            verifyNoInteractions(supportContactBuckets);
        }
    }

    // app.rate-limit.trust-forwarded-headers — false (local) keys on the socket address only.
    @Nested
    @DisplayName("app.rate-limit.trust-forwarded-headers")
    class ForwardedHeaderTrust {

        private static final int LOGIN_CAPACITY = 3;

        /** LOGIN_CAPACITY + 1 logins from one socket, each with a fresh rightmost X-Forwarded-For entry. */
        private MockHttpServletResponse lastOfRotatingLogins(AuthRateLimitFilter subject) throws Exception {
            MockHttpServletResponse response = null;
            for (int i = 1; i <= LOGIN_CAPACITY + 1; i++) {
                var request = postRequest("/api/v1/auth/login");
                request.addHeader("X-Forwarded-For", "198.51.100." + i + ", 203.0.113." + i);
                response = new MockHttpServletResponse();
                subject.doFilterInternal(request, response, new MockFilterChain());
            }
            return response;
        }

        @Test
        @DisplayName("false: rotating X-Forwarded-For still hits 429 — the socket address is the key")
        void should_return429_when_headersRotateAndForwardedHeadersNotTrusted() throws Exception {
            AuthRateLimitFilter untrusting = realFilter(LOGIN_CAPACITY, 1_000_000, false);

            MockHttpServletResponse last = lastOfRotatingLogins(untrusting);

            assertThat(last.getStatus())
                    .as("4th login from one socket must be 429 whatever the forwarded headers say")
                    .isEqualTo(429);
        }

        @Test
        @DisplayName("true: rotating forwarded headers are distinct clients (current prod behaviour)")
        void should_passEveryRequest_when_headersRotateAndForwardedHeadersTrusted() throws Exception {
            AuthRateLimitFilter trusting = realFilter(LOGIN_CAPACITY, 1_000_000, true);

            MockHttpServletResponse last = lastOfRotatingLogins(trusting);

            assertThat(last.getStatus())
                    .as("each request resolves to its own rightmost X-Forwarded-For entry, so no bucket is exhausted")
                    .isNotEqualTo(429);
        }
    }

    // OTP send/verify are keyed per IPv6 /64 (perIpv6Prefix), like review-invite and Telegram-link.
    @Nested
    @DisplayName("OTP send/verify — IPv6 /64 keying")
    class OtpIpv6PrefixKeying {

        private static final String SAME_PREFIX_A = "2001:db8:1:2::a";
        private static final String SAME_PREFIX_B = "2001:db8:1:2:ffff:ffff:ffff:fffe";

        private MockHttpServletResponse sendFrom(AuthRateLimitFilter subject, String path, String remoteAddr)
                throws Exception {
            var request = new MockHttpServletRequest("POST", path);
            request.setRemoteAddr(remoteAddr);
            var response = new MockHttpServletResponse();
            subject.doFilterInternal(request, response, new MockFilterChain());
            return response;
        }

        @Test
        @DisplayName("two addresses in one IPv6 /64 share the otp-send bucket — the 4th send is 429")
        void should_return429OnFourthSend_when_addressesShareIpv6Prefix() throws Exception {
            AuthRateLimitFilter subject = realFilter(1_000_000, 3, true);

            sendFrom(subject, "/api/v1/book/otp/send", SAME_PREFIX_A);
            sendFrom(subject, "/api/v1/book/otp/send", SAME_PREFIX_B);
            MockHttpServletResponse third = sendFrom(subject, "/api/v1/auth/register/phone/otp/send", SAME_PREFIX_A);
            MockHttpServletResponse fourth = sendFrom(subject, "/api/v1/book/otp/send", SAME_PREFIX_B);

            assertThat(third.getStatus()).as("3rd send within the 3/15min cap").isNotEqualTo(429);
            assertThat(fourth.getStatus()).as("4th send from the same /64 must be throttled").isEqualTo(429);
        }

        @Test
        @DisplayName("a different IPv6 /64 keeps its own otp-send bucket")
        void should_passSend_when_otherIpv6PrefixExhausted() throws Exception {
            AuthRateLimitFilter subject = realFilter(1_000_000, 3, true);
            for (int i = 0; i < 4; i++) {
                sendFrom(subject, "/api/v1/book/otp/send", SAME_PREFIX_A);
            }

            MockHttpServletResponse other = sendFrom(subject, "/api/v1/book/otp/send", "2001:db8:1:3::a");

            assertThat(other.getStatus()).isNotEqualTo(429);
        }

        @Test
        @DisplayName("IPv4 otp-send keys stay per address")
        void should_keepPerAddressBucket_when_ipv4() throws Exception {
            AuthRateLimitFilter subject = realFilter(1_000_000, 3, true);
            for (int i = 0; i < 4; i++) {
                sendFrom(subject, "/api/v1/book/otp/send", "203.0.113.1");
            }

            MockHttpServletResponse neighbour = sendFrom(subject, "/api/v1/book/otp/send", "203.0.113.2");

            assertThat(neighbour.getStatus()).isNotEqualTo(429);
        }

        @Test
        @DisplayName("two addresses in one IPv6 /64 share the otp-verify bucket — the 11th verify is 429")
        void should_return429OnEleventhVerify_when_addressesShareIpv6Prefix() throws Exception {
            AuthRateLimitFilter subject = realFilter(1_000_000, 1_000_000, true);
            for (int i = 0; i < 10; i++) {
                MockHttpServletResponse allowed = sendFrom(subject, "/api/v1/book/otp/verify",
                        i % 2 == 0 ? SAME_PREFIX_A : SAME_PREFIX_B);
                assertThat(allowed.getStatus()).as("verify %d within the 10/15min cap", i + 1).isNotEqualTo(429);
            }

            MockHttpServletResponse eleventh = sendFrom(subject, "/api/v1/book/otp/verify", SAME_PREFIX_B);

            assertThat(eleventh.getStatus()).isEqualTo(429);
        }
    }

    // Phase 13.2 — POST /api/v1/book/otp/send: per-IP SMS-bomb guard (3 / 15 min).
    // Window is 15 minutes → Retry-After 900. This is the IP-layer defence complementing
    // the per-phone rate limit inside PhoneOtpService.
    @Nested
    @DisplayName("POST /api/v1/book/otp/send — 3/15min SMS-bomb guard")
    class OtpSendEndpoint {

        @Test
        @DisplayName("routes to otpSendBuckets and passes through when within limit")
        void should_routeToOtpSendBuckets_when_withinLimit() throws Exception {
            log.debug("Arrange: otpSendBuckets returns a bucket that allows consumption");
            when(otpSendBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request  = postRequest("/api/v1/book/otp/send");
            var response = new MockHttpServletResponse();
            var chain    = new MockFilterChain();

            log.debug("Act: doFilterInternal for POST /book/otp/send within limit");
            doFilter(request, response, chain);

            assertThat(response.getStatus())
                    .as("status must be 200 when otp-send bucket allows the request")
                    .isEqualTo(200);
            assertThat(chain.getRequest())
                    .as("filter chain must be forwarded when the bucket allows the request")
                    .isNotNull();
            verify(otpSendBuckets).get(REMOTE_ADDR);
            verifyNoInteractions(supportContactBuckets);
            verifyNoInteractions(loginBuckets);
        }

        @Test
        @DisplayName("returns 429 with 900s Retry-After when otp-send called over the limit")
        void should_return429_when_otpSendCalledOverLimit() throws Exception {
            // 3 / 15 min cap: first three pass, the fourth is throttled. Retry-After mirrors
            // the 15-minute otp-send window (900 s).
            log.debug("Arrange: otpSendBuckets allows 3 then denies the 4th");
            when(otpSendBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1))
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(ALLOW)
                    .thenReturn(DENY);

            MockHttpServletResponse lastResponse = null;
            MockFilterChain         lastChain    = null;

            log.debug("Act: send 4 POSTs to /book/otp/send from the same IP");
            for (int i = 0; i < 4; i++) {
                var request = postRequest("/api/v1/book/otp/send");
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);

                if (i < 3) {
                    assertThat(lastResponse.getStatus())
                            .as("request %d must not be 429 — bucket not yet exhausted", i + 1)
                            .isNotEqualTo(429);
                }
            }

            assertThat(lastResponse.getStatus())
                    .as("4th request must be 429 — otp-send bucket exhausted (3/15min)")
                    .isEqualTo(429);
            assertThat(lastResponse.getHeader("Retry-After"))
                    .as("Retry-After must reflect the 15-minute otp-send window")
                    .isEqualTo("900");
            assertThat(lastResponse.getContentAsString()).isEqualTo("{\"error\":\"Too many requests\"}");
            assertThat(lastChain.getRequest())
                    .as("filter chain must not be forwarded on the throttled request")
                    .isNull();
            verify(otpSendBuckets, times(4)).get(REMOTE_ADDR);
            verifyNoInteractions(loginBuckets);
        }

        @Test
        @DisplayName("POST /api/v1/book/otp/verify IS rate-limited per-IP (internal verify bucket, not otpSendBuckets)")
        void should_rateLimit_when_postOtpVerify() throws Exception {
            // CRITICAL-fix IP layer: /verify is throttled by an internal verify bucket
            // (10 / 15 min), NOT by the injected otpSendBuckets. Fire well above the cap
            // from one IP and assert at least one request is throttled (429) and not
            // forwarded — and that the /send bucket is never consulted for a /verify path.
            log.debug("Arrange: fire many POST /book/otp/verify from one IP — internal verify bucket must throttle");

            MockHttpServletResponse lastResponse = null;
            MockFilterChain lastChain = null;
            boolean anyThrottled = false;

            for (int i = 0; i < 25; i++) {
                var request  = postRequest("/api/v1/book/otp/verify");
                lastResponse = new MockHttpServletResponse();
                lastChain    = new MockFilterChain();
                doFilter(request, lastResponse, lastChain);
                if (lastResponse.getStatus() == 429) {
                    anyThrottled = true;
                    break;
                }
            }

            assertThat(anyThrottled)
                    .as("POST /book/otp/verify must be IP-throttled by the internal verify bucket")
                    .isTrue();
            assertThat(lastResponse.getStatus())
                    .as("the throttled verify request must return 429")
                    .isEqualTo(429);
            assertThat(lastResponse.getHeader("Retry-After"))
                    .as("Retry-After must reflect the 15-minute verify window")
                    .isEqualTo("900");
            assertThat(lastChain.getRequest())
                    .as("the throttled verify request must NOT be forwarded down the chain")
                    .isNull();
            // /verify must never consume the /send bucket.
            verifyNoInteractions(otpSendBuckets);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("GET /api/v1/masters/{id}/slots + /working-days — master-availability reads")
    class MasterAvailabilityReads {

        /**
         * Perf HIGH-1(b) / security — {@code /working-days} was previously UNTHROTTLED: nothing in this
         * filter matched {@code /api/v1/masters/**} except the {@code /slots} suffix, and the booking-write
         * bucket only covers {@code /api/v1/bookings}. Its {@code master-bookable-days} cache is keyed on
         * the RAW client {@code from}/{@code to}, so an authenticated caller rotating {@code from} by a day
         * could force unbounded cache misses (4 DB queries + a slot walk each) and evict every legitimate
         * entry. Both availability reads now share the {@code slotsBuckets} per-IP bucket.
         */
        @Test
        @DisplayName("GET /working-days consumes the shared slots bucket")
        void should_consumeSlotsBucket_when_workingDaysRequested() throws Exception {
            when(slotsBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID() + "/working-days");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(slotsBuckets, times(1)).get(REMOTE_ADDR);
            assertThat(chain.getRequest())
                    .as("an allowed working-days read is forwarded down the chain")
                    .isNotNull();
        }

        @Test
        @DisplayName("GET /working-days returns 429 when the bucket is exhausted")
        void should_return429_when_workingDaysBucketExhausted() throws Exception {
            when(slotsBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID() + "/working-days");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(chain.getRequest())
                    .as("a throttled working-days read must NOT reach the controller")
                    .isNull();
        }

        @Test
        @DisplayName("HEAD /slots and /working-days consume the shared slots bucket and 429 when exhausted")
        void should_return429_when_slotsHeadBucketExhausted() throws Exception {
            when(slotsBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            for (String suffix : new String[] {"/slots", "/working-days"}) {
                var request = new MockHttpServletRequest("HEAD",
                        "/api/v1/masters/" + java.util.UUID.randomUUID() + suffix);
                request.setRemoteAddr(REMOTE_ADDR);
                var response = new MockHttpServletResponse();
                var chain = new MockFilterChain();

                doFilter(request, response, chain);

                assertThat(response.getStatus()).as("HEAD %s", suffix).isEqualTo(429);
                assertThat(chain.getRequest()).as("throttled HEAD %s must not reach the controller", suffix).isNull();
            }
        }

        @Test
        @DisplayName("GET /slots still consumes the same bucket (unchanged)")
        void should_consumeSlotsBucket_when_slotsRequested() throws Exception {
            when(slotsBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);

            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID() + "/slots");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(slotsBuckets, times(1)).get(REMOTE_ADDR);
        }

        @Test
        @DisplayName("an unrelated GET under /api/v1/masters/ is NOT throttled by the availability bucket")
        void should_notConsumeSlotsBucket_when_otherMasterReadRequested() throws Exception {
            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID() + "/effective-schedule");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verifyNoInteractions(slotsBuckets);
            assertThat(chain.getRequest()).isNotNull();
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("Path matching — decoded + normalized, not raw getRequestURI()")
    class PercentEncodingAndNormalizationBypass {

        /**
         * SEC — the rule matcher must run on the DECODED + NORMALIZED path (as Spring MVC routes)
         * rather than the raw, percent-encoded {@code getRequestURI()}. Otherwise an equivalent
         * encoding that MVC still routes to the throttled handler slips past the rule. These tests
         * pin every threat class the fix closes: percent-encoding of a rule literal, the pre-existing
         * login brute-force limiter, {@code .} and {@code //} normalization, and no over-matching.
         */
        @Test
        @DisplayName("GET /working%2ddays is throttled identically to /working-days")
        void should_throttle_when_workingDays_path_is_percent_encoded() throws Exception {
            when(slotsBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID() + "/working%2ddays");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(slotsBuckets, times(1)).get(REMOTE_ADDR);
            assertThat(response.getStatus())
                    .as("percent-encoded /working%2ddays must hit the same slots bucket and be throttled")
                    .isEqualTo(429);
            assertThat(chain.getRequest())
                    .as("a throttled encoded working-days read must NOT reach the controller")
                    .isNull();
        }

        @Test
        @DisplayName("POST /api/v1/auth/logi%6e hits the login bucket (brute-force limiter cannot be bypassed)")
        void should_throttle_when_login_path_is_percent_encoded() throws Exception {
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = postRequest("/api/v1/auth/logi%6e");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(loginBuckets, times(1)).get(REMOTE_ADDR);
            assertThat(response.getStatus())
                    .as("percent-encoded /logi%6e must hit the login bucket and be throttled")
                    .isEqualTo(429);
            assertThat(chain.getRequest())
                    .as("a throttled encoded login must NOT reach the controller")
                    .isNull();
        }

        @Test
        @DisplayName("POST /api/v1/auth/./login normalizes to the login bucket")
        void should_throttle_when_login_path_has_dot_segment() throws Exception {
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = postRequest("/api/v1/auth/./login");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(loginBuckets, times(1)).get(REMOTE_ADDR);
            assertThat(response.getStatus())
                    .as("dot-segment /auth/./login must normalize to /auth/login and be throttled")
                    .isEqualTo(429);
            assertThat(chain.getRequest())
                    .as("a throttled normalized login must NOT reach the controller")
                    .isNull();
        }

        @Test
        @DisplayName("POST /api/v1//auth/login collapses the double slash to the login bucket")
        void should_throttle_when_login_path_has_double_slash() throws Exception {
            when(loginBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = postRequest("/api/v1//auth/login");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(loginBuckets, times(1)).get(REMOTE_ADDR);
            assertThat(response.getStatus())
                    .as("double-slash /api/v1//auth/login must collapse to /api/v1/auth/login and be throttled")
                    .isEqualTo(429);
            assertThat(chain.getRequest())
                    .as("a throttled collapsed login must NOT reach the controller")
                    .isNull();
        }

        @Test
        @DisplayName("GET /working-days;jsessionid=… strips the matrix segment and still hits the slots bucket")
        void should_throttle_when_workingDays_carriesMatrixParameter() throws Exception {
            // UrlPathHelper.removeSemicolonContent = true strips ;matrix content before matching, so a
            // container that surfaces a ;jsessionid on the last segment cannot smuggle the request past
            // the availability throttle (raw getRequestURI() would end in ";jsessionid=…", not
            // "/working-days", and would have fallen through unthrottled).
            when(slotsBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);

            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID()
                    + "/working-days;jsessionid=0123456789ABCDEF");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verify(slotsBuckets, times(1)).get(REMOTE_ADDR);
            assertThat(response.getStatus())
                    .as("the matrix-parameter suffix is stripped, so /working-days still matches and throttles")
                    .isEqualTo(429);
            assertThat(chain.getRequest())
                    .as("a throttled matrix-decorated working-days read must NOT reach the controller")
                    .isNull();
        }

        @Test
        @DisplayName("two distinct IPs get independent slots buckets for /working-days (per-IP capacity)")
        void should_useIndependentSlotsBuckets_when_workingDaysFromTwoIps() throws Exception {
            // The availability throttle is per-IP: one IP exhausting its slots bucket must not throttle
            // another IP's booking-calendar reads.
            String ipA = "11.11.11.11";
            String ipB = "22.22.22.22";
            Bucket bucketA = org.mockito.Mockito.mock(Bucket.class);
            Bucket bucketB = org.mockito.Mockito.mock(Bucket.class);
            when(slotsBuckets.get(ipA)).thenReturn(bucketA);
            when(slotsBuckets.get(ipB)).thenReturn(bucketB);
            when(bucketA.tryConsumeAndReturnRemaining(1)).thenReturn(DENY); // A exhausted
            when(bucketB.tryConsumeAndReturnRemaining(1)).thenReturn(ALLOW);  // B fresh

            var reqA = new MockHttpServletRequest("GET",
                    "/api/v1/masters/" + java.util.UUID.randomUUID() + "/working-days");
            reqA.setRemoteAddr(ipA);
            var respA = new MockHttpServletResponse();
            var chainA = new MockFilterChain();
            doFilter(reqA, respA, chainA);

            var reqB = new MockHttpServletRequest("GET",
                    "/api/v1/masters/" + java.util.UUID.randomUUID() + "/working-days");
            reqB.setRemoteAddr(ipB);
            var respB = new MockHttpServletResponse();
            var chainB = new MockFilterChain();
            doFilter(reqB, respB, chainB);

            assertThat(respA.getStatus()).as("IP A's exhausted slots bucket → 429").isEqualTo(429);
            assertThat(respB.getStatus()).as("IP B has its own fresh slots bucket → 200").isEqualTo(200);
            verify(slotsBuckets).get(ipA);
            verify(slotsBuckets).get(ipB);
        }

        @Test
        @DisplayName("no over-matching — an encoded path that decodes to something unrelated is NOT throttled")
        void should_notThrottle_when_encodedPathDecodesToUnrelatedRoute() throws Exception {
            // /eff%65ctive-schedule decodes to /effective-schedule — the SAME literal
            // should_notConsumeSlotsBucket_when_otherMasterReadRequested (above) already proves is
            // caught by NO bucket in this filter, so it must NOT be caught by the /slots or
            // /working-days availability rule either (guards against the fix over-matching after
            // decoding).
            //
            // NOT /serv%69ces (decodes to /services) as this test originally used: Phase 314 gave
            // GET /api/v1/masters/{masterId}/services its OWN bucket (catalogueBrowseBuckets), so
            // that path is no longer unrelated to every bucket in this filter — reusing it here
            // would make this test assert something false.
            var request = getRequest("/api/v1/masters/" + java.util.UUID.randomUUID()
                    + "/eff%65ctive-schedule");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verifyNoInteractions(slotsBuckets);
            verifyNoInteractions(loginBuckets);
            verifyNoInteractions(catalogueBrowseBuckets);
            assertThat(chain.getRequest())
                    .as("an unrelated decoded path must pass through untouched")
                    .isNotNull();
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("POST /api/v1/book/telegram/* (phase 407 D5)")
    class TelegramLinkEndpoints {

        private static final String LINK_TOKEN = "/api/v1/book/telegram/link-token";
        private static final String STATUS = "/api/v1/book/telegram/status";
        private static final String UNLINK = "/api/v1/book/telegram/unlink";

        /** Real filter, every injected bucket permissive; the telegram buckets get their production defaults. */
        private AuthRateLimitFilter realFilter() {
            return filterWithMediaCapacity(1_000_000);
        }

        private int fire(AuthRateLimitFilter real, String path, String ip) throws Exception {
            var request = new MockHttpServletRequest("POST", path);
            request.setRemoteAddr(ip);
            var response = new MockHttpServletResponse();
            real.doFilterInternal(request, response, new MockFilterChain());
            return response.getStatus();
        }

        @Test
        @DisplayName("link-token: 5 per IPv6 /64, a rotated interface id shares the bucket, another /64 does not")
        void should_shareLinkTokenBucketAcrossIpv6Slash64_when_interfaceIdRotates() throws Exception {
            AuthRateLimitFilter real = realFilter();
            for (int i = 1; i <= 5; i++) {
                assertThat(fire(real, LINK_TOKEN, "2001:db8:1:2::" + Integer.toHexString(i))).isEqualTo(200);
            }

            int samePrefix = fire(real, LINK_TOKEN, "2001:db8:1:2:ffff:ffff:ffff:ffff");
            int otherPrefix = fire(real, LINK_TOKEN, "2001:db8:1:3::1");

            assertThat(samePrefix).isEqualTo(429);
            assertThat(otherPrefix).isEqualTo(200);
        }

        @Test
        @DisplayName("status + unlink: one shared 30-token bucket per IPv6 /64, separate from link-token")
        void should_shareReadBucketAcrossStatusAndUnlink_when_samePrefix() throws Exception {
            AuthRateLimitFilter real = realFilter();
            for (int i = 1; i <= 30; i++) {
                String path = i % 2 == 0 ? STATUS : UNLINK;
                assertThat(fire(real, path, "2001:db8:5:6::" + Integer.toHexString(i))).isEqualTo(200);
            }

            int limited = fire(real, STATUS, "2001:db8:5:6::abcd");
            int linkTokenStillOpen = fire(real, LINK_TOKEN, "2001:db8:5:6::abcd");

            assertThat(limited).isEqualTo(429);
            assertThat(linkTokenStillOpen).isEqualTo(200);
        }
    }

    // Phone-first hardening AUTH-D27 (e): the login bucket counts an IPv6 client per /64 (IPv4 per address).
    @Nested
    @DisplayName("login — IPv6 /64 keying")
    class LoginIpv6PrefixKeying {

        private MockHttpServletResponse loginFrom(AuthRateLimitFilter subject, String remoteAddr) throws Exception {
            var request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
            request.setRemoteAddr(remoteAddr);
            var response = new MockHttpServletResponse();
            subject.doFilterInternal(request, response, new MockFilterChain());
            return response;
        }

        @Test
        @DisplayName("should_return429OnFourthLogin_when_addressesShareIpv6Slash64")
        void should_return429OnFourthLogin_when_addressesShareIpv6Slash64() throws Exception {
            AuthRateLimitFilter subject = realFilter(3, 1_000_000, false);

            loginFrom(subject, "2001:db8:1:2::a");
            loginFrom(subject, "2001:db8:1:2::b");
            loginFrom(subject, "2001:db8:1:2::c");
            MockHttpServletResponse fourth = loginFrom(subject, "2001:db8:1:2:ffff::d");

            assertThat(fourth.getStatus()).isEqualTo(429);
        }

        @Test
        @DisplayName("should_passLogin_when_otherSlash64OrOtherIpv4")
        void should_passLogin_when_otherSlash64OrOtherIpv4() throws Exception {
            AuthRateLimitFilter subject = realFilter(3, 1_000_000, false);
            for (int i = 0; i < 3; i++) {
                loginFrom(subject, "2001:db8:1:2::" + (i + 1));
            }

            MockHttpServletResponse otherPrefix = loginFrom(subject, "2001:db8:1:3::1");
            MockHttpServletResponse ipv4 = loginFrom(subject, "203.0.113.9");

            assertThat(otherPrefix.getStatus()).isNotEqualTo(429);
            assertThat(ipv4.getStatus()).isNotEqualTo(429);
        }
    }

    // ==========================================================================
    @Nested
    @DisplayName("GET /api/v1/service-categories/approved (B539 / W050: public, catalogue-browse bucket)")
    class ApprovedCategoriesEndpoint {

        @Test
        @DisplayName("anonymous GET is charged on catalogueBrowseBuckets; 429 when exhausted")
        void should_return429_when_anonymousApprovedListBucketExhausted() throws Exception {
            when(catalogueBrowseBuckets.get(REMOTE_ADDR)).thenReturn(bucket);
            when(bucket.tryConsumeAndReturnRemaining(1)).thenReturn(DENY);
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(getRequest("/api/v1/service-categories/approved"), response, chain);

            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(chain.getRequest()).isNull();
        }

        @Test
        @DisplayName("a Bearer-carrying GET is deferred (not charged here), like the other catalogue-browse reads")
        void should_deferCharge_when_bearerPresent() throws Exception {
            var request = getRequest("/api/v1/service-categories/approved");
            request.addHeader("Authorization", "Bearer some.jwt.token");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();

            doFilter(request, response, chain);

            verifyNoInteractions(catalogueBrowseBuckets);
            assertThat(chain.getRequest()).isNotNull();
        }
    }
}
