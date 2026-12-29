package com.beautica.review.service;

import com.beautica.booking.entity.Booking;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.config.CacheConfig;
import com.beautica.config.ClockConfig;
import com.beautica.master.entity.Master;
import com.beautica.master.repository.MasterRepository;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.review.dto.ReviewResponse;
import com.beautica.review.dto.SalonReviewResponse;
import com.beautica.review.dto.SalonReviewSort;
import com.beautica.review.entity.Review;
import com.beautica.review.repository.ReviewRepository;
import com.beautica.salon.repository.SalonRepository;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// ClockConfig is part of the slice because ReviewService constructor-injects a Clock (the §G
// review-eligibility instant). It is the real production bean, not a stub: nothing asserted here
// depends on the value of "now" — the slice only exercises @Cacheable hit/miss behaviour — so a
// pinned Clock would add a fixture with no assertion behind it. Without this the whole slice fails
// to start with "Parameter 6 ... required a bean of type 'java.time.Clock'".
@SpringBootTest(
        classes = {ReviewService.class, CacheConfig.class, ClockConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@DisplayName("ReviewService — @Cacheable cache-hit behaviour")
class ReviewServiceCacheTest {

    @MockitoBean ReviewRepository reviewRepository;
    @MockitoBean BookingRepository bookingRepository;
    @MockitoBean com.beautica.booking.repository.AppointmentRepository appointmentRepository;
    @MockitoBean SalonRepository salonRepository;
    @MockitoBean MasterRepository masterRepository;
    @MockitoBean ApplicationEventPublisher eventPublisher;
    @MockitoBean InAppNotificationService inAppNotificationService;
    // B589: createReview-only seam (void no-op); the @Cacheable read paths under test never call it.
    @MockitoBean com.beautica.common.security.ReviewAccountWall reviewAccountWall;

    @Autowired ReviewService reviewService;
    @Autowired CacheManager cacheManager;

    @BeforeEach
    void clearCaches() {
        Cache reviewDetail = cacheManager.getCache("review-detail");
        if (reviewDetail != null) reviewDetail.clear();

        Cache reviewsByMaster = cacheManager.getCache("reviews-by-master");
        if (reviewsByMaster != null) reviewsByMaster.clear();

        Cache reviewsBySalon = cacheManager.getCache("reviews-by-salon");
        if (reviewsBySalon != null) reviewsBySalon.clear();
    }

    @Test
    @DisplayName("returns cached result on second call for same review ID — repository hit count must be exactly one")
    void should_returnCachedResult_when_getReviewCalledTwiceWithSameId() {
        UUID reviewId = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        // Arrange
        User client = mock(User.class);
        when(client.getFirstName()).thenReturn("Anna");
        when(client.getLastName()).thenReturn("Koval");

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        Review review = mock(Review.class);
        when(review.getId()).thenReturn(reviewId);
        when(review.getClient()).thenReturn(client);
        when(review.getMaster()).thenReturn(master);
        Booking booking = mockBookingWithServiceName("Manicure");
        when(review.getBooking()).thenReturn(booking);
        when(review.getRating()).thenReturn((short) 5);
        when(review.getComment()).thenReturn("Excellent");
        when(review.getCreatedAt()).thenReturn(OffsetDateTime.now(ZoneOffset.UTC).toInstant());

        when(reviewRepository.findByIdWithAssociations(reviewId)).thenReturn(Optional.of(review));

        // Act — call twice with the same ID
        ReviewResponse first = reviewService.getReview(reviewId);
        ReviewResponse second = reviewService.getReview(reviewId);

        // Assert — repository must be called exactly once; second result is served from cache
        verify(reviewRepository, times(1)).findByIdWithAssociations(reviewId);
        assertThat(second).isEqualTo(first);
        assertThat(second.id()).isEqualTo(reviewId);
        assertThat(second.masterId()).isEqualTo(masterId);
    }

    @Test
    @DisplayName("does not collide cache entries across different review IDs — each ID hits the repository once")
    void should_hitRepositoryTwice_when_getReviewCalledWithDifferentIds() {
        UUID reviewId1 = UUID.randomUUID();
        UUID reviewId2 = UUID.randomUUID();
        UUID masterId = UUID.randomUUID();

        // Arrange
        User client = mock(User.class);
        when(client.getFirstName()).thenReturn("Ivan");
        when(client.getLastName()).thenReturn("Petrenko");

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        Review review1 = buildReview(reviewId1, client, master, (short) 4, "Good");
        Review review2 = buildReview(reviewId2, client, master, (short) 3, "Average");

        when(reviewRepository.findByIdWithAssociations(reviewId1)).thenReturn(Optional.of(review1));
        when(reviewRepository.findByIdWithAssociations(reviewId2)).thenReturn(Optional.of(review2));

        // Act — different IDs — both must reach the repository (no cache collision)
        ReviewResponse first = reviewService.getReview(reviewId1);
        ReviewResponse second = reviewService.getReview(reviewId2);

        // Assert — each distinct ID hits the repository exactly once
        verify(reviewRepository, times(1)).findByIdWithAssociations(reviewId1);
        verify(reviewRepository, times(1)).findByIdWithAssociations(reviewId2);
        assertThat(first.id()).isEqualTo(reviewId1);
        assertThat(second.id()).isEqualTo(reviewId2);
    }

    // ── reviews-by-master cache (FIX 13) ─────────────────────────────────────

    @Test
    @DisplayName("master reviews page: second call with the same master, sort and page is served from cache — repository hit once")
    void should_returnCachedPage_when_getReviewsForMasterCalledTwice() {
        UUID masterId = UUID.randomUUID();
        UUID reviewId = UUID.randomUUID();
        Pageable pageable = PageRequest.of(0, 20);

        // Arrange — one review page from repository
        User client = mock(User.class);
        when(client.getFirstName()).thenReturn("Olha");
        when(client.getLastName()).thenReturn("Bondar");

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        Review review = mock(Review.class);
        when(review.getId()).thenReturn(reviewId);
        when(review.getClient()).thenReturn(client);
        when(review.getMaster()).thenReturn(master);
        Booking booking = mockBookingWithServiceName("Manicure");
        when(review.getBooking()).thenReturn(booking);
        when(review.getRating()).thenReturn((short) 4);
        when(review.getComment()).thenReturn("Good");
        when(review.getCreatedAt()).thenReturn(OffsetDateTime.now(ZoneOffset.UTC).toInstant());

        Page<UUID> idPage = new PageImpl<>(List.of(reviewId), pageable, 1);
        when(reviewRepository.findIdsByMasterIdOrderByCreatedAtDesc(masterId, PageRequest.of(0, 20)))
                .thenReturn(idPage);
        when(reviewRepository.findByIdsWithGraph(List.of(reviewId)))
                .thenReturn(List.of(review));

        // Act — two calls with same masterId + page args
        Page<ReviewResponse> first  = reviewService.getReviewsForMaster(masterId, SalonReviewSort.NEWEST, pageable);
        Page<ReviewResponse> second = reviewService.getReviewsForMaster(masterId, SalonReviewSort.NEWEST, pageable);

        // Assert — repository accessed only once; second result is from cache
        verify(reviewRepository, times(1)).findIdsByMasterIdOrderByCreatedAtDesc(masterId, PageRequest.of(0, 20));
        assertThat(second.getContent()).hasSize(1);
        assertThat(second.getContent().get(0).id()).isEqualTo(first.getContent().get(0).id());
    }

    @Test
    @DisplayName("master reviews page: NEWEST and HIGHEST sorts are cached under separate keys — each sort hits its repository query once")
    void should_cacheIndependently_when_getReviewsForMasterCalledWithDifferentSort() {
        UUID masterId = UUID.randomUUID();
        UUID reviewId = UUID.randomUUID();
        Pageable pageable = PageRequest.of(0, 20);

        User client = mock(User.class);
        when(client.getFirstName()).thenReturn("Olha");
        when(client.getLastName()).thenReturn("Bondar");

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);

        Review review = buildReview(reviewId, client, master, (short) 4, "Good");
        Page<UUID> idPage = new PageImpl<>(List.of(reviewId), pageable, 1);

        when(reviewRepository.findIdsByMasterIdOrderByCreatedAtDesc(masterId, PageRequest.of(0, 20)))
                .thenReturn(idPage);
        when(reviewRepository.findIdsByMasterIdOrderByRatingDescCreatedAtDesc(masterId, PageRequest.of(0, 20)))
                .thenReturn(idPage);
        when(reviewRepository.findByIdsWithGraph(List.of(reviewId)))
                .thenReturn(List.of(review));

        // Act — same masterId/page, two DIFFERENT sort dimensions
        reviewService.getReviewsForMaster(masterId, SalonReviewSort.NEWEST, pageable);
        reviewService.getReviewsForMaster(masterId, SalonReviewSort.HIGHEST, pageable);

        // Assert — each distinct sort dimension hits its own repository method exactly once
        // (no cache-key collision between NEWEST and HIGHEST for the same master/page — sort is
        // part of the reviews-by-master cache key, Phase 8.11 decision 3).
        verify(reviewRepository, times(1))
                .findIdsByMasterIdOrderByCreatedAtDesc(masterId, PageRequest.of(0, 20));
        verify(reviewRepository, times(1))
                .findIdsByMasterIdOrderByRatingDescCreatedAtDesc(masterId, PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("review-detail (sync=true): an evict racing an in-flight load waits for it and then drops the "
            + "loaded entry — a review hidden while a reader was loading it is never pinned for the TTL")
    void should_dropInFlightLoad_when_moderationEvictRacesLoad() throws Exception {
        UUID reviewId = UUID.randomUUID();
        User client = mock(User.class);
        Master master = mock(Master.class);
        Review review = buildReview(reviewId, client, master, (short) 1, "Погано");
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(reviewRepository.findByIdWithAssociations(reviewId)).thenAnswer(invocation -> {
            loading.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return Optional.of(review);
        });
        Cache reviewDetail = cacheManager.getCache("review-detail");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ReviewResponse> reader = pool.submit(() -> reviewService.getReview(reviewId));
            assertThat(loading.await(5, TimeUnit.SECONDS)).as("reader is inside the load").isTrue();
            Future<?> evictor = pool.submit(() -> reviewDetail.evict(reviewId));

            assertThatThrownBy(() -> evictor.get(200, TimeUnit.MILLISECONDS))
                    .as("the evict waits behind the in-flight load").isInstanceOf(TimeoutException.class);
            release.countDown();
            reader.get(5, TimeUnit.SECONDS);
            evictor.get(5, TimeUnit.SECONDS);

            assertThat(reviewDetail.get(reviewId)).as("the stale load did not survive the evict").isNull();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private Review buildReview(UUID id, User client, Master master, short rating, String comment) {
        Review r = mock(Review.class);
        when(r.getId()).thenReturn(id);
        when(r.getClient()).thenReturn(client);
        when(r.getMaster()).thenReturn(master);
        Booking booking = mockBookingWithServiceName("Manicure");
        when(r.getBooking()).thenReturn(booking);
        when(r.getRating()).thenReturn(rating);
        when(r.getComment()).thenReturn(comment);
        when(r.getCreatedAt()).thenReturn(OffsetDateTime.now(ZoneOffset.UTC).toInstant());
        return r;
    }

    // review.booking is NOT NULL (unique FK) and Booking.masterService is NOT NULL, so
    // ReviewResponse.from never null-checks the chain — every mock that reaches
    // ReviewResponse.from must stub getBooking(), or the mock's default `null` return NPEs.
    private static Booking mockBookingWithServiceName(String serviceName) {
        ServiceDefinition serviceDefinition = mock(ServiceDefinition.class);
        when(serviceDefinition.getName()).thenReturn(serviceName);

        MasterServiceAssignment masterService = mock(MasterServiceAssignment.class);
        when(masterService.getServiceDefinition()).thenReturn(serviceDefinition);

        Booking booking = mock(Booking.class);
        when(booking.getMasterService()).thenReturn(masterService);
        return booking;
    }

    // ── reviews-by-salon cache (Finding 1 — perf follow-up) ─────────────────────

    @Test
    @DisplayName("salon reviews page: second call with the same salon, sort and page is served from cache — repository hit once")
    void should_returnCachedPage_when_getSalonReviewsCalledTwiceWithSameArgs() {
        UUID salonId = UUID.randomUUID();
        UUID reviewId = UUID.randomUUID();
        Pageable pageable = PageRequest.of(0, 20);

        Review review = buildSalonReview(reviewId);

        Page<UUID> idPage = new PageImpl<>(List.of(reviewId), pageable, 1);
        when(reviewRepository.findIdsBySalonIdOrderByCreatedAtDesc(salonId, PageRequest.of(0, 20)))
                .thenReturn(idPage);
        when(reviewRepository.findByIdsWithGraphForSalonReviews(List.of(reviewId)))
                .thenReturn(List.of(review));

        // Act — two calls with identical salonId/sort/page args
        Page<SalonReviewResponse> first  = reviewService.getSalonReviews(salonId, SalonReviewSort.NEWEST, pageable);
        Page<SalonReviewResponse> second = reviewService.getSalonReviews(salonId, SalonReviewSort.NEWEST, pageable);

        // Assert — repository accessed only once; second result is served from cache
        verify(reviewRepository, times(1))
                .findIdsBySalonIdOrderByCreatedAtDesc(salonId, PageRequest.of(0, 20));
        assertThat(second.getContent()).hasSize(1);
        assertThat(second.getContent().get(0).id()).isEqualTo(first.getContent().get(0).id());
    }

    @Test
    @DisplayName("salon reviews page: NEWEST and HIGHEST sorts are cached under separate keys — each sort hits its repository query once")
    void should_cacheIndependently_when_getSalonReviewsCalledWithDifferentSort() {
        UUID salonId = UUID.randomUUID();
        UUID reviewId = UUID.randomUUID();
        Pageable pageable = PageRequest.of(0, 20);

        Review review = buildSalonReview(reviewId);
        Page<UUID> idPage = new PageImpl<>(List.of(reviewId), pageable, 1);

        when(reviewRepository.findIdsBySalonIdOrderByCreatedAtDesc(salonId, PageRequest.of(0, 20)))
                .thenReturn(idPage);
        when(reviewRepository.findIdsBySalonIdOrderByRatingDescCreatedAtDesc(salonId, PageRequest.of(0, 20)))
                .thenReturn(idPage);
        when(reviewRepository.findByIdsWithGraphForSalonReviews(List.of(reviewId)))
                .thenReturn(List.of(review));

        // Act — same salonId/page, two DIFFERENT sort dimensions
        reviewService.getSalonReviews(salonId, SalonReviewSort.NEWEST, pageable);
        reviewService.getSalonReviews(salonId, SalonReviewSort.HIGHEST, pageable);

        // Assert — each distinct sort dimension hits its own repository method exactly once
        // (no cache-key collision between NEWEST and HIGHEST for the same salon/page).
        verify(reviewRepository, times(1))
                .findIdsBySalonIdOrderByCreatedAtDesc(salonId, PageRequest.of(0, 20));
        verify(reviewRepository, times(1))
                .findIdsBySalonIdOrderByRatingDescCreatedAtDesc(salonId, PageRequest.of(0, 20));
    }

    private Review buildSalonReview(UUID reviewId) {
        UUID masterId = UUID.randomUUID();

        User client = mock(User.class);
        when(client.getFirstName()).thenReturn("Olena");
        when(client.getLastName()).thenReturn("Shevchenko");

        User masterUser = mock(User.class);
        when(masterUser.getFirstName()).thenReturn("Iryna");
        when(masterUser.getLastName()).thenReturn("Kovalenko");

        Master master = mock(Master.class);
        when(master.getId()).thenReturn(masterId);
        when(master.getUser()).thenReturn(masterUser);

        ServiceDefinition serviceDefinition = mock(ServiceDefinition.class);
        when(serviceDefinition.getName()).thenReturn("Manicure");

        MasterServiceAssignment masterService = mock(MasterServiceAssignment.class);
        when(masterService.getServiceDefinition()).thenReturn(serviceDefinition);

        Booking booking = mock(Booking.class);
        when(booking.getMasterService()).thenReturn(masterService);

        Review review = mock(Review.class);
        when(review.getId()).thenReturn(reviewId);
        when(review.getClient()).thenReturn(client);
        when(review.getMaster()).thenReturn(master);
        when(review.getBooking()).thenReturn(booking);
        when(review.getRating()).thenReturn((short) 5);
        when(review.getComment()).thenReturn("Great service");
        when(review.getCreatedAt()).thenReturn(OffsetDateTime.now(ZoneOffset.UTC).toInstant());
        return review;
    }
}
