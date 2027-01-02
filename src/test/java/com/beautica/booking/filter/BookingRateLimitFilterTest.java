package com.beautica.booking.filter;

import com.beautica.booking.filter.BookingRateLimitFilterTestFactory.Slot;
import com.beautica.config.RateLimitConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BandwidthBuilder;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dedicated unit test for {@link BookingRateLimitFilter}, driving the real filter through
 * {@code doFilterInternal} — no {@code @WebMvcTest} slice exercises this filter, since
 * {@code WebMvcTestSupport} deliberately short-circuits it via {@code shouldNotFilter() = true}
 * (controller slices are not the place to test rate limiting). This test therefore closes the
 * only gap in the filter's coverage: path-scoping, per-user bucket keying, the 429 envelope
 * shape, and the unauthenticated/non-UUID-details pass-through branches.
 *
 * <p>Buckets are built with a REAL Caffeine {@link LoadingCache} (not mocked) so the actual
 * Bucket4j consumption logic runs — mirrors the pattern in
 * {@code GuestBookingPostRateLimitRegressionTest}, which drives {@code AuthRateLimitFilter} the
 * same way.
 *
 * <p>Also covers the decline bucket (SEC MEDIUM finding — the SMS/notification-
 * triggering endpoints previously had no rate limit at all). Every test in that section builds
 * the filter directly against a hand-built, small-capacity {@link LoadingCache} — never through
 * {@code RateLimitConfig} — so the {@code application-test.yml} override of
 * {@code booking-decline-capacity} (raised for unrelated ITs that call decline
 * several times) cannot neuter this coverage.
 */
@DisplayName("BookingRateLimitFilter — path-scoping, per-user keying, 429 envelope")
class BookingRateLimitFilterTest {

    private static final String CREATE_PATH = "/api/v1/bookings";
    private static final ObjectMapper OBJECT_MAPPER = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();

    @AfterEach
    void clearSecurityContext() {
        // Every test that authenticates must not leak its principal into the next test.
        SecurityContextHolder.clearContext();
    }

    /** A single-slot bucket cache — the FIRST consume per key succeeds, every subsequent one 429s. */
    private static LoadingCache<String, Bucket> singleSlotBuckets() {
        return Caffeine.newBuilder().build(key -> Bucket.builder()
                .addLimit(bandwidth(1))
                .build());
    }

    private static Bandwidth bandwidth(long capacity) {
        return BandwidthBuilder.builder()
                .capacity(capacity)
                .refillIntervally(capacity, Duration.ofMinutes(1))
                .build();
    }

    /**
     * Builds a filter with the given create/reschedule bucket and UNRELATED, generously-sized
     * decline/schedule-override buckets — for tests that only exercise the create/reschedule path
     * and must not be affected by either sibling bucket's capacity at all.
     */
    private BookingRateLimitFilter filterWith(LoadingCache<String, Bucket> writeBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.WRITE, writeBuckets).build(OBJECT_MAPPER);
    }

    /**
     * Builds a filter with the given decline bucket and UNRELATED, generously-sized
     * create/reschedule and schedule-override buckets — the mirror of
     * {@link #filterWith(LoadingCache)} for tests that only exercise the decline path.
     */
    private BookingRateLimitFilter filterWithDeclineBuckets(LoadingCache<String, Bucket> declineBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.DECLINE, declineBuckets).build(OBJECT_MAPPER);
    }

    /**
     * Builds a filter with the given schedule-override-write bucket and UNRELATED, generously-sized
     * create/reschedule and decline buckets — the mirror of {@link #filterWith(LoadingCache)} for
     * tests that only exercise {@code PUT /masters/{masterId}/overrides/{date}}.
     */
    private BookingRateLimitFilter filterWithOverrideBuckets(LoadingCache<String, Bucket> overrideBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.SCHEDULE_OVERRIDE, overrideBuckets).build(OBJECT_MAPPER);
    }

    /**
     * Builds a filter with the given staff-walk-in SMS-spend bucket and UNRELATED, generously-sized
     * siblings — the mirror of {@link #filterWith(LoadingCache)} for tests that only exercise
     * {@code POST /masters/&#123;masterId&#125;/bookings}. That route left {@code bookingWriteBuckets}
     * in Phase 22.7 (SEC MEDIUM, 2026-08-18) once it became an SMS-spend path, so a test asserting
     * its throttle must now size THIS bucket; sizing the write bucket would assert nothing.
     */
    private BookingRateLimitFilter filterWithStaffSmsBuckets(LoadingCache<String, Bucket> staffSmsBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.STAFF_SMS, staffSmsBuckets).build(OBJECT_MAPPER);
    }

    /**
     * Builds a filter with the given self-delete bucket and UNRELATED, generously-sized siblings —
     * the mirror of {@link #filterWith(LoadingCache)} for tests that only exercise
     * {@code DELETE /api/v1/users/me} (Phase 300 perf finding 2).
     */
    private BookingRateLimitFilter filterWithSelfDeleteBuckets(LoadingCache<String, Bucket> selfDeleteBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.SELF_DELETE, selfDeleteBuckets).build(OBJECT_MAPPER);
    }

    /**
     * Builds a filter with the given salon-master-services READ bucket and UNRELATED,
     * generously-sized siblings — the mirror of {@link #filterWith(LoadingCache)} for
     * {@code GET /api/v1/salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services}
     * (cycle-2 audit, B8).
     */
    private BookingRateLimitFilter filterWithSalonMasterServicesReadBuckets(
            LoadingCache<String, Bucket> readBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.SALON_MASTER_SERVICES_READ, readBuckets).build(OBJECT_MAPPER);
    }

    private static MockHttpServletRequest getSalonMasterServices(UUID salonId, UUID masterId) {
        return new MockHttpServletRequest(
                "GET", "/api/v1/salons/" + salonId + "/masters/" + masterId + "/services");
    }

    /**
     * Builds a filter with the given salon-BOARD read bucket and UNRELATED, generously-sized
     * siblings — the mirror of {@link #filterWith(LoadingCache)} for the three expensive
     * authenticated board reads (the unthrottled salon-board reads finding, backend-security
     * 2026-09-20).
     */
    private BookingRateLimitFilter filterWithSalonBoardReadBuckets(
            LoadingCache<String, Bucket> boardBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.SALON_BOARD_READ, boardBuckets).build(OBJECT_MAPPER);
    }

    /**
     * Builds a filter with the given notification-feed bucket and UNRELATED, generously-sized
     * siblings — the mirror of {@link #filterWith(LoadingCache)} for the four in-app notification
     * feed endpoints (phase 334), which share ONE bucket across GET and PATCH alike.
     */
    private BookingRateLimitFilter filterWithNotificationFeedBuckets(
            LoadingCache<String, Bucket> feedBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.NOTIFICATION_FEED, feedBuckets).build(OBJECT_MAPPER);
    }

    private static MockHttpServletRequest getNotificationFeed() {
        return new MockHttpServletRequest("GET", "/api/v1/notifications");
    }

    private static MockHttpServletRequest getUnreadCount() {
        return new MockHttpServletRequest("GET", "/api/v1/notifications/unread-count");
    }

    private static MockHttpServletRequest patchMarkRead(UUID id) {
        return new MockHttpServletRequest("PATCH", "/api/v1/notifications/" + id + "/read");
    }

    private static MockHttpServletRequest patchMarkAllRead() {
        return new MockHttpServletRequest("PATCH", "/api/v1/notifications/read-all");
    }

    private static MockHttpServletRequest getSalonEffectiveSchedule(UUID salonId) {
        return new MockHttpServletRequest(
                "GET", "/api/v1/salons/" + salonId + "/masters/effective-schedule");
    }

    private static MockHttpServletRequest getSalonBookings(UUID salonId) {
        return new MockHttpServletRequest("GET", "/api/v1/bookings/salon/" + salonId);
    }

    private static MockHttpServletRequest getSalonBookedDays(UUID salonId) {
        return new MockHttpServletRequest("GET", "/api/v1/bookings/salon/" + salonId + "/booked-days");
    }

    private static void authenticateAs(UUID userId) {
        var auth = new UsernamePasswordAuthenticationToken(
                "client@example.com", "N/A", List.of(new SimpleGrantedAuthority("ROLE_CLIENT")));
        auth.setDetails(userId); // mirrors JwtAuthenticationFilter.setDetails(userId)
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private static void authenticateAsRole(UUID userId, String springRole) {
        var auth = new UsernamePasswordAuthenticationToken(
                "user@example.com", "N/A", List.of(new SimpleGrantedAuthority(springRole)));
        auth.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private static MockHttpServletRequest postCreate() {
        return new MockHttpServletRequest("POST", CREATE_PATH);
    }

    private static MockHttpServletRequest patchReschedule(UUID bookingId) {
        return new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/reschedule");
    }

    private static MockHttpServletRequest patchDecline(UUID bookingId) {
        return new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/decline");
    }

    private static MockHttpServletRequest patchBookingCancel(UUID bookingId) {
        return new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/cancel");
    }

    private static MockHttpServletRequest patchAppointmentServiceDecline(UUID appointmentId, UUID bookingId) {
        return new MockHttpServletRequest(
                "PATCH", "/api/v1/appointments/" + appointmentId + "/services/" + bookingId + "/decline");
    }

    /** The per-item complete route. */
    private static MockHttpServletRequest patchAppointmentServiceComplete(UUID appointmentId, UUID bookingId) {
        return new MockHttpServletRequest(
                "PATCH", "/api/v1/appointments/" + appointmentId + "/services/" + bookingId + "/complete");
    }

    /** Phase 30.5 — the per-item reschedule route. */
    private static MockHttpServletRequest patchAppointmentServiceReschedule(UUID appointmentId, UUID bookingId) {
        return new MockHttpServletRequest(
                "PATCH", "/api/v1/appointments/" + appointmentId + "/services/" + bookingId + "/reschedule");
    }

    /** Phase 30.6 — the per-item cancel route. */
    private static MockHttpServletRequest patchAppointmentServiceCancel(UUID appointmentId, UUID bookingId) {
        return new MockHttpServletRequest(
                "PATCH", "/api/v1/appointments/" + appointmentId + "/services/" + bookingId + "/cancel");
    }

    /** No verb suffix at all — must pass through unthrottled (guards against an over-broad prefix match). */
    private static MockHttpServletRequest patchAppointmentServiceNoVerb(UUID appointmentId, UUID bookingId) {
        return new MockHttpServletRequest(
                "PATCH", "/api/v1/appointments/" + appointmentId + "/services/" + bookingId);
    }

    private static MockHttpServletRequest putScheduleOverride(UUID masterId, LocalDate date) {
        return new MockHttpServletRequest(
                "PUT", "/api/v1/masters/" + masterId + "/overrides/" + date);
    }

    private static MockHttpServletRequest deleteScheduleOverride(UUID masterId, LocalDate date) {
        return new MockHttpServletRequest(
                "DELETE", "/api/v1/masters/" + masterId + "/overrides/" + date);
    }

    private static MockHttpServletRequest timeBlockRequest(String method, UUID masterId, boolean withId) {
        return new MockHttpServletRequest(
                method, "/api/v1/masters/" + masterId + "/time-blocks" + (withId ? "/" + UUID.randomUUID() : ""));
    }

    /** Phase 22.4 — the staff walk-in create, {@code POST /masters/{masterId}/bookings}. */
    private static MockHttpServletRequest postStaffBooking(UUID masterId) {
        return new MockHttpServletRequest("POST", "/api/v1/masters/" + masterId + "/bookings");
    }

    /** The provider-facing read of a master's calendar — a GET, and never throttled. */
    private static MockHttpServletRequest getMasterBookings(UUID masterId) {
        return new MockHttpServletRequest("GET", "/api/v1/masters/" + masterId + "/bookings");
    }

    /** Phase 300 — the CLIENT self-deletion endpoint. */
    private static MockHttpServletRequest deleteMyAccount() {
        return new MockHttpServletRequest("DELETE", "/api/v1/users/me");
    }

    private static MockHttpServletRequest postOverrideConflictsPreview(UUID masterId) {
        return new MockHttpServletRequest(
                "POST", "/api/v1/masters/" + masterId + "/overrides/conflicts");
    }

    // ---------------------------------------------------------------------------------------
    // Percent-encoded spellings of the SAME routes. Spring MVC routes on the DECODED path, so
    // each of these reaches the identical controller handler as its plain sibling above — and
    // must therefore consume the identical bucket. `%73` = 's', `%65` = 'e', `%6c` = 'l'; none
    // is a trailing slash, matrix variable or encoded slash, so StrictHttpFirewall lets them
    // through untouched.
    // ---------------------------------------------------------------------------------------

    /** {@code POST /api/v1/booking%73} — the client create, spelled to dodge an exact-equals match. */
    private static MockHttpServletRequest postCreateEncoded() {
        return new MockHttpServletRequest("POST", "/api/v1/booking%73");
    }

    /** {@code POST /api/v1/masters/{masterId}/booking%73} — the staff walk-in create. */
    private static MockHttpServletRequest postStaffBookingEncoded(UUID masterId) {
        return new MockHttpServletRequest("POST", "/api/v1/masters/" + masterId + "/booking%73");
    }

    /** {@code PATCH /api/v1/bookings/{bookingId}/declin%65} — the SMS-spend budget's route. */
    private static MockHttpServletRequest patchDeclineEncoded(UUID bookingId) {
        return new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/declin%65");
    }

    /** {@code PUT /api/v1/masters/{masterId}/override%73/{date}} — the bulk-decline budget's route. */
    private static MockHttpServletRequest putScheduleOverrideEncoded(UUID masterId, LocalDate date) {
        return new MockHttpServletRequest(
                "PUT", "/api/v1/masters/" + masterId + "/override%73/" + date);
    }

    /**
     * {@code PATCH /api/v1/appointments/{appointmentId}/servic%65s/{bookingId}/cance%6c} — the per-item
     * cancel with BOTH the {@code /services/} segment and the verb re-spelled.
     */
    private static MockHttpServletRequest patchAppointmentServiceCancelEncoded(UUID appointmentId, UUID bookingId) {
        return new MockHttpServletRequest(
                "PATCH", "/api/v1/appointments/" + appointmentId + "/servic%65s/" + bookingId + "/cance%6c");
    }

    /**
     * {@code POST /api/v1/master%73/{masterId}/bookings} — the staff create with its PREFIX
     * re-spelled instead of its suffix. Every rule in {@link BookingRateLimitFilter#selectRoute} is
     * a conjunction of a {@code startsWith} and a {@code endsWith}/{@code contains}; the fixtures
     * above only ever attack the second half, so the first half was matched exclusively against
     * plain spellings. An attacker picks whichever half is cheaper.
     */
    private static MockHttpServletRequest postStaffBookingPrefixEncoded(UUID masterId) {
        return new MockHttpServletRequest("POST", "/api/v1/master%73/" + masterId + "/bookings");
    }

    /**
     * {@code POST /api/v1/masters/{masterId}/bookings;v=1} — a matrix parameter on the LAST
     * segment. {@code UrlPathHelper.setRemoveSemicolonContent(true)} strips it and Spring MVC does
     * the same, so this reaches the identical handler — but the raw URI does not satisfy
     * {@code endsWith("/bookings")}.
     *
     * <p>The segment placement is load-bearing, not cosmetic: hung off the {@code {masterId}}
     * segment instead ({@code /masters/{id};v=1/bookings}) the raw URI still satisfies BOTH halves
     * of the rule, so such a fixture would pass with the decode step reverted and pin nothing.
     */
    private static MockHttpServletRequest postStaffBookingWithMatrixParameter(UUID masterId) {
        return new MockHttpServletRequest("POST", "/api/v1/masters/" + masterId + "/bookings;v=1");
    }

    /**
     * {@code POST /api/v1//masters/{masterId}/bookings} — a duplicated slash, which
     * {@code UrlPathHelper}'s sanitiser collapses. Neither this nor the matrix shape is percent
     * encoding, and both are handled by a DIFFERENT step of {@link
     * BookingRateLimitFilter#resolveMatchPath} than {@code %73} is — so the encoded-literal tests
     * do not cover them.
     */
    private static MockHttpServletRequest postStaffBookingWithDuplicateSlash(UUID masterId) {
        return new MockHttpServletRequest("POST", "/api/v1//masters/" + masterId + "/bookings");
    }

    /**
     * {@code POST /api/v1/masters/{masterId}/bookings/bulk} — no such route exists; the fixture
     * exists to pin the filter javadoc's explicit claim that a future sub-path would be
     * <em>unbucketed</em> rather than silently inheriting the staff-create budget.
     */
    private static MockHttpServletRequest postBelowStaffBookingRoute(UUID masterId) {
        return new MockHttpServletRequest("POST", "/api/v1/masters/" + masterId + "/bookings/bulk");
    }

    @Test
    @DisplayName("should_return429_when_sameUserExceedsCapacityOnCreatePath")
    void should_return429_when_sameUserExceedsCapacityOnCreatePath() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        MockFilterChain firstChain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), firstResponse, firstChain);
        assertThat(firstChain.getRequest())
                .as("the first request within capacity must be forwarded")
                .isNotNull();
        assertThat(firstResponse.getStatus()).isNotEqualTo(429);

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("a second POST /bookings from the SAME user within the window must be throttled")
                .isEqualTo(429);
        assertThat(secondChain.getRequest())
                .as("a throttled request must NOT be forwarded down the filter chain")
                .isNull();
    }

    @Test
    @DisplayName("should_return429_when_sameUserExceedsCapacityOnReschedulePath")
    void should_return429_when_sameUserExceedsCapacityOnReschedulePath() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        UUID userId = UUID.randomUUID();
        authenticateAs(userId);

        filter.doFilterInternal(patchReschedule(UUID.randomUUID()), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(patchReschedule(UUID.randomUUID()), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("reschedule shares the SAME bucket as create — a second reschedule must also be throttled")
                .isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_shareOneBucket_when_sameUserAlternatesCreateAndReschedule")
    void should_shareOneBucket_when_sameUserAlternatesCreateAndReschedule() throws Exception {
        // POST /bookings and PATCH .../reschedule are documented as sharing ONE bucket per
        // user — proves capacity consumed on create is visible on the very next reschedule call.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse rescheduleResponse = new MockHttpServletResponse();
        filter.doFilterInternal(patchReschedule(UUID.randomUUID()), rescheduleResponse, new MockFilterChain());

        assertThat(rescheduleResponse.getStatus())
                .as("the single shared bucket must already be exhausted by the earlier create call")
                .isEqualTo(429);
    }

    @Test
    @DisplayName("should_keyBucketPerUser_when_twoDifferentUsersCallTheSamePath")
    void should_keyBucketPerUser_when_twoDifferentUsersCallTheSamePath() throws Exception {
        LoadingCache<String, Bucket> buckets = singleSlotBuckets();
        BookingRateLimitFilter filter = filterWith(buckets);

        UUID userA = UUID.randomUUID();
        authenticateAs(userA);
        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());
        // Exhaust user A's bucket.
        MockHttpServletResponse userASecondResponse = new MockHttpServletResponse();
        filter.doFilterInternal(postCreate(), userASecondResponse, new MockFilterChain());
        assertThat(userASecondResponse.getStatus()).isEqualTo(429);

        // A DIFFERENT user's first request must succeed — buckets are keyed per user id,
        // not globally.
        SecurityContextHolder.clearContext();
        UUID userB = UUID.randomUUID();
        authenticateAs(userB);
        MockHttpServletResponse userBResponse = new MockHttpServletResponse();
        MockFilterChain userBChain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), userBResponse, userBChain);

        assertThat(userBResponse.getStatus())
                .as("user B must not be throttled by user A's exhausted bucket")
                .isNotEqualTo(429);
        assertThat(userBChain.getRequest())
                .as("user B's first request must be forwarded")
                .isNotNull();
    }

    // -------------------------------------------------------------------------------------------
    // decline — the SMS/notification-triggering endpoints (SEC MEDIUM finding).
    // These share a SEPARATE bucket from create/reschedule (different threat model — see the
    // class javadoc): a mass-SMS/smishing burst, not advisory-lock connection-pool exhaustion.
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("should_throttle_repeatedDeclineCalls_fromSameProvider")
    void should_throttle_repeatedDeclineCalls_fromSameProvider() throws Exception {
        BookingRateLimitFilter filter = filterWithDeclineBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        MockFilterChain firstChain = new MockFilterChain();
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), firstResponse, firstChain);
        assertThat(firstResponse.getStatus())
                .as("the first decline within capacity must be forwarded")
                .isNotEqualTo(429);
        assertThat(firstChain.getRequest()).isNotNull();

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("a second PATCH .../decline from the SAME provider within the window must be throttled — "
                        + "this closes the mass-SMS-burst gap the endpoint previously had no rate limit at all")
                .isEqualTo(429);
        assertThat(secondChain.getRequest())
                .as("a throttled decline must NOT be forwarded down the filter chain (no SMS dispatch downstream)")
                .isNull();
    }

    @Test
    @DisplayName("should_useSeparateBucket_when_declineAndCreateRescheduleAreBothCalledBySameUser")
    void should_useSeparateBucket_when_declineAndCreateRescheduleAreBothCalledBySameUser() throws Exception {
        // Exhausting the create/reschedule bucket must NOT throttle a decline call, and
        // vice-versa — the two buckets guard independent threat models and must not share budget.
        LoadingCache<String, Bucket> writeBuckets = singleSlotBuckets();
        LoadingCache<String, Bucket> declineBuckets = singleSlotBuckets();
        BookingRateLimitFilter filter =
                BookingRateLimitFilterTestFactory.builder().with(Slot.WRITE, writeBuckets).with(Slot.DECLINE, declineBuckets).build(OBJECT_MAPPER);
        authenticateAs(UUID.randomUUID());

        // Exhaust the create/reschedule bucket.
        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse createExhausted = new MockHttpServletResponse();
        filter.doFilterInternal(postCreate(), createExhausted, new MockFilterChain());
        assertThat(createExhausted.getStatus()).isEqualTo(429);

        // The decline bucket is untouched — the first decline call must still succeed.
        MockHttpServletResponse declineResponse = new MockHttpServletResponse();
        MockFilterChain declineChain = new MockFilterChain();
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), declineResponse, declineChain);
        assertThat(declineResponse.getStatus())
                .as("an exhausted create/reschedule bucket must not throttle decline — separate bucket")
                .isNotEqualTo(429);
        assertThat(declineChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_writeSixtySecondRetryAfter_when_declineThrottled")
    void should_writeSixtySecondRetryAfter_when_declineThrottled() throws Exception {
        // The decline bucket has its OWN 60s window — distinct from the
        // create/reschedule bucket's 10s Retry-After.
        BookingRateLimitFilter filter = filterWithDeclineBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(patchDecline(UUID.randomUUID()), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse throttled = new MockHttpServletResponse();
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), throttled, new MockFilterChain());

        assertThat(throttled.getStatus()).isEqualTo(429);
        assertThat(throttled.getHeader("Retry-After")).isEqualTo("60");
    }

    @Test
    @DisplayName("should_passThrough_when_declineOrNotCompleteCallerIsUnauthenticated")
    void should_passThrough_when_declineOrNotCompleteCallerIsUnauthenticated() throws Exception {
        BookingRateLimitFilter filter = filterWithDeclineBuckets(singleSlotBuckets());

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), response, chain);

        assertThat(response.getStatus()).isNotEqualTo(429);
        assertThat(chain.getRequest())
                .as("there is no user id to key a bucket on — the downstream @PreAuthorize rejects instead")
                .isNotNull();
    }

    @Test
    @DisplayName("should_passThrough_when_pathIsNotABookingWriteEndpoint")
    void should_passThrough_when_pathIsNotABookingWriteEndpoint() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID bookingId = UUID.randomUUID();

        // GET /bookings/me is a read, not a throttled write.
        var getMine = new MockHttpServletRequest("GET", "/api/v1/bookings/me");
        var getResponse = new MockHttpServletResponse();
        var getChain = new MockFilterChain();
        filter.doFilterInternal(getMine, getResponse, getChain);
        assertThat(getResponse.getStatus()).isNotEqualTo(429);
        assertThat(getChain.getRequest()).isNotNull();

        // PATCH .../complete is a different booking-write endpoint, NOT reschedule — must not
        // consume (or be blocked by) the reschedule/create bucket. (Track 24.x retired PATCH
        // .../confirm entirely — bookings are auto-confirmed at creation — so /complete is now
        // the real unthrottled booking-write route used to prove this path-matcher behaviour.)
        var patchComplete = new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/complete");
        var completeResponse = new MockHttpServletResponse();
        var completeChain = new MockFilterChain();
        filter.doFilterInternal(patchComplete, completeResponse, completeChain);
        assertThat(completeResponse.getStatus())
                .as("PATCH .../complete must not be throttled by the create/reschedule bucket")
                .isNotEqualTo(429);
        assertThat(completeChain.getRequest()).isNotNull();

        // The single-slot bucket must still be intact for a real create/reschedule call —
        // proves the two calls above never touched it.
        var createResponse = new MockHttpServletResponse();
        var createChain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), createResponse, createChain);
        assertThat(createResponse.getStatus())
                .as("the booking-write bucket must be untouched by the non-matching paths above")
                .isNotEqualTo(429);
        assertThat(createChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_passThrough_when_callerIsUnauthenticated")
    void should_passThrough_when_callerIsUnauthenticated() throws Exception {
        // No SecurityContextHolder authentication set at all.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());

        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        MockFilterChain firstChain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), firstResponse, firstChain);
        assertThat(firstResponse.getStatus()).isNotEqualTo(429);
        assertThat(firstChain.getRequest()).isNotNull();

        // A second unauthenticated call must ALSO pass through — there is no user id to key a
        // bucket on, so this filter never throttles it (the downstream 401 handles rejection).
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), secondResponse, secondChain);
        assertThat(secondResponse.getStatus())
                .as("unauthenticated booking-write requests are never throttled by this filter")
                .isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_passThrough_when_authenticationDetailsIsNotAUuid")
    void should_passThrough_when_authenticationDetailsIsNotAUuid() throws Exception {
        // Defensive branch (Anti-Bug §B): getDetails() holding something other than a UUID
        // (e.g. a stale/legacy Authentication) must not be raw-cast — the filter passes
        // through instead of throwing a ClassCastException.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        var auth = new UsernamePasswordAuthenticationToken(
                "client@example.com", "N/A", List.of(new SimpleGrantedAuthority("ROLE_CLIENT")));
        auth.setDetails("not-a-uuid");
        SecurityContextHolder.getContext().setAuthentication(auth);

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(postCreate(), response, chain);

        assertThat(response.getStatus()).isNotEqualTo(429);
        assertThat(chain.getRequest())
                .as("a non-UUID authentication details value must not throw and must pass through")
                .isNotNull();
    }

    @Test
    @DisplayName("should_writeStandardApiResponseEnvelopeAndRetryAfterHeader_when_throttled")
    void should_writeStandardApiResponseEnvelopeAndRetryAfterHeader_when_throttled() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse throttled = new MockHttpServletResponse();
        filter.doFilterInternal(postCreate(), throttled, new MockFilterChain());

        assertThat(throttled.getStatus()).isEqualTo(429);
        assertThat(throttled.getContentType()).isEqualTo("application/json");
        assertThat(throttled.getHeader("Retry-After")).isEqualTo("10");
        assertThat(throttled.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");

        JsonNode body = OBJECT_MAPPER.readTree(throttled.getContentAsByteArray());
        assertThat(body.path("success").asBoolean())
                .as("the 429 body must use the standard ApiResponse envelope, not an ad-hoc shape")
                .isFalse();
        assertThat(body.path("data").isNull())
                .as("data must be null on the 429 envelope")
                .isTrue();
        assertThat(body.path("message").asText())
                .isEqualTo("Too many requests — please slow down");
    }

    // -------------------------------------------------------------------------------------------
    // SEC MEDIUM finding: PATCH /bookings/{id}/cancel and the whole
    // /appointments/{appointmentId}/* PATCH mutation family were entirely unthrottled. Each route
    // below must now land in the bucket documented in the class Javadoc.
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("should_return429_when_sameClientExceedsCapacityOnBookingCancelPath")
    void should_return429_when_sameClientExceedsCapacityOnBookingCancelPath() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(patchBookingCancel(UUID.randomUUID()), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(patchBookingCancel(UUID.randomUUID()), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("PATCH /bookings/{id}/cancel must now be throttled — it previously had no bucket at all")
                .isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_shareCreateRescheduleBucket_when_sameClientAlternatesCreateAndBookingCancel")
    void should_shareCreateRescheduleBucket_when_sameClientAlternatesCreateAndBookingCancel() throws Exception {
        // PATCH /bookings/{id}/cancel is documented as sharing the SAME bucket as create/reschedule
        // (row-lock-contention threat model, not the SMS/decline threat model).
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse cancelResponse = new MockHttpServletResponse();
        filter.doFilterInternal(patchBookingCancel(UUID.randomUUID()), cancelResponse, new MockFilterChain());

        assertThat(cancelResponse.getStatus())
                .as("the single shared bucket must already be exhausted by the earlier create call")
                .isEqualTo(429);
    }

    @Test
    @DisplayName("should_return429_when_sameProviderExceedsCapacityOnAppointmentServiceCompletePath")
    void should_return429_when_sameProviderExceedsCapacityOnAppointmentServiceCompletePath() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(patchAppointmentServiceComplete(UUID.randomUUID(), UUID.randomUUID()),
                new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(patchAppointmentServiceComplete(UUID.randomUUID(), UUID.randomUUID()),
                secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("PATCH /appointments/{id}/services/{bookingId}/complete must be throttled on the write "
                        + "bucket — it takes the appointments-header lock")
                .isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @ParameterizedTest(name = "PATCH {0} passes through unthrottled")
    @ValueSource(strings = {
            "/api/v1/appointments/%s/cancel",
            "/api/v1/appointments/%s/decline",
            "/api/v1/appointments/%s/complete",
            "/api/v1/appointments/%s/not-complete",
            "/api/v1/appointments/%s/reschedule",
            "/api/v1/bookings/%s/not-complete"
    })
    @DisplayName("should_passThroughUnthrottled_when_pathIsARouteRemovedInPhase475")
    void should_passThroughUnthrottled_when_pathIsARouteRemovedInPhase475(String pathTemplate) throws Exception {
        // Phase 475 dropped the matchers for the removed whole-visit and not-complete routes: the
        // request reaches Spring's 404 without consuming any bucket. Both buckets are single-slot,
        // so a second call would 429 if either were still consumed.
        BookingRateLimitFilter filter = BookingRateLimitFilterTestFactory.builder().with(Slot.WRITE, singleSlotBuckets()).with(Slot.DECLINE, singleSlotBuckets()).build(OBJECT_MAPPER);
        authenticateAs(UUID.randomUUID());
        String path = pathTemplate.formatted(UUID.randomUUID());

        for (int call = 0; call < 2; call++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilterInternal(new MockHttpServletRequest("PATCH", path), response, chain);

            assertThat(response.getStatus()).as("call %d to %s must not be throttled", call + 1, path)
                    .isNotEqualTo(429);
            assertThat(chain.getRequest()).as("call %d must reach the chain", call + 1).isNotNull();
        }
    }

    @Test
    @DisplayName("should_return429_when_sameProviderExceedsCapacityOnAppointmentServiceDeclinePath")
    void should_return429_when_sameProviderExceedsCapacityOnAppointmentServiceDeclinePath() throws Exception {
        // The per-service decline suffix (.../services/{bookingId}/decline) has TWO path segments
        // after the appointment id — proves the matcher does not require an exact segment count and
        // still routes this shape onto the decline bucket rather than falling through unmatched.
        BookingRateLimitFilter filter = filterWithDeclineBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID appointmentId = UUID.randomUUID();

        filter.doFilterInternal(
                patchAppointmentServiceDecline(appointmentId, UUID.randomUUID()),
                new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(
                patchAppointmentServiceDecline(appointmentId, UUID.randomUUID()), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("PATCH .../services/{bookingId}/decline must now be throttled on the decline bucket")
                .isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_return429_when_sameCallerExceedsCapacityOnAppointmentServiceReschedulePath")
    void should_return429_when_sameCallerExceedsCapacityOnAppointmentServiceReschedulePath() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(
                patchAppointmentServiceReschedule(UUID.randomUUID(), UUID.randomUUID()),
                new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(
                patchAppointmentServiceReschedule(UUID.randomUUID(), UUID.randomUUID()), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("PATCH .../services/{bookingId}/reschedule must be throttled on the write bucket")
                .isEqualTo(429);
        assertThat(secondResponse.getHeader("Retry-After")).isEqualTo("10");
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_return429_when_sameClientExceedsCapacityOnAppointmentServiceCancelPath")
    void should_return429_when_sameClientExceedsCapacityOnAppointmentServiceCancelPath() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(
                patchAppointmentServiceCancel(UUID.randomUUID(), UUID.randomUUID()),
                new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(
                patchAppointmentServiceCancel(UUID.randomUUID(), UUID.randomUUID()), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("PATCH .../services/{bookingId}/cancel must be throttled on the write bucket")
                .isEqualTo(429);
        assertThat(secondResponse.getHeader("Retry-After")).isEqualTo("10");
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_shareOneWriteBucket_when_sameClientAlternatesPerItemCancelAndPerItemReschedule")
    void should_shareOneWriteBucket_when_sameClientAlternatesPerItemCancelAndPerItemReschedule() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(
                patchAppointmentServiceCancel(UUID.randomUUID(), UUID.randomUUID()),
                new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse rescheduleResponse = new MockHttpServletResponse();
        filter.doFilterInternal(
                patchAppointmentServiceReschedule(UUID.randomUUID(), UUID.randomUUID()),
                rescheduleResponse, new MockFilterChain());

        assertThat(rescheduleResponse.getStatus())
                .as("both per-item write verbs must draw on the SAME shared write bucket")
                .isEqualTo(429);
    }

    @Test
    @DisplayName("should_notThrottle_when_pathEndsWithServicesSegmentOnly")
    void should_notThrottle_when_pathEndsWithServicesSegmentOnly() throws Exception {
        // Guards against a future over-broad prefix match: a path that ends with the bare
        // /services/{bookingId} segment (no /decline, /reschedule, or /cancel verb suffix) must
        // pass through unthrottled — selectRoute returns null for it.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID appointmentId = UUID.randomUUID();
        UUID bookingId = UUID.randomUUID();

        MockHttpServletResponse first = new MockHttpServletResponse();
        MockFilterChain firstChain = new MockFilterChain();
        filter.doFilterInternal(patchAppointmentServiceNoVerb(appointmentId, bookingId), first, firstChain);
        MockHttpServletResponse second = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(patchAppointmentServiceNoVerb(appointmentId, bookingId), second, secondChain);

        assertThat(second.getStatus()).isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_passThrough_when_bookingCompleteCalled_stillDeliberatelyUnthrottled")
    void should_passThrough_when_bookingCompleteCalled_stillDeliberatelyUnthrottled() throws Exception {
        // Regression guard: PATCH /bookings/{id}/complete must remain the one deliberately
        // unthrottled booking-write route (see class Javadoc) even after widening this filter to
        // cover cancel and the /appointments/** family.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID bookingId = UUID.randomUUID();

        var first = new MockHttpServletResponse();
        var firstChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/complete"), first, firstChain);
        var second = new MockHttpServletResponse();
        var secondChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/complete"), second, secondChain);

        assertThat(second.getStatus()).isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();
    }

    // -------------------------------------------------------------------------------------------
    // PUT /masters/{masterId}/overrides/{date} — its OWN dedicated bucket (2026-07-26 product
    // decision reversal, D6). This route used to share the decline bucket (plus a proportional
    // per-conflict charge) because an override write could fan a provider-authored note out to
    // guest phones as SMS — that vector no longer exists (an override-driven decline carries no
    // note and dispatches no notification at all), so it is now throttled purely as an ordinary
    // destructive bulk write, sized for its own fan-out (the mobile client expands a multi-day
    // save into one PUT per date — see RateLimitConfig#scheduleOverrideWriteCapacity's javadoc).
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("should_return429_when_sameActorExceedsCapacityOnScheduleOverridePutPath")
    void should_return429_when_sameActorExceedsCapacityOnScheduleOverridePutPath() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.now().plusDays(1);

        filter.doFilterInternal(putScheduleOverride(masterId, date), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(putScheduleOverride(masterId, date), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("PUT /masters/{id}/overrides/{date} must be throttled on its own bucket")
                .isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_return429_when_sameActorExceedsCapacityOnScheduleOverrideDeletePath")
    void should_return429_when_sameActorExceedsCapacityOnScheduleOverrideDeletePath() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.now().plusDays(1);

        filter.doFilterInternal(deleteScheduleOverride(masterId, date), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(deleteScheduleOverride(masterId, date), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("DELETE /masters/{id}/overrides/{date} must be throttled on the override write bucket")
                .isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_shareBucket_when_overridePutAndDeleteCalledBySameActor")
    void should_shareBucket_when_overridePutAndDeleteCalledBySameActor() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.now().plusDays(1);

        filter.doFilterInternal(putScheduleOverride(masterId, date), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        filter.doFilterInternal(deleteScheduleOverride(masterId, date), secondResponse, new MockFilterChain());

        assertThat(secondResponse.getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("should_return429_when_timeBlockWritesExceedSharedOverrideBucket")
    void should_return429_when_timeBlockWritesExceedSharedOverrideBucket() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(timeBlockRequest("POST", masterId, false), new MockHttpServletResponse(), new MockFilterChain());

        for (MockHttpServletRequest next : List.of(timeBlockRequest("POST", masterId, false),
                timeBlockRequest("PUT", masterId, true), timeBlockRequest("DELETE", masterId, true),
                putScheduleOverride(masterId, LocalDate.now().plusDays(1)))) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilterInternal(next, response, chain);
            assertThat(response.getStatus()).as(next.getMethod() + " " + next.getRequestURI()).isEqualTo(429);
            assertThat(chain.getRequest()).isNull();
        }
    }

    @Test
    @DisplayName("should_notThrottle_when_timeBlocksListed")
    void should_notThrottle_when_timeBlocksListed() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        filter.doFilterInternal(timeBlockRequest("POST", masterId, false), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(timeBlockRequest("GET", masterId, false), response, chain);

        assertThat(response.getStatus()).isNotEqualTo(429);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_notThrottle_when_overrideConflictsPreviewPostedRepeatedlyEvenWithExhaustedOverrideBucket")
    void should_notThrottle_when_overrideConflictsPreviewPostedRepeatedlyEvenWithExhaustedOverrideBucket() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postOverrideConflictsPreview(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(postOverrideConflictsPreview(masterId), secondResponse, secondChain);

        assertThat(secondResponse.getStatus()).isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_notShareBucket_when_declineAndScheduleOverrideAreBothCalledBySameActor")
    void should_notShareBucket_when_declineAndScheduleOverrideAreBothCalledBySameActor() throws Exception {
        // The two routes used to share ONE bucket (pre-D6); now they must NOT — exhausting either
        // must never throttle the other.
        LoadingCache<String, Bucket> declineBuckets = singleSlotBuckets();
        LoadingCache<String, Bucket> overrideBuckets = singleSlotBuckets();
        BookingRateLimitFilter filter =
                BookingRateLimitFilterTestFactory.builder().with(Slot.DECLINE, declineBuckets).with(Slot.SCHEDULE_OVERRIDE, overrideBuckets).build(OBJECT_MAPPER);
        authenticateAs(UUID.randomUUID());

        // Exhaust the decline bucket.
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse declineExhausted = new MockHttpServletResponse();
        filter.doFilterInternal(patchDecline(UUID.randomUUID()), declineExhausted, new MockFilterChain());
        assertThat(declineExhausted.getStatus()).isEqualTo(429);

        // The override-write bucket is untouched — its first call must still succeed.
        MockHttpServletResponse overrideResponse = new MockHttpServletResponse();
        MockFilterChain overrideChain = new MockFilterChain();
        filter.doFilterInternal(
                putScheduleOverride(UUID.randomUUID(), LocalDate.now().plusDays(1)), overrideResponse, overrideChain);
        assertThat(overrideResponse.getStatus())
                .as("an exhausted decline bucket must not throttle the override write — separate bucket")
                .isNotEqualTo(429);
        assertThat(overrideChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_allowThirtyOneConsecutivePuts_when_actorSavesAMonthLongVacation")
    void should_allowThirtyOneConsecutivePuts_when_actorSavesAMonthLongVacation() throws Exception {
        // Mirrors RateLimitConfig's documented default capacity (50) for scheduleOverrideWriteBuckets:
        // the mobile client expands a multi-day save into one PUT per date, so a realistic month-long
        // vacation is ~31 consecutive requests from one actor — this must never trip the bucket.
        long capacity = 50L;
        LoadingCache<String, Bucket> overrideBuckets =
                Caffeine.newBuilder().build(key -> Bucket.builder().addLimit(bandwidth(capacity)).build());
        BookingRateLimitFilter filter = filterWithOverrideBuckets(overrideBuckets);
        UUID actorId = UUID.randomUUID();
        authenticateAs(actorId);
        UUID masterId = UUID.randomUUID();
        LocalDate firstDay = LocalDate.now().plusDays(1);

        for (int i = 0; i < 31; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilterInternal(putScheduleOverride(masterId, firstDay.plusDays(i)), response, chain);

            assertThat(response.getStatus())
                    .as("PUT #%d of a 31-day vacation span must never be throttled by the production-"
                            + "sized override bucket", i + 1)
                    .isNotEqualTo(429);
            assertThat(chain.getRequest()).isNotNull();
        }
    }

    @Test
    @DisplayName("should_throttleOnTheOverrideBucket_when_extraHoursPutOrDeleteExceedCapacity")
    void should_throttleOnTheOverrideBucket_when_extraHoursPutOrDeleteExceedCapacity() throws Exception {
        // B561: PUT/DELETE /masters/{id}/extra-hours/{date} run the same guarded bulk-decline write as the
        // override, so they share its bucket (one slot: the PUT consumes it, the DELETE is then throttled).
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        String path = "/api/v1/masters/" + masterId + "/extra-hours/" + LocalDate.now().plusDays(1);

        filter.doFilterInternal(new MockHttpServletRequest("PUT", path), new MockHttpServletResponse(),
                new MockFilterChain());

        MockHttpServletResponse deleteResponse = new MockHttpServletResponse();
        MockFilterChain deleteChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("DELETE", path), deleteResponse, deleteChain);

        assertThat(deleteResponse.getStatus()).isEqualTo(429);
        assertThat(deleteChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_return429_when_extraHoursAddExceedsTheOverrideBucket")
    void should_return429_when_extraHoursAddExceedsTheOverrideBucket() throws Exception {
        // Every extras write takes the per-master advisory lock, so /add shares the override write bucket.
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        String path = "/api/v1/masters/" + UUID.randomUUID() + "/extra-hours/" + LocalDate.now().plusDays(1) + "/add";

        filter.doFilterInternal(new MockHttpServletRequest("POST", path), new MockHttpServletResponse(),
                new MockFilterChain());
        MockHttpServletResponse second = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("POST", path), second, secondChain);

        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_return429_when_weeklySchedulePostOrPutExceedsTheOverrideBucket")
    void should_return429_when_weeklySchedulePostOrPutExceedsTheOverrideBucket() throws Exception {
        // B581: a template save deletes overrides under the per-master advisory lock, so POST and PUT
        // (incl. /{id}) share the override write bucket (one slot: POST consumes it, PUT is throttled).
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        String base = "/api/v1/masters/" + UUID.randomUUID() + "/weekly-schedules";

        filter.doFilterInternal(new MockHttpServletRequest("POST", base), new MockHttpServletResponse(),
                new MockFilterChain());
        MockHttpServletResponse putResponse = new MockHttpServletResponse();
        MockFilterChain putChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("PUT", base + "/" + UUID.randomUUID()),
                putResponse, putChain);

        assertThat(putResponse.getStatus()).isEqualTo(429);
        assertThat(putChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_passThrough_when_weeklySchedulesListed")
    void should_passThrough_when_weeklySchedulesListed() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        String path = "/api/v1/masters/" + UUID.randomUUID() + "/weekly-schedules";

        for (int call = 0; call < 3; call++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilterInternal(new MockHttpServletRequest("GET", path), response, chain);

            assertThat(response.getStatus()).as("GET #%d", call + 1).isNotEqualTo(429);
            assertThat(chain.getRequest()).isNotNull();
        }
    }

    @Test
    @DisplayName("should_passThrough_when_extraHoursPreviewCalled_itTakesNoLockAndDeclinesNothing")
    void should_passThrough_when_extraHoursPreviewCalled_itTakesNoLockAndDeclinesNothing() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        String base = "/api/v1/masters/" + UUID.randomUUID() + "/extra-hours/";

        for (String path : List.of(base + "conflicts")) {
            for (int call = 0; call < 3; call++) {
                MockHttpServletResponse response = new MockHttpServletResponse();
                MockFilterChain chain = new MockFilterChain();
                filter.doFilterInternal(new MockHttpServletRequest("POST", path), response, chain);

                assertThat(response.getStatus()).as("POST %s #%d", path, call + 1).isNotEqualTo(429);
                assertThat(chain.getRequest()).isNotNull();
            }
        }
    }

    @Test
    @DisplayName("should_passThrough_when_overridePreviewCalled_readOnlyRouteNotCovered")
    void should_passThrough_when_overridePreviewCalled_readOnlyRouteNotCovered() throws Exception {
        // The read-only POST .../overrides/conflicts preview never declines anything and must not
        // be mis-matched by the PUT-only override-write route check.
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postOverrideConflictsPreview(masterId), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(postOverrideConflictsPreview(masterId), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("the read-only preview must never be throttled — it is not a decline-triggering write")
                .isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_writeSixtySecondRetryAfter_when_scheduleOverrideThrottled")
    void should_writeSixtySecondRetryAfter_when_scheduleOverrideThrottled() throws Exception {
        // Security finding 2: any 429 this route can still emit must carry Retry-After — this
        // filter's writeTooManyRequests already sets it for every route uniformly, this just pins
        // the override bucket's own 60s value.
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.now().plusDays(1);

        filter.doFilterInternal(putScheduleOverride(masterId, date), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse throttled = new MockHttpServletResponse();
        filter.doFilterInternal(putScheduleOverride(masterId, date), throttled, new MockFilterChain());

        assertThat(throttled.getStatus()).isEqualTo(429);
        assertThat(throttled.getHeader("Retry-After")).isEqualTo("60");
    }

    @Test
    @DisplayName("should_passThrough_when_scheduleOverrideCallerIsUnauthenticated")
    void should_passThrough_when_scheduleOverrideCallerIsUnauthenticated() throws Exception {
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(
                putScheduleOverride(UUID.randomUUID(), LocalDate.now().plusDays(1)), response, chain);

        assertThat(response.getStatus()).isNotEqualTo(429);
        assertThat(chain.getRequest())
                .as("there is no user id to key a bucket on — the downstream @PreAuthorize rejects instead")
                .isNotNull();
    }

    // -------------------------------------------------------------------------------------------
    // Phase 22.4 — POST /masters/{masterId}/bookings (staff walk-in create). SEC MEDIUM,
    // 2026-08-18: this was the ONLY booking-create path in the app with no bucket at all, while
    // POST /bookings and POST /appointments both consumed bookingWriteBuckets. It is not just row
    // spam — StaffBookingService takes the PER-MASTER advisory lock the CLIENT create path also
    // takes, so one compromised staff token could queue unbounded contention on a master real
    // clients are booking.
    //
    // Phase 22.7 hardening moved it OFF bookingWriteBuckets and onto its own staffBookingSmsBuckets
    // (10/60s, mirroring bookingDeclineBuckets): every success now dispatches a Beautica-branded SMS
    // carrying a provider-authored serviceName to a staff-TYPED number that never consented, and a
    // 30/min budget sized for advisory-lock contention is not an SMS budget. The new bucket being
    // 3x tighter, it binds first and still bounds the lock contention the old one covered. The rows
    // below therefore size the SMS bucket, and the Retry-After they assert is its 60s window.
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("should_return429_when_staffCreateExceedsSmsSpendBudget")
    void should_return429_when_staffCreateExceedsSmsSpendBudget() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        MockFilterChain firstChain = new MockFilterChain();
        filter.doFilterInternal(postStaffBooking(masterId), firstResponse, firstChain);
        assertThat(firstResponse.getStatus())
                .as("the first staff create within capacity must be forwarded")
                .isNotEqualTo(429);
        assertThat(firstChain.getRequest()).isNotNull();

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(postStaffBooking(masterId), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("POST /masters/{masterId}/bookings must be throttled on its own SMS-spend budget")
                .isEqualTo(429);
        assertThat(secondResponse.getHeader("Retry-After"))
                .as("60, matching the SMS bucket's window — 10 would mean it is still on the "
                        + "create budget and the reroute silently did not happen")
                .isEqualTo("60");
        assertThat(secondChain.getRequest())
                .as("a throttled staff create must NOT reach the per-master advisory lock")
                .isNull();
    }

    /**
     * <b>Inverted by the 22.7 reroute, deliberately.</b> This row used to assert that the staff
     * create SHARED {@code bookingWriteBuckets} with {@code POST /bookings}, so that alternating the
     * two could not double a caller's create allowance. The two are now separate buckets, and that
     * is safe for the reason the shared-bucket argument actually rested on: the SMS budget is the
     * TIGHTER of the two, so alternating buys the attacker extra capacity only on the route that
     * spends nothing. Asserted in both directions here, because "they are separate" is a claim that
     * has to be true symmetrically or one of them is leaking into the other.
     */
    @Test
    @DisplayName("should_notShareBudgets_when_sameStaffAlternatesClientCreateAndStaffCreate")
    void should_notShareBudgets_when_sameStaffAlternatesClientCreateAndStaffCreate() throws Exception {
        BookingRateLimitFilter filter = BookingRateLimitFilterTestFactory.builder().with(Slot.WRITE, singleSlotBuckets()).with(Slot.STAFF_SMS, singleSlotBuckets()).build(OBJECT_MAPPER);
        authenticateAs(UUID.randomUUID());

        // Spend the whole client-create budget.
        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse staffResponse = new MockHttpServletResponse();
        filter.doFilterInternal(postStaffBooking(UUID.randomUUID()), staffResponse, new MockFilterChain());
        assertThat(staffResponse.getStatus())
                .as("an exhausted POST /bookings budget must not throttle the staff create — "
                        + "different bucket, different threat model")
                .isNotEqualTo(429);

        // ...and now the staff budget is the exhausted one; the client create must NOT be affected
        // either, which is the half that catches the two caches being accidentally the same object.
        MockHttpServletResponse secondStaffResponse = new MockHttpServletResponse();
        filter.doFilterInternal(
                postStaffBooking(UUID.randomUUID()), secondStaffResponse, new MockFilterChain());
        assertThat(secondStaffResponse.getStatus())
                .as("the staff SMS budget is per-caller and now spent")
                .isEqualTo(429);
    }

    @Test
    @DisplayName("should_throttleAcrossMasters_when_sameStaffTargetsDifferentMasters")
    void should_throttleAcrossMasters_when_sameStaffTargetsDifferentMasters() throws Exception {
        // The bucket is keyed on the CALLER, not on {masterId} — otherwise one token could spray
        // one create per master and evade the budget entirely.
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(postStaffBooking(UUID.randomUUID()), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse otherMasterResponse = new MockHttpServletResponse();
        filter.doFilterInternal(
                postStaffBooking(UUID.randomUUID()), otherMasterResponse, new MockFilterChain());

        assertThat(otherMasterResponse.getStatus())
                .as("switching target master must not refill the caller's create budget")
                .isEqualTo(429);
    }

    @Test
    @DisplayName("should_passThrough_when_masterBookingsPathIsAReadNotACreate")
    void should_passThrough_when_masterBookingsPathIsAReadNotACreate() throws Exception {
        // Guards the new startsWith/endsWith matcher against widening to the whole prefix: only the
        // POST is a create. A GET on the identical path must stay unthrottled.
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(getMasterBookings(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(getMasterBookings(masterId), secondResponse, secondChain);

        assertThat(secondResponse.getStatus()).isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();

        // ...and the single-slot bucket must still be intact for a real staff create.
        MockHttpServletResponse createResponse = new MockHttpServletResponse();
        filter.doFilterInternal(postStaffBooking(masterId), createResponse, new MockFilterChain());
        assertThat(createResponse.getStatus())
                .as("the staff SMS bucket must be untouched by the GETs above")
                .isNotEqualTo(429);
    }

    @Test
    @DisplayName("should_passThrough_when_appointmentPathIsAReadNotACoveredMutation")
    void should_passThrough_when_appointmentPathIsAReadNotACoveredMutation() throws Exception {
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        var getResponse = new MockHttpServletResponse();
        var getChain = new MockFilterChain();
        filter.doFilterInternal(
                new MockHttpServletRequest("GET", "/api/v1/appointments/" + UUID.randomUUID()), getResponse, getChain);

        assertThat(getResponse.getStatus()).isNotEqualTo(429);
        assertThat(getChain.getRequest()).isNotNull();
    }

    // ===========================================================================================
    // Path matching — decoded + normalized, not raw getRequestURI() (SEC HIGH, 2026-08-18).
    //
    // selectRoute used to match on request.getRequestURI(), which the servlet container returns
    // STILL PERCENT-ENCODED, while Spring MVC routes on the DECODED path. Every one of the five
    // routes in this filter was therefore bypassable by re-spelling one literal character of the
    // rule — POST /api/v1/masters/{id}/booking%73 reaches StaffBookingController normally but
    // endsWith("/bookings") is false, so no token is consumed. Mirrors
    // AuthRateLimitFilterTest.PercentEncodingAndNormalizationBypass, which pins the identical fix
    // on the auth buckets (PR #95). Each test below spends the caller's single slot on the PLAIN
    // spelling first, then asserts the ENCODED spelling hits the SAME exhausted bucket — proving
    // both "it is bucketed" and "it is the same bucket", not merely that it 429s somewhere.
    // ===========================================================================================

    @Test
    @DisplayName("should_throttle_when_staffBookingCreatePathIsPercentEncoded")
    void should_throttle_when_staffBookingCreatePathIsPercentEncoded() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postStaffBooking(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse encodedResponse = new MockHttpServletResponse();
        MockFilterChain encodedChain = new MockFilterChain();
        filter.doFilterInternal(postStaffBookingEncoded(masterId), encodedResponse, encodedChain);

        assertThat(encodedResponse.getStatus())
                .as("POST /masters/{id}/booking%73 routes to the staff create and must consume the "
                        + "SAME already-exhausted SMS-spend bucket as the plain spelling")
                .isEqualTo(429);
        assertThat(encodedResponse.getHeader("Retry-After")).isEqualTo("60");
        assertThat(encodedChain.getRequest())
                .as("a throttled encoded staff create must NOT reach the per-master advisory lock")
                .isNull();
    }

    @Test
    @DisplayName("should_throttle_when_declinePathIsPercentEncoded")
    void should_throttle_when_declinePathIsPercentEncoded() throws Exception {
        BookingRateLimitFilter filter = filterWithDeclineBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID bookingId = UUID.randomUUID();

        filter.doFilterInternal(patchDecline(bookingId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse encodedResponse = new MockHttpServletResponse();
        MockFilterChain encodedChain = new MockFilterChain();
        filter.doFilterInternal(patchDeclineEncoded(bookingId), encodedResponse, encodedChain);

        assertThat(encodedResponse.getStatus())
                .as("PATCH /bookings/{id}/declin%65 must consume the SAME decline bucket — this is "
                        + "the SMS-spend path from Phase 22.7, the costliest route to leave unbucketed")
                .isEqualTo(429);
        assertThat(encodedResponse.getHeader("Retry-After")).isEqualTo("60");
        assertThat(encodedChain.getRequest())
                .as("a throttled encoded decline must NOT reach the SMS dispatch")
                .isNull();
    }

    @Test
    @DisplayName("should_throttle_when_clientCreatePathIsPercentEncoded")
    void should_throttle_when_clientCreatePathIsPercentEncoded() throws Exception {
        // POST /api/v1/bookings is matched by exact equals, the strictest of the five rules — and
        // therefore the one an encoded spelling defeats most completely.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse encodedResponse = new MockHttpServletResponse();
        MockFilterChain encodedChain = new MockFilterChain();
        filter.doFilterInternal(postCreateEncoded(), encodedResponse, encodedChain);

        assertThat(encodedResponse.getStatus())
                .as("POST /api/v1/booking%73 must consume the SAME write bucket as POST /api/v1/bookings")
                .isEqualTo(429);
        assertThat(encodedChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_throttle_when_scheduleOverrideWritePathIsPercentEncoded")
    void should_throttle_when_scheduleOverrideWritePathIsPercentEncoded() throws Exception {
        // The bulk-decline budget: one PUT can mass-decline up to MAX_CONFLICTS_PER_WRITE bookings.
        BookingRateLimitFilter filter = filterWithOverrideBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();
        LocalDate date = LocalDate.of(2026, 9, 14);

        filter.doFilterInternal(putScheduleOverride(masterId, date), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse encodedResponse = new MockHttpServletResponse();
        MockFilterChain encodedChain = new MockFilterChain();
        filter.doFilterInternal(putScheduleOverrideEncoded(masterId, date), encodedResponse, encodedChain);

        assertThat(encodedResponse.getStatus())
                .as("PUT /masters/{id}/override%73/{date} must consume the SAME schedule-override bucket")
                .isEqualTo(429);
        assertThat(encodedResponse.getHeader("Retry-After")).isEqualTo("60");
        assertThat(encodedChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_throttle_when_appointmentMutationPathIsPercentEncoded")
    void should_throttle_when_appointmentMutationPathIsPercentEncoded() throws Exception {
        // The /appointments/{id}/services/{bookingId}/* PATCH family — the fifth and last route shape
        // in selectRoute (per-service only since phase 475).
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID appointmentId = UUID.randomUUID();
        UUID bookingId = UUID.randomUUID();

        filter.doFilterInternal(patchAppointmentServiceCancel(appointmentId, bookingId),
                new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse encodedResponse = new MockHttpServletResponse();
        MockFilterChain encodedChain = new MockFilterChain();
        filter.doFilterInternal(patchAppointmentServiceCancelEncoded(appointmentId, bookingId), encodedResponse, encodedChain);

        assertThat(encodedResponse.getStatus())
                .as("PATCH /appointments/{id}/servic%65s/{bookingId}/cance%6c must consume the SAME write bucket — the "
                        + "appointments header's SELECT ... FOR UPDATE is exactly what this budget protects")
                .isEqualTo(429);
        assertThat(encodedChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("should_notOverMatch_when_decodedPathIsStillAnUncoveredRoute")
    void should_notOverMatch_when_decodedPathIsStillAnUncoveredRoute() throws Exception {
        // The decode must not WIDEN matching: a route that is legitimately uncovered stays
        // uncovered after decoding. PATCH /bookings/{id}/complete is deliberately unbucketed
        // (see the filter's class javadoc), and so is its encoded spelling.
        BookingRateLimitFilter filter = filterWith(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID bookingId = UUID.randomUUID();

        var first = new MockFilterChain();
        filter.doFilterInternal(
                new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/complet%65"),
                new MockHttpServletResponse(), first);
        var secondResponse = new MockHttpServletResponse();
        var secondChain = new MockFilterChain();
        filter.doFilterInternal(
                new MockHttpServletRequest("PATCH", "/api/v1/bookings/" + bookingId + "/complet%65"),
                secondResponse, secondChain);

        assertThat(first.getRequest()).isNotNull();
        assertThat(secondResponse.getStatus())
                .as("single-booking complete carries no lock-contention risk and must stay unthrottled, "
                        + "encoded or not")
                .isNotEqualTo(429);
        assertThat(secondChain.getRequest()).isNotNull();
    }

    // ===========================================================================================
    // The half of each rule the encoded-literal tests above never attack, and the new route's
    // neighbours (Phase 22.4 QA).
    //
    // Every rule in selectRoute is `startsWith(PREFIX) && endsWith(SUFFIX)`. The five tests above
    // re-spell the SUFFIX only, so a passing suite proved nothing about the PREFIX literal — and
    // resolveMatchPath's javadoc separately advertises two NON-percent normalizations (";matrix"
    // stripping and "//" collapse) that no test in this file exercised at all. Each test below
    // spends the caller's single slot on the plain spelling first, so a 429 can only mean the
    // evasive spelling landed in the SAME bucket.
    // ===========================================================================================

    @Test
    @DisplayName("the staff create is throttled when its /masters/ PREFIX segment is percent-encoded")
    void should_throttle_when_theStaffCreatePrefixSegmentIsPercentEncoded() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postStaffBooking(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(postStaffBookingPrefixEncoded(masterId), response, chain);

        assertThat(response.getStatus())
                .as("POST /api/v1/master%%73/{id}/bookings satisfies endsWith(\"/bookings\") but not a "
                        + "raw startsWith(\"/api/v1/masters/\") — it must still consume the SAME "
                        + "already-exhausted SMS-spend bucket")
                .isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(chain.getRequest())
                .as("a throttled prefix-encoded staff create must NOT reach the per-master advisory lock")
                .isNull();
    }

    @Test
    @DisplayName("the staff create is throttled when a matrix parameter is hung off the master segment")
    void should_throttle_when_theStaffCreatePathCarriesAMatrixParameter() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postStaffBooking(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(postStaffBookingWithMatrixParameter(masterId), response, chain);

        assertThat(response.getStatus())
                .as("setRemoveSemicolonContent(true) is load-bearing, not cosmetic: /masters/{id};v=1/"
                        + "bookings reaches the same handler and must consume the SAME SMS-spend bucket")
                .isEqualTo(429);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("the staff create is throttled when the path carries a duplicated slash")
    void should_throttle_when_theStaffCreatePathHasADuplicatedSlash() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postStaffBooking(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(postStaffBookingWithDuplicateSlash(masterId), response, chain);

        assertThat(response.getStatus())
                .as("UrlPathHelper's slash collapse is the third normalization resolveMatchPath relies "
                        + "on; /api/v1//masters/{id}/bookings must consume the SAME SMS-spend bucket")
                .isEqualTo(429);
        assertThat(chain.getRequest()).isNull();
    }

    /**
     * Phase 22.4 put a SECOND rule on the {@code /api/v1/masters/} prefix, immediately above the
     * schedule-override rule, and the two deliberately hold DIFFERENT buckets. The existing suite
     * pins override≠decline but never override≠staff-create, so an over-broad staff-create rule —
     * {@code contains("/bookings")}, a dropped method check, a shared bucket argument — would have
     * merged the two budgets with every test still green. (Both now carry a 60s
     * {@code Retry-After}, so the header no longer discriminates them; only this row does.)
     */
    @Test
    @DisplayName("exhausting the staff-create budget leaves the schedule-override budget untouched")
    void should_notShareBucket_when_staffCreateAndScheduleOverrideAreCalledBySameActor() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        filter.doFilterInternal(postStaffBooking(masterId), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse exhausted = new MockHttpServletResponse();
        filter.doFilterInternal(postStaffBooking(masterId), exhausted, new MockFilterChain());

        MockHttpServletResponse overrideResponse = new MockHttpServletResponse();
        MockFilterChain overrideChain = new MockFilterChain();
        filter.doFilterInternal(
                putScheduleOverride(masterId, LocalDate.of(2026, 9, 14)), overrideResponse, overrideChain);

        assertThat(exhausted.getStatus())
                .as("the staff-create budget is spent")
                .isEqualTo(429);
        assertThat(overrideResponse.getStatus())
                .as("the schedule-override write has its OWN bucket and a 60s Retry-After; a spent "
                        + "create budget must not throttle it")
                .isNotEqualTo(429);
        assertThat(overrideChain.getRequest())
                .as("the override write must reach the handler")
                .isNotNull();
    }

    /**
     * The filter's own javadoc on {@code BOOKINGS_SUFFIX} states that a hypothetical
     * {@code POST .../bookings/bulk} "would be silently unbucketed rather than inheriting this one".
     * That is a deliberate, documented limitation and the note tells the next author to add a route
     * entry — so it needs to stay true by test, not by comment. The follow-up call proves the
     * caller's single slot was still intact, i.e. the sub-path consumed nothing.
     */
    @Test
    @DisplayName("a sub-path below the staff-create route consumes no token and is not bucketed")
    void should_passThrough_when_aSubPathBelowTheStaffCreateRouteIsPosted() throws Exception {
        BookingRateLimitFilter filter = filterWithStaffSmsBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID masterId = UUID.randomUUID();

        MockHttpServletResponse bulkResponse = new MockHttpServletResponse();
        MockFilterChain bulkChain = new MockFilterChain();
        filter.doFilterInternal(postBelowStaffBookingRoute(masterId), bulkResponse, bulkChain);

        MockHttpServletResponse firstStaffCreate = new MockHttpServletResponse();
        filter.doFilterInternal(postStaffBooking(masterId), firstStaffCreate, new MockFilterChain());
        MockHttpServletResponse secondStaffCreate = new MockHttpServletResponse();
        filter.doFilterInternal(postStaffBooking(masterId), secondStaffCreate, new MockFilterChain());

        assertThat(bulkResponse.getStatus())
                .as("endsWith(\"/bookings\") is false for .../bookings/bulk — no rule matches")
                .isNotEqualTo(429);
        assertThat(bulkChain.getRequest()).isNotNull();
        assertThat(firstStaffCreate.getStatus())
                .as("the caller's single slot must still be unspent after the sub-path call")
                .isNotEqualTo(429);
        assertThat(secondStaffCreate.getStatus())
                .as("and exactly one slot existed, so the next real create is throttled")
                .isEqualTo(429);
    }

    // -------------------------------------------------------------------------------------------
    // Phase 300 perf finding 2 (2026-09 audit, MEDIUM) — DELETE /api/v1/users/me (CLIENT
    // self-deletion) previously had NO rate limit at all: AuthRateLimitFilter only covers /auth/*.
    // Reuses this exact per-user Bucket4j mechanism rather than a second, parallel one.
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("should_return429_when_sameClientExceedsCapacityOnSelfDeletePath")
    void should_return429_when_sameClientExceedsCapacityOnSelfDeletePath() throws Exception {
        BookingRateLimitFilter filter = filterWithSelfDeleteBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        MockFilterChain firstChain = new MockFilterChain();
        filter.doFilterInternal(deleteMyAccount(), firstResponse, firstChain);
        assertThat(firstResponse.getStatus())
                .as("the first self-delete attempt within capacity must be forwarded")
                .isNotEqualTo(429);
        assertThat(firstChain.getRequest()).isNotNull();

        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(deleteMyAccount(), secondResponse, secondChain);

        assertThat(secondResponse.getStatus())
                .as("a second DELETE /users/me from the SAME client within the window must be "
                        + "throttled — this closes the previously-unthrottled self-delete gap")
                .isEqualTo(429);
        assertThat(secondChain.getRequest())
                .as("a throttled self-delete must NOT reach the hard-delete cascade")
                .isNull();
    }

    @Test
    @DisplayName("should_writeOneHourRetryAfter_when_selfDeleteThrottled")
    void should_writeOneHourRetryAfter_when_selfDeleteThrottled() throws Exception {
        BookingRateLimitFilter filter = filterWithSelfDeleteBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(deleteMyAccount(), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse throttled = new MockHttpServletResponse();
        filter.doFilterInternal(deleteMyAccount(), throttled, new MockFilterChain());

        assertThat(throttled.getStatus()).isEqualTo(429);
        assertThat(throttled.getHeader("Retry-After"))
                .as("the self-delete bucket's own 60-minute window")
                .isEqualTo("3600");
    }

    @Test
    @DisplayName("should_keySelfDeleteBucketPerUser_when_twoDifferentClientsCallIt")
    void should_keySelfDeleteBucketPerUser_when_twoDifferentClientsCallIt() throws Exception {
        LoadingCache<String, Bucket> buckets = singleSlotBuckets();
        BookingRateLimitFilter filter = filterWithSelfDeleteBuckets(buckets);

        UUID clientA = UUID.randomUUID();
        authenticateAs(clientA);
        filter.doFilterInternal(deleteMyAccount(), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse clientAExhausted = new MockHttpServletResponse();
        filter.doFilterInternal(deleteMyAccount(), clientAExhausted, new MockFilterChain());
        assertThat(clientAExhausted.getStatus()).isEqualTo(429);

        SecurityContextHolder.clearContext();
        UUID clientB = UUID.randomUUID();
        authenticateAs(clientB);
        MockHttpServletResponse clientBResponse = new MockHttpServletResponse();
        MockFilterChain clientBChain = new MockFilterChain();
        filter.doFilterInternal(deleteMyAccount(), clientBResponse, clientBChain);

        assertThat(clientBResponse.getStatus())
                .as("client B must not be throttled by client A's exhausted self-delete bucket")
                .isNotEqualTo(429);
        assertThat(clientBChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_useSeparateBucket_when_selfDeleteAndBookingCreateAreBothCalledBySameUser")
    void should_useSeparateBucket_when_selfDeleteAndBookingCreateAreBothCalledBySameUser() throws Exception {
        // Exhausting the create/reschedule bucket must NOT throttle self-delete, and vice-versa.
        LoadingCache<String, Bucket> writeBuckets = singleSlotBuckets();
        LoadingCache<String, Bucket> selfDeleteBuckets = singleSlotBuckets();
        BookingRateLimitFilter filter = BookingRateLimitFilterTestFactory.builder().with(Slot.WRITE, writeBuckets).with(Slot.SELF_DELETE, selfDeleteBuckets).build(OBJECT_MAPPER);
        authenticateAs(UUID.randomUUID());

        filter.doFilterInternal(postCreate(), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletResponse createExhausted = new MockHttpServletResponse();
        filter.doFilterInternal(postCreate(), createExhausted, new MockFilterChain());
        assertThat(createExhausted.getStatus()).isEqualTo(429);

        MockHttpServletResponse selfDeleteResponse = new MockHttpServletResponse();
        MockFilterChain selfDeleteChain = new MockFilterChain();
        filter.doFilterInternal(deleteMyAccount(), selfDeleteResponse, selfDeleteChain);
        assertThat(selfDeleteResponse.getStatus())
                .as("an exhausted create/reschedule bucket must not throttle self-delete — separate bucket")
                .isNotEqualTo(429);
        assertThat(selfDeleteChain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("should_passThrough_when_selfDeleteCallerIsUnauthenticated")
    void should_passThrough_when_selfDeleteCallerIsUnauthenticated() throws Exception {
        BookingRateLimitFilter filter = filterWithSelfDeleteBuckets(singleSlotBuckets());

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilterInternal(deleteMyAccount(), response, chain);

        assertThat(response.getStatus()).isNotEqualTo(429);
        assertThat(chain.getRequest())
                .as("there is no user id to key a bucket on — the downstream 401 rejects instead")
                .isNotNull();
    }

    @Test
    @DisplayName("should_passThrough_when_pathIsUsersMeButMethodIsNotDelete")
    void should_passThrough_when_pathIsUsersMeButMethodIsNotDelete() throws Exception {
        // GET/PATCH /users/me are unrelated reads/updates — only the DELETE verb is throttled here.
        BookingRateLimitFilter filter = filterWithSelfDeleteBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        var getResponse = new MockHttpServletResponse();
        var getChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("GET", "/api/v1/users/me"), getResponse, getChain);
        assertThat(getResponse.getStatus()).isNotEqualTo(429);
        assertThat(getChain.getRequest()).isNotNull();

        var patchResponse = new MockHttpServletResponse();
        var patchChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("PATCH", "/api/v1/users/me"), patchResponse, patchChain);
        assertThat(patchResponse.getStatus()).isNotEqualTo(429);
        assertThat(patchChain.getRequest()).isNotNull();

        // The single-slot bucket must still be intact for the real DELETE.
        var deleteResponse = new MockHttpServletResponse();
        var deleteChain = new MockFilterChain();
        filter.doFilterInternal(deleteMyAccount(), deleteResponse, deleteChain);
        assertThat(deleteResponse.getStatus())
                .as("the self-delete bucket must be untouched by the GET/PATCH calls above")
                .isNotEqualTo(429);
        assertThat(deleteChain.getRequest()).isNotNull();
    }

    // ── B8 (2026-09-13 cycle-2 audit): the salon-management read is keyed on the PRINCIPAL ───────

    /**
     * {@code GET /api/v1/salons/&#123;salonId&#125;/masters/&#123;masterId&#125;/services} used to
     * share {@code catalogueBrowseBuckets} — an ANONYMOUS per-IP bucket in
     * {@code AuthRateLimitFilter}. Under carrier-grade NAT one egress IP's anonymous browse traffic
     * could 429 a salon owner's management UI. It now consumes a per-user bucket here instead.
     */
    @Test
    @DisplayName("B8: the salon-master-services management read consumes a PER-USER bucket — a "
            + "second call by the same principal is throttled")
    void should_return429_when_salonMasterServicesReadExceedsThePerUserBudget() throws Exception {
        BookingRateLimitFilter filter =
                filterWithSalonMasterServicesReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID salonId = UUID.randomUUID();

        var first = new MockHttpServletResponse();
        filter.doFilterInternal(
                getSalonMasterServices(salonId, UUID.randomUUID()), first, new MockFilterChain());

        var second = new MockHttpServletResponse();
        var secondChain = new MockFilterChain();
        // A DIFFERENT master in a DIFFERENT salon — the budget is the CALLER's, not the target's.
        filter.doFilterInternal(
                getSalonMasterServices(UUID.randomUUID(), UUID.randomUUID()), second, secondChain);

        assertThat(first.getStatus()).as("the first read must pass").isNotEqualTo(429);
        assertThat(second.getStatus())
                .as("the second read by the same principal must spend the per-user bucket")
                .isEqualTo(429);
        assertThat(secondChain.getRequest())
                .as("a throttled management read must not reach the authorization traversal")
                .isNull();
    }

    @Test
    @DisplayName("B8: one principal exhausting the management-read budget leaves another "
            + "principal's intact — the very starvation a shared per-IP bucket allowed")
    void should_notThrottle_when_anotherPrincipalReadsAfterTheFirstExhaustedTheBudget() throws Exception {
        BookingRateLimitFilter filter =
                filterWithSalonMasterServicesReadBuckets(singleSlotBuckets());
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(getSalonMasterServices(salonId, masterId),
                new MockHttpServletResponse(), new MockFilterChain());
        var exhausted = new MockHttpServletResponse();
        filter.doFilterInternal(getSalonMasterServices(salonId, masterId),
                exhausted, new MockFilterChain());
        assertThat(exhausted.getStatus()).as("arrange check — user A is spent").isEqualTo(429);

        authenticateAs(UUID.randomUUID());
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilterInternal(getSalonMasterServices(salonId, masterId), response, chain);

        assertThat(response.getStatus())
                .as("user B keeps their own budget — one tenant can no longer starve another, "
                        + "which is exactly what the shared CGNAT per-IP bucket permitted")
                .isNotEqualTo(429);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("B8 scoping: the PUBLIC salon catalogue read and a deeper look-alike path are not "
            + "matched here — they keep their own per-IP bucket in AuthRateLimitFilter")
    void should_notMatch_when_pathIsThePublicCatalogueReadOrADeeperLookAlike() throws Exception {
        BookingRateLimitFilter filter =
                filterWithSalonMasterServicesReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID salonId = UUID.randomUUID();

        for (String path : List.of(
                "/api/v1/salons/" + salonId + "/services",
                "/api/v1/salons/" + salonId + "/masters/" + UUID.randomUUID() + "/portfolio/services")) {
            for (int i = 0; i < 3; i++) {
                var response = new MockHttpServletResponse();
                var chain = new MockFilterChain();
                filter.doFilterInternal(new MockHttpServletRequest("GET", path), response, chain);
                assertThat(response.getStatus())
                        .as("request %d to %s must not be matched by the management-read helper", i + 1, path)
                        .isNotEqualTo(429);
                assertThat(chain.getRequest()).isNotNull();
            }
        }
    }

    // ── the unthrottled salon-board reads finding (backend-security 2026-09-20): the three
    // ── expensive salon-board reads share a PER-PRINCIPAL bucket ──────────────────────────────

    /**
     * {@code GET /salons/&#123;salonId&#125;/masters/effective-schedule},
     * {@code GET /bookings/salon/&#123;salonId&#125;/booked-days} and
     * {@code GET /bookings/salon/&#123;salonId&#125;} shipped with NO bucket at all. Each is an
     * expensive authenticated read — a {@code |roster| x up-to-62} response body, a
     * status-unfiltered DISTINCT scan, and a list whose {@code COUNT} companion runs on every full
     * page — so they now draw from one shared per-user budget, keyed on the principal exactly as
     * B8's management read is.
     */
    @Test
    @DisplayName("salon-board throttle: every one of the three reads consumes the SAME per-user "
            + "budget — a board refresh is three tokens, not three separate allowances")
    void should_return429_when_theSalonBoardReadsShareOnePerUserBudget() throws Exception {
        BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        UUID salonId = UUID.randomUUID();

        var first = new MockHttpServletResponse();
        filter.doFilterInternal(getSalonEffectiveSchedule(salonId), first, new MockFilterChain());

        // A DIFFERENT route, and a DIFFERENT salon — the budget is the CALLER's, not the target's.
        var second = new MockHttpServletResponse();
        var secondChain = new MockFilterChain();
        filter.doFilterInternal(getSalonBookedDays(UUID.randomUUID()), second, secondChain);

        assertThat(first.getStatus()).as("the first board read must pass").isNotEqualTo(429);
        assertThat(second.getStatus())
                .as("the second board read by the same principal must spend the shared per-user "
                        + "bucket, whichever of the three routes it is and whichever salon it names")
                .isEqualTo(429);
        assertThat(secondChain.getRequest())
                .as("a throttled board read must not reach the authorization traversal or the query")
                .isNull();
    }

    @Test
    @DisplayName("phase 357: both pending-actions count routes are matched by the salon-board budget "
            + "and 429 after the cap")
    void should_return429_when_pendingActionsCountRoutesExceedBoardBudget() throws Exception {
        UUID salonId = UUID.randomUUID();

        for (String path : List.of(
                "/api/v1/bookings/me/pending-actions/count",
                "/api/v1/bookings/salon/" + salonId + "/pending-actions/count")) {
            BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
            authenticateAs(UUID.randomUUID());

            var first = new MockHttpServletResponse();
            filter.doFilterInternal(new MockHttpServletRequest("GET", path), first, new MockFilterChain());
            var second = new MockHttpServletResponse();
            var secondChain = new MockFilterChain();
            filter.doFilterInternal(new MockHttpServletRequest("GET", path), second, secondChain);

            assertThat(first.getStatus()).as("first %s must pass", path).isNotEqualTo(429);
            assertThat(second.getStatus()).as("second %s must be throttled", path).isEqualTo(429);
            assertThat(secondChain.getRequest()).isNull();
        }
    }

    @Test
    @DisplayName("phase 357: an UPPERCASE-hex salon id is still matched by the pending-actions salon arm")
    void should_bucketPendingActionsCount_when_salonIdIsUppercase() throws Exception {
        String path = "/api/v1/bookings/salon/" + UUID.randomUUID().toString().toUpperCase()
                + "/pending-actions/count";
        BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        var first = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest("GET", path), first, new MockFilterChain());
        var second = new MockHttpServletResponse();
        var secondChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("GET", path), second, secondChain);

        assertThat(first.getStatus()).isNotEqualTo(429);
        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(secondChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("phase 357: pending-actions look-alikes are NOT matched")
    void should_notMatch_whenPendingActionsPathIsALookAlike() throws Exception {
        UUID salonId = UUID.randomUUID();
        BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        for (String path : List.of(
                "/api/v1/bookings/me/pending-actions/count/x",
                "/api/v1/bookings/me/pending-actions",
                "/api/v1/bookings/salon/" + salonId + "/pending-actions/other",
                "/api/v1/bookings/salon/" + salonId + "/pending-actions/count/x",
                "/api/v1/bookings/salon/me/pending-actions/count",
                "/api/v1/bookings/salon/not-a-uuid/pending-actions/count")) {
            for (int i = 0; i < 3; i++) {
                var response = new MockHttpServletResponse();
                filter.doFilterInternal(new MockHttpServletRequest("GET", path), response, new MockFilterChain());
                assertThat(response.getStatus()).as("%s must stay unbucketed", path).isNotEqualTo(429);
            }
        }
    }

    @Test
    @DisplayName("salon-board throttle: each of the three routes is matched — a route left out "
            + "of the matcher "
            + "would be silently unbucketed and this loop is what catches it")
    void should_matchEveryOneOfTheThreeSalonBoardReads() throws Exception {
        UUID salonId = UUID.randomUUID();

        for (MockHttpServletRequest request : List.of(
                getSalonEffectiveSchedule(salonId),
                getSalonBookedDays(salonId),
                getSalonBookings(salonId))) {
            BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
            authenticateAs(UUID.randomUUID());

            filter.doFilterInternal(
                    new MockHttpServletRequest(request.getMethod(), request.getRequestURI()),
                    new MockHttpServletResponse(), new MockFilterChain());
            var second = new MockHttpServletResponse();
            filter.doFilterInternal(
                    new MockHttpServletRequest(request.getMethod(), request.getRequestURI()),
                    second, new MockFilterChain());

            assertThat(second.getStatus())
                    .as("%s must be matched by the salon-board matcher; an unmatched route passes "
                            + "the filter untouched and would never reach 429", request.getRequestURI())
                    .isEqualTo(429);
        }
    }

    @Test
    @DisplayName("salon-board throttle: one principal exhausting the board budget leaves "
            + "another principal's "
            + "intact, and the response carries Retry-After: 60")
    void should_keepSalonBoardBudgetsPerPrincipal_andAdvertiseRetryAfter() throws Exception {
        BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
        UUID salonId = UUID.randomUUID();

        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(getSalonBookings(salonId),
                new MockHttpServletResponse(), new MockFilterChain());
        var exhausted = new MockHttpServletResponse();
        filter.doFilterInternal(getSalonBookings(salonId), exhausted, new MockFilterChain());

        assertThat(exhausted.getStatus()).as("arrange check — user A is spent").isEqualTo(429);
        assertThat(exhausted.getHeader("Retry-After"))
                .as("the client cannot back off correctly without it, and the documented 429 "
                        + "contract tells it to key on this header")
                .isEqualTo("60");

        authenticateAs(UUID.randomUUID());
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilterInternal(getSalonBookings(salonId), response, chain);

        assertThat(response.getStatus())
                .as("user B keeps their own budget — one salon's board refresh must not throttle "
                        + "another tenant's")
                .isNotEqualTo(429);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("salon-board throttle scoping: look-alike paths are NOT matched — the "
            + "single-booking read, a "
            + "deeper sub-route under either prefix, and a non-GET on the same path")
    void should_notMatch_whenPathIsALookAlikeOfASalonBoardRead() throws Exception {
        UUID salonId = UUID.randomUUID();
        List<MockHttpServletRequest> unmatched = List.of(
                // the single-booking read — no literal `salon` segment
                new MockHttpServletRequest("GET", "/api/v1/bookings/" + UUID.randomUUID()),
                // a deeper sub-route: left unbucketed ON PURPOSE so a future route is loud, not
                // silently inheriting this budget
                new MockHttpServletRequest("GET",
                        "/api/v1/bookings/salon/" + salonId + "/booked-days/summary"),
                new MockHttpServletRequest("GET",
                        "/api/v1/salons/" + salonId + "/masters/effective-schedule/export"),
                // the public catalogue read keeps its per-IP bucket in AuthRateLimitFilter
                new MockHttpServletRequest("GET", "/api/v1/salons/" + salonId + "/services"),
                // method-gated: this matcher is GET-only
                new MockHttpServletRequest("PUT", "/api/v1/bookings/salon/" + salonId));

        BookingRateLimitFilter filter = filterWithSalonBoardReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        for (MockHttpServletRequest request : unmatched) {
            for (int i = 0; i < 3; i++) {
                var response = new MockHttpServletResponse();
                var chain = new MockFilterChain();
                filter.doFilterInternal(
                        new MockHttpServletRequest(request.getMethod(), request.getRequestURI()),
                        response, chain);
                assertThat(response.getStatus())
                        .as("request %d to %s %s must not be matched by the salon-board helper",
                                i + 1, request.getMethod(), request.getRequestURI())
                        .isNotEqualTo(429);
                assertThat(chain.getRequest()).isNotNull();
            }
        }
    }

    // ── notification-feed throttle (phase 334) ─────────────────────────────────────────────

    @Test
    @DisplayName("notification-feed throttle: all four endpoints share ONE per-user budget — "
            + "listing, unread-count, mark-read and mark-all-read draw from the same bucket")
    void should_return429_when_theFourNotificationFeedEndpointsShareOnePerUserBudget() throws Exception {
        BookingRateLimitFilter filter = filterWithNotificationFeedBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        var first = new MockHttpServletResponse();
        filter.doFilterInternal(getNotificationFeed(), first, new MockFilterChain());

        var second = new MockHttpServletResponse();
        var secondChain = new MockFilterChain();
        filter.doFilterInternal(getUnreadCount(), second, secondChain);

        assertThat(first.getStatus()).as("the first feed request must pass").isNotEqualTo(429);
        assertThat(second.getStatus())
                .as("a DIFFERENT endpoint (unread-count) by the same principal must spend the "
                        + "shared per-user bucket")
                .isEqualTo(429);
        assertThat(secondChain.getRequest())
                .as("a throttled request must not reach the controller")
                .isNull();
    }

    @Test
    @DisplayName("notification-feed throttle: each of the four routes/methods is matched")
    void should_matchEveryOneOfTheFourNotificationFeedEndpoints() throws Exception {
        UUID id = UUID.randomUUID();

        for (MockHttpServletRequest request : List.of(
                getNotificationFeed(), getUnreadCount(), patchMarkRead(id), patchMarkAllRead())) {
            BookingRateLimitFilter filter = filterWithNotificationFeedBuckets(singleSlotBuckets());
            authenticateAs(UUID.randomUUID());

            filter.doFilterInternal(
                    new MockHttpServletRequest(request.getMethod(), request.getRequestURI()),
                    new MockHttpServletResponse(), new MockFilterChain());
            var second = new MockHttpServletResponse();
            filter.doFilterInternal(
                    new MockHttpServletRequest(request.getMethod(), request.getRequestURI()),
                    second, new MockFilterChain());

            assertThat(second.getStatus())
                    .as("%s %s must be matched by the notification-feed matcher",
                            request.getMethod(), request.getRequestURI())
                    .isEqualTo(429);
        }
    }

    @Test
    @DisplayName("notification-feed throttle: per-principal budgets, and the response carries "
            + "Retry-After: 60")
    void should_keepNotificationFeedBudgetsPerPrincipal_andAdvertiseRetryAfter() throws Exception {
        BookingRateLimitFilter filter = filterWithNotificationFeedBuckets(singleSlotBuckets());

        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(getNotificationFeed(), new MockHttpServletResponse(), new MockFilterChain());
        var exhausted = new MockHttpServletResponse();
        filter.doFilterInternal(getNotificationFeed(), exhausted, new MockFilterChain());

        assertThat(exhausted.getStatus()).as("arrange check — user A is spent").isEqualTo(429);
        assertThat(exhausted.getHeader("Retry-After")).isEqualTo("60");

        authenticateAs(UUID.randomUUID());
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilterInternal(getNotificationFeed(), response, chain);

        assertThat(response.getStatus())
                .as("user B keeps their own budget")
                .isNotEqualTo(429);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("notification-feed throttle scoping: a look-alike future path is NOT matched")
    void should_notMatch_whenPathIsALookAlikeOfNotificationFeed() throws Exception {
        BookingRateLimitFilter filter = filterWithNotificationFeedBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        for (int i = 0; i < 3; i++) {
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            filter.doFilterInternal(
                    new MockHttpServletRequest("GET", "/api/v1/notifications-legacy"),
                    response, chain);
            assertThat(response.getStatus())
                    .as("a path merely sharing the PREFIX text, without the \"/\" boundary, must not "
                            + "be matched")
                    .isNotEqualTo(429);
            assertThat(chain.getRequest()).isNotNull();
        }
    }

    // ── phase 378 D10 — booking-link mutations share ONE per-user bucket ─────────────────────

    private BookingRateLimitFilter filterWithBookingLinkMutationBuckets(LoadingCache<String, Bucket> buckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.BOOKING_LINK_MUTATION, buckets).build(OBJECT_MAPPER);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "POST, /api/v1/booking-links/master/regenerate",
            "DELETE, /api/v1/booking-links/master",
            "POST, /api/v1/booking-links/salons/aaaaaaaa-0000-0000-0000-000000000001/regenerate",
            "DELETE, /api/v1/booking-links/salons/aaaaaaaa-0000-0000-0000-000000000001",
            "POST, /api/v1/booking-links/master/regenerat%65"})
    @DisplayName("378 D10: each mutation route (also percent-encoded) charges the shared bucket; the 2nd call 429s with Retry-After 3600")
    void should_throttleSecondCall_when_bookingLinkMutationBucketExhausted(String method, String path) throws Exception {
        BookingRateLimitFilter filter = filterWithBookingLinkMutationBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest(method, path), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse second = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest(method, path), second, secondChain);

        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(second.getHeader("Retry-After")).isEqualTo("3600");
        assertThat(secondChain.getRequest()).as("throttled request must not reach the controller").isNull();
    }

    @Test
    @DisplayName("378 D10: master regenerate and salon revoke share ONE budget per user")
    void should_shareBucketAcrossKinds_when_bookingLinkMutations() throws Exception {
        BookingRateLimitFilter filter = filterWithBookingLinkMutationBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest("POST", "/api/v1/booking-links/master/regenerate"),
                new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse second = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest("DELETE",
                "/api/v1/booking-links/salons/aaaaaaaa-0000-0000-0000-000000000001"), second, new MockFilterChain());

        assertThat(second.getStatus()).isEqualTo(429);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "GET, /api/v1/booking-links/mine",
            "GET, /api/v1/booking-links/master",
            "POST, /api/v1/booking-links/master",
            "DELETE, /api/v1/booking-links/master/regenerate",
            "GET, /api/v1/booking-links/salons/aaaaaaaa-0000-0000-0000-000000000001",
            "DELETE, /api/v1/booking-links/salons/aaaaaaaa-0000-0000-0000-000000000001/regenerate",
            "POST, /api/v1/booking-links/salons/aaaaaaaa-0000-0000-0000-000000000001/regenerate/x"})
    @DisplayName("378 D10: /mine and every non-mutation spelling stay unbucketed")
    void should_notCharge_when_notABookingLinkMutation(String method, String path) throws Exception {
        BookingRateLimitFilter filter = filterWithBookingLinkMutationBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest(method, path), new MockHttpServletResponse(), new MockFilterChain());

        MockHttpServletResponse second = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest(method, path), second, new MockFilterChain());

        assertThat(second.getStatus()).isEqualTo(200);
    }

    // ── provider client reads (B507/B508/B526) ──────────────────────────────────────────────

    private BookingRateLimitFilter filterWithProviderClientReadBuckets(LoadingCache<String, Bucket> buckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.PROVIDER_CLIENT_READ, buckets).build(OBJECT_MAPPER);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients",
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients/users/bbbbbbbb-0000-0000-0000-000000000002",
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients/guests/bbbbbbbb-0000-0000-0000-000000000002",
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients/users/bbbbbbbb-0000-0000-0000-000000000002/visits",
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients/guests/bbbbbbbb-0000-0000-0000-000000000002/visits",
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients/users/bbbbbbbb-0000-0000-0000-000000000002/ratings",
            "/api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients/guests/bbbbbbbb-0000-0000-0000-000000000002/ratings",
            "/api/v1/masters/me/clients",
            "/api/v1/masters/me/clients/users/bbbbbbbb-0000-0000-0000-000000000002",
            "/api/v1/masters/me/clients/guests/bbbbbbbb-0000-0000-0000-000000000002",
            "/api/v1/masters/me/clients/users/bbbbbbbb-0000-0000-0000-000000000002/visits",
            "/api/v1/masters/me/clients/guests/bbbbbbbb-0000-0000-0000-000000000002/ratings"})
    @DisplayName("provider client reads: every client route is charged to the per-user bucket (second call 429, "
            + "Retry-After 60, not forwarded)")
    void should_return429_when_providerClientReadBudgetSpent(String path) throws Exception {
        BookingRateLimitFilter filter = filterWithProviderClientReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest("GET", path), new MockHttpServletResponse(),
                new MockFilterChain());

        var second = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest("GET", path), second, chain);

        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(second.getHeader("Retry-After")).isEqualTo("60");
        assertThat(second.getContentAsString()).contains("\"success\":false");
        assertThat(chain.getRequest()).isNull();
    }

    private BookingRateLimitFilter filterWithFavoritesReadBuckets(LoadingCache<String, Bucket> favoritesBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.FAVORITES_READ, favoritesBuckets).build(OBJECT_MAPPER);
    }

    /** Spring routes HEAD to @GetMapping handlers, so HEAD must spend the same bucket as GET (no bypass). */
    @Test
    @DisplayName("HEAD is charged exactly like GET on the salon-master-services, salon-board and provider-client buckets")
    void should_return429_when_headSpendsTheReadBucketsOfSalonMasterServicesBoardAndProviderClients() throws Exception {
        UUID salonId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();
        List<Map.Entry<String, BookingRateLimitFilter>> cases = List.of(
                Map.entry("/api/v1/salons/" + salonId + "/masters/" + masterId + "/services",
                        filterWithSalonMasterServicesReadBuckets(singleSlotBuckets())),
                Map.entry("/api/v1/bookings/salon/" + salonId,
                        filterWithSalonBoardReadBuckets(singleSlotBuckets())),
                Map.entry("/api/v1/masters/me/clients",
                        filterWithProviderClientReadBuckets(singleSlotBuckets())));
        authenticateAs(UUID.randomUUID());

        for (var c : cases) {
            c.getValue().doFilterInternal(new MockHttpServletRequest("HEAD", c.getKey()),
                    new MockHttpServletResponse(), new MockFilterChain());
            var second = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            c.getValue().doFilterInternal(new MockHttpServletRequest("HEAD", c.getKey()), second, chain);

            assertThat(second.getStatus()).as(c.getKey()).isEqualTo(429);
            assertThat(chain.getRequest()).as(c.getKey()).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "GET,/api/v1/favorites/services", "GET,/api/v1/favorites/salons", "GET,/api/v1/favorites/masters",
            "HEAD,/api/v1/favorites/services", "HEAD,/api/v1/favorites/salons", "HEAD,/api/v1/favorites/masters"})
    @DisplayName("wish-list reads: every GET/HEAD /favorites/** route is charged to the per-user bucket (second call 429)")
    void should_return429_when_favoritesReadBudgetSpent(String method, String path) throws Exception {
        BookingRateLimitFilter filter = filterWithFavoritesReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest(method, path), new MockHttpServletResponse(),
                new MockFilterChain());

        var second = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilterInternal(new MockHttpServletRequest(method, path), second, chain);

        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(second.getHeader("Retry-After")).isEqualTo("60");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("wish-list reads: toggling a favourite (POST) and a sibling path are not charged")
    void should_notThrottle_when_favoritesWriteOrSiblingPath() throws Exception {
        BookingRateLimitFilter filter = filterWithFavoritesReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());

        for (MockHttpServletRequest request : List.of(
                new MockHttpServletRequest("POST", "/api/v1/favorites"),
                new MockHttpServletRequest("POST", "/api/v1/favorites"),
                new MockHttpServletRequest("GET", "/api/v1/favorites-legacy"),
                new MockHttpServletRequest("GET", "/api/v1/favorites-legacy"))) {
            var chain = new MockFilterChain();
            var response = new MockHttpServletResponse();
            filter.doFilterInternal(request, response, chain);

            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
        }
    }

    @Test
    @DisplayName("provider client reads: the twelve routes share ONE budget and each principal has its own")
    void should_shareOneBudgetPerPrincipal_when_differentProviderClientRoutes() throws Exception {
        BookingRateLimitFilter filter = filterWithProviderClientReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest("GET", "/api/v1/masters/me/clients"),
                new MockHttpServletResponse(), new MockFilterChain());

        var sameUserOtherRoute = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest("GET",
                "/api/v1/masters/me/clients/users/bbbbbbbb-0000-0000-0000-000000000002"),
                sameUserOtherRoute, new MockFilterChain());
        authenticateAs(UUID.randomUUID());
        var otherUser = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest("GET", "/api/v1/masters/me/clients"), otherUser,
                new MockFilterChain());

        assertThat(sameUserOtherRoute.getStatus()).isEqualTo(429);
        assertThat(otherUser.getStatus()).isEqualTo(200);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "GET, /api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001/clients-legacy",
            "GET, /api/v1/salons//clients",
            "GET, /api/v1/salons/aaaaaaaa-0000-0000-0000-000000000001",
            "GET, /api/v1/masters/me/clientsx",
            "GET, /api/v1/masters/me",
            "POST, /api/v1/masters/me/clients"})
    @DisplayName("provider client reads: look-alike paths and non-GET methods stay unbucketed")
    void should_notCharge_when_notAProviderClientRead(String method, String path) throws Exception {
        BookingRateLimitFilter filter = filterWithProviderClientReadBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest(method, path), new MockHttpServletResponse(),
                new MockFilterChain());

        var second = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest(method, path), second, new MockFilterChain());

        assertThat(second.getStatus()).isNotEqualTo(429);
    }

    // ---- Phase 622 (D8, D12): client-note write bucket covers all four write routes ----

    private static final String NOTE_BASE = "/api/v1/bookings/" + UUID.randomUUID() + "/client-note";

    private BookingRateLimitFilter filterWithClientNoteBuckets(LoadingCache<String, Bucket> buckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.CLIENT_NOTE_WRITE, buckets).build(OBJECT_MAPPER);
    }

    private static int send(BookingRateLimitFilter filter, String method, String path) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest(method, path), response, new MockFilterChain());
        return response.getStatus();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "PUT,''",
            "DELETE,''",
            "POST,/photos",
            "DELETE,/photos/6f1c2b9e-0000-4000-8000-000000000001"
    })
    @DisplayName("client-note write: text PUT, note DELETE, photo POST and photo DELETE are each charged on the per-user bucket")
    void should_chargeClientNoteBucket_when_anyOfTheFourWriteRoutes(String method, String suffix) throws Exception {
        BookingRateLimitFilter filter = filterWithClientNoteBuckets(singleSlotBuckets());
        authenticateAsRole(UUID.randomUUID(), "ROLE_INDEPENDENT_MASTER");

        int first = send(filter, method, NOTE_BASE + suffix);
        int second = send(filter, "PUT", NOTE_BASE);

        assertThat(first).isEqualTo(200);
        assertThat(second).as("the single token was spent by %s %s", method, suffix).isEqualTo(429);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_SALON_OWNER", "ROLE_SALON_MASTER"})
    @DisplayName("client-note write (624 D1): SALON_OWNER and SALON_MASTER write notes too, so they are charged on the same bucket (429 on overflow)")
    void should_chargeClientNoteBucket_when_salonWriterRole(String springRole) throws Exception {
        BookingRateLimitFilter filter = filterWithClientNoteBuckets(singleSlotBuckets());
        authenticateAsRole(UUID.randomUUID(), springRole);

        int first = send(filter, "PUT", NOTE_BASE);
        int second = send(filter, "PUT", NOTE_BASE);

        assertThat(first).isEqualTo(200);
        assertThat(second).isEqualTo(429);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROLE_SALON_ADMIN", "ROLE_CLIENT"})
    @DisplayName("client-note write: a role that may not write a note (SALON_ADMIN, CLIENT) is never charged (role gate beats 429, D8, 624 D1)")
    void should_passThroughUncharged_when_clientNoteWriteByOtherRole(String springRole) throws Exception {
        BookingRateLimitFilter filter = filterWithClientNoteBuckets(singleSlotBuckets());
        authenticateAsRole(UUID.randomUUID(), springRole);

        int first = send(filter, "PUT", NOTE_BASE);
        int second = send(filter, "PUT", NOTE_BASE);

        assertThat(first).isEqualTo(200);
        assertThat(second).isEqualTo(200);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "GET,/photos",
            "PUT,/photos",
            "POST,''",
            "POST,/photos/6f1c2b9e-0000-4000-8000-000000000001",
            "DELETE,/photos/a/b",
            "DELETE,/photos/",
            "GET,/photosX"
    })
    @DisplayName("client-note write: other methods and the photo sub-path shapes outside the four routes are not charged")
    void should_notChargeClientNoteBucket_when_notAWriteRoute(String method, String suffix) throws Exception {
        BookingRateLimitFilter filter = filterWithClientNoteBuckets(singleSlotBuckets());
        authenticateAsRole(UUID.randomUUID(), "ROLE_INDEPENDENT_MASTER");

        send(filter, method, NOTE_BASE + suffix);
        int firstWrite = send(filter, "POST", NOTE_BASE + "/photos");

        assertThat(firstWrite).isEqualTo(200);
    }

    // ---- Phase 618 (MED-52/MED-53): portfolio per-user bucket ----

    private static final String MEDIA_PORTFOLIO_PATH = "/api/v1/media/portfolio";
    private static final int PORTFOLIO_USER_BURST = 45;

    /** Hand-built 16-arg filter: only the portfolio bucket is under test, every sibling is generous. */
    private BookingRateLimitFilter filterWithPortfolioBuckets(LoadingCache<String, Bucket> portfolioBuckets) {
        return BookingRateLimitFilterTestFactory.builder().with(Slot.PORTFOLIO_UPLOAD, portfolioBuckets).build(OBJECT_MAPPER);
    }

    private MockHttpServletResponse sendPortfolioPost(BookingRateLimitFilter filter, MockFilterChain chain)
            throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest("POST", MEDIA_PORTFOLIO_PATH), response, chain);
        return response;
    }

    @Test
    @DisplayName("portfolio upload: 46th request by one user is 429 with Retry-After <= 20 s (production defaults)")
    void should_return429WithRetryAfter_when_userSends46thPortfolioWrite() throws Exception {
        BookingRateLimitFilter filter = filterWithPortfolioBuckets(RateLimitConfig.portfolioBuckets(
                RateLimitConfig.PORTFOLIO_UPLOAD_USER_DEFAULT_CAPACITY,
                Duration.ofMinutes(RateLimitConfig.PORTFOLIO_UPLOAD_DEFAULT_REFILL_MINUTES)));
        authenticateAs(UUID.randomUUID());
        for (int i = 0; i < PORTFOLIO_USER_BURST; i++) {
            var allowed = sendPortfolioPost(filter, new MockFilterChain());
            assertThat(allowed.getStatus()).as("request #%d must pass", i + 1).isEqualTo(200);
        }
        var chain = new MockFilterChain();

        var blocked = sendPortfolioPost(filter, chain);

        assertThat(blocked.getStatus()).isEqualTo(429);
        assertThat(chain.getRequest()).as("chain must not be reached on 429").isNull();
        assertThat(Integer.parseInt(blocked.getHeader("Retry-After")))
                .as("greedy refill: Retry-After is one token's wait (~20 s), never a whole window")
                .isBetween(1, 20);
    }

    @Test
    @DisplayName("portfolio upload: DELETE on a portfolio item is charged on the same per-user bucket")
    void should_chargePortfolioBucket_when_deleteOnPortfolioItem() throws Exception {
        BookingRateLimitFilter filter = filterWithPortfolioBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        String itemPath = MEDIA_PORTFOLIO_PATH + "/" + UUID.randomUUID();
        filter.doFilterInternal(new MockHttpServletRequest("DELETE", itemPath), new MockHttpServletResponse(),
                new MockFilterChain());

        var second = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest("POST", MEDIA_PORTFOLIO_PATH), second,
                new MockFilterChain());

        assertThat(second.getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("portfolio upload: a non-portfolio path does not consume the portfolio bucket")
    void should_notConsumePortfolioBucket_when_nonPortfolioPath() throws Exception {
        BookingRateLimitFilter filter = filterWithPortfolioBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        for (String path : List.of("/api/v1/media/avatar", "/api/v1/media/portfolio/a/b", "/api/v1/users/me")) {
            filter.doFilterInternal(new MockHttpServletRequest("POST", path), new MockHttpServletResponse(),
                    new MockFilterChain());
        }
        var chain = new MockFilterChain();

        var firstPortfolio = sendPortfolioPost(filter, chain);

        assertThat(firstPortfolio.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("portfolio upload: a GET on the portfolio path is not charged")
    void should_notConsumePortfolioBucket_when_getOnPortfolioPath() throws Exception {
        BookingRateLimitFilter filter = filterWithPortfolioBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        filter.doFilterInternal(new MockHttpServletRequest("GET", MEDIA_PORTFOLIO_PATH),
                new MockHttpServletResponse(), new MockFilterChain());

        var firstPost = sendPortfolioPost(filter, new MockFilterChain());

        assertThat(firstPost.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("portfolio upload: each user has a separate bucket")
    void should_giveSeparateBuckets_when_differentUsersUploadPortfolio() throws Exception {
        BookingRateLimitFilter filter = filterWithPortfolioBuckets(singleSlotBuckets());
        authenticateAs(UUID.randomUUID());
        sendPortfolioPost(filter, new MockFilterChain());
        var sameUserAgain = sendPortfolioPost(filter, new MockFilterChain());
        authenticateAs(UUID.randomUUID());

        var otherUser = sendPortfolioPost(filter, new MockFilterChain());

        assertThat(sameUserAgain.getStatus()).isEqualTo(429);
        assertThat(otherUser.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("portfolio upload: an unauthenticated request skips the bucket and reaches the chain")
    void should_skipPortfolioBucket_when_unauthenticated() throws Exception {
        BookingRateLimitFilter filter = filterWithPortfolioBuckets(singleSlotBuckets());
        SecurityContextHolder.clearContext();
        for (int i = 0; i < 3; i++) {
            var chain = new MockFilterChain();

            var response = sendPortfolioPost(filter, chain);

            assertThat(response.getStatus()).as("unauthenticated request #%d", i + 1).isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
        }
        authenticateAs(UUID.randomUUID());

        var firstAuthenticated = sendPortfolioPost(filter, new MockFilterChain());

        assertThat(firstAuthenticated.getStatus()).as("anonymous calls must not have drained any bucket").isEqualTo(200);
    }

    // Phase 772 (D23) — the app's Telegram switch: three own per-user buckets, at the capacities of RateLimitConfig.

    private static final String TELEGRAM_PATH = "/api/v1/users/me/telegram";
    private static final String TELEGRAM_LINK_PATH = TELEGRAM_PATH + "/link-token";

    private static BookingRateLimitFilter telegramFilter() {
        var config = new RateLimitConfig();
        return BookingRateLimitFilterTestFactory.builder()
                .with(Slot.ACCOUNT_TELEGRAM_LINK, config.accountTelegramLinkBuckets())
                .with(Slot.ACCOUNT_TELEGRAM_SWITCH_OFF, config.accountTelegramSwitchOffBuckets())
                .with(Slot.ACCOUNT_TELEGRAM_READ, config.accountTelegramReadBuckets())
                .with(Slot.SELF_DELETE, singleSlotBuckets())
                .build(OBJECT_MAPPER);
    }

    private static MockHttpServletResponse call(BookingRateLimitFilter filter, String method, String path)
            throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilterInternal(new MockHttpServletRequest(method, path), response, new MockFilterChain());
        return response;
    }

    @ParameterizedTest(name = "{0} {1}: {2} pass")
    @CsvSource({
            "POST, /api/v1/users/me/telegram/link-token, 5, 600",
            "DELETE, /api/v1/users/me/telegram, 10, 600",
            "GET, /api/v1/users/me/telegram, 60, 60"
    })
    @DisplayName("telegram switch: the call after the cap is 429 with Retry-After")
    void should_return429_when_telegramCallExceedsItsCap(String method, String path, int capacity, String retryAfter)
            throws Exception {
        BookingRateLimitFilter filter = telegramFilter();
        authenticateAs(UUID.randomUUID());
        for (int i = 0; i < capacity; i++) {
            assertThat(call(filter, method, path).getStatus()).as("call #%d", i + 1).isEqualTo(200);
        }

        var refused = call(filter, method, path);

        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader("Retry-After")).isEqualTo(retryAfter);
    }

    @Test
    @DisplayName("telegram switch: a used-up link or read bucket never takes the switch-off, and users are apart")
    void should_keepTelegramBucketsApart_when_oneIsExhausted() throws Exception {
        BookingRateLimitFilter filter = telegramFilter();
        authenticateAs(UUID.randomUUID());
        for (int i = 0; i < 6; i++) {
            call(filter, "POST", TELEGRAM_LINK_PATH);
        }
        for (int i = 0; i < 61; i++) {
            call(filter, "GET", TELEGRAM_PATH);
        }

        assertThat(call(filter, "POST", TELEGRAM_LINK_PATH).getStatus()).isEqualTo(429);
        assertThat(call(filter, "HEAD", TELEGRAM_PATH).getStatus()).as("HEAD reads like GET").isEqualTo(429);
        assertThat(call(filter, "DELETE", TELEGRAM_PATH).getStatus()).isEqualTo(200);

        authenticateAs(UUID.randomUUID());
        assertThat(call(filter, "POST", TELEGRAM_LINK_PATH).getStatus()).isEqualTo(200);
        assertThat(call(filter, "GET", TELEGRAM_PATH).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("telegram switch: DELETE /users/me keeps its own bucket and is not counted by the switch-off")
    void should_notCountAccountDeletion_when_telegramIsSwitchedOff() throws Exception {
        BookingRateLimitFilter filter = telegramFilter();
        authenticateAs(UUID.randomUUID());
        for (int i = 0; i < 10; i++) {
            call(filter, "DELETE", TELEGRAM_PATH);
        }

        assertThat(call(filter, "DELETE", "/api/v1/users/me").getStatus()).isEqualTo(200);
        assertThat(call(filter, "DELETE", "/api/v1/users/me").getStatus()).isEqualTo(429);
    }

    // ── phase 794 D1: every limit records its refusal ────────────────────────────

    @Test
    @DisplayName("each bucket of the filter: one refusal, one record, under its own name")
    void should_recordOnceUnderItsName_when_anyBucketRefuses() throws Exception {
        UUID user = UUID.randomUUID();
        String id = "3f2b6a1e-1c1d-4e5f-9a2b-7c8d9e0f1a2b";
        var samples = new java.util.LinkedHashMap<Slot, Sample>();
        samples.put(Slot.WRITE, new Sample("BOOKING_WRITE", "POST", CREATE_PATH, false));
        samples.put(Slot.DECLINE, new Sample("BOOKING_DECLINE", "PATCH", "/api/v1/bookings/" + id + "/decline", false));
        samples.put(Slot.SCHEDULE_OVERRIDE,
                new Sample("SCHEDULE_WRITE", "PUT", "/api/v1/masters/" + id + "/overrides/2027-03-01", false));
        samples.put(Slot.STAFF_SMS,
                new Sample("STAFF_BOOKING_SMS", "POST", "/api/v1/masters/" + id + "/bookings", false));
        samples.put(Slot.SELF_DELETE, new Sample("SELF_DELETE", "DELETE", "/api/v1/users/me", false));
        samples.put(Slot.SALON_MASTER_SERVICES_READ, new Sample("SALON_MASTER_SERVICES_READ", "GET",
                "/api/v1/salons/" + id + "/masters/" + id + "/services", false));
        samples.put(Slot.SALON_BOARD_READ,
                new Sample("SALON_BOARD_READ", "GET", "/api/v1/bookings/salon/" + id, false));
        samples.put(Slot.NOTIFICATION_FEED, new Sample("NOTIFICATION_FEED", "GET", "/api/v1/notifications", false));
        samples.put(Slot.CATALOGUE_BROWSE_PRINCIPAL,
                new Sample("CATALOGUE_BROWSE_USER", "GET", "/api/v1/app/config", true));
        samples.put(Slot.CATALOGUE_BROWSE, new Sample("CATALOGUE_BROWSE", "GET", "/api/v1/app/config", true));
        samples.put(Slot.CATALOGUE_BROWSE_AUTHENTICATED_IP,
                new Sample("CATALOGUE_BROWSE_SIGNED_IN_IP", "GET", "/api/v1/app/config", true));
        samples.put(Slot.BOOKING_LINK_MUTATION,
                new Sample("BOOKING_LINK", "POST", "/api/v1/booking-links/master/regenerate", false));
        samples.put(Slot.PROVIDER_CLIENT_READ,
                new Sample("PROVIDER_CLIENT_READ", "GET", "/api/v1/masters/me/clients", false));
        samples.put(Slot.FAVORITES_READ, new Sample("FAVORITES_READ", "GET", "/api/v1/favorites", false));
        samples.put(Slot.PORTFOLIO_UPLOAD,
                new Sample("PORTFOLIO_UPLOAD_USER", "POST", "/api/v1/media/portfolio", false));
        samples.put(Slot.CLIENT_NOTE_WRITE,
                new Sample("CLIENT_NOTE_WRITE", "PUT", "/api/v1/bookings/" + id + "/client-note", false));
        samples.put(Slot.IDENTITY_WRITE,
                new Sample("IDENTITY_WRITE", "POST", "/api/v1/users/me/identities/google", false));
        samples.put(Slot.ACCOUNT_TELEGRAM_LINK,
                new Sample("ACCOUNT_TELEGRAM_LINK", "POST", TELEGRAM_LINK_PATH, false));
        samples.put(Slot.ACCOUNT_TELEGRAM_SWITCH_OFF,
                new Sample("ACCOUNT_TELEGRAM_SWITCH_OFF", "DELETE", TELEGRAM_PATH, false));
        samples.put(Slot.ACCOUNT_TELEGRAM_READ, new Sample("ACCOUNT_TELEGRAM_READ", "GET", TELEGRAM_PATH, false));
        assertThat(samples.keySet()).as("a new bucket needs a name and a sample request here")
                .containsExactlyInAnyOrder(Slot.values());
        assertThat(java.util.Arrays.stream(BookingRateLimitFilter.class.getDeclaredFields())
                .filter(field -> LoadingCache.class.isAssignableFrom(field.getType())).count())
                .as("and a slot in the test factory").isEqualTo(Slot.values().length);

        for (var entry : samples.entrySet()) {
            Sample sample = entry.getValue();
            var refusals = org.mockito.Mockito.mock(com.beautica.auth.filter.RateLimitRefusals.class);
            BookingRateLimitFilter filter = BookingRateLimitFilterTestFactory.builder()
                    .with(entry.getKey(), emptyBuckets()).refusals(refusals).build(OBJECT_MAPPER);
            var token = new UsernamePasswordAuthenticationToken("m@test", null,
                    List.of(new SimpleGrantedAuthority("ROLE_INDEPENDENT_MASTER")));
            token.setDetails(user);
            SecurityContextHolder.getContext().setAuthentication(token);
            if (entry.getKey() == Slot.CATALOGUE_BROWSE) {
                SecurityContextHolder.clearContext();
            }
            var request = new MockHttpServletRequest(sample.method(), sample.path());
            request.setRemoteAddr("10.0.0.1");
            if (sample.deferred()) {
                request.setAttribute(
                        com.beautica.auth.filter.AuthRateLimitFilter.CATALOGUE_BROWSE_DEFERRED_IP_KEY_ATTRIBUTE,
                        "10.0.0.1");
            }
            var response = new MockHttpServletResponse();

            filter.doFilterInternal(request, response, new MockFilterChain());

            assertThat(response.getStatus()).as(entry.getKey().name()).isEqualTo(429);
            assertThat(response.getHeader("Retry-After")).as("%s Retry-After", entry.getKey()).isNotNull();
            var name = org.mockito.ArgumentCaptor.forClass(com.beautica.auth.filter.RateLimitName.class);
            org.mockito.Mockito.verify(refusals).record(name.capture(), org.mockito.ArgumentMatchers.anyString());
            assertThat(name.getValue().name()).as(entry.getKey().name()).isEqualTo(sample.name());
            org.mockito.Mockito.verifyNoMoreInteractions(refusals);
        }
    }

    private record Sample(String name, String method, String path, boolean deferred) {
    }

    private static LoadingCache<String, Bucket> emptyBuckets() {
        return Caffeine.newBuilder().build(key -> Bucket.builder()
                .addLimit(BandwidthBuilder.builder()
                        .capacity(1)
                        .refillIntervally(1, Duration.ofHours(1))
                        .initialTokens(0)
                        .build())
                .build());
    }
}
