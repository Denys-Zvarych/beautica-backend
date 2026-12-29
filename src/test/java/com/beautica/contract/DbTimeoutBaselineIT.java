package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.booking.retention.GuestPiiAnonymisationResult;
import com.beautica.booking.retention.GuestPiiAnonymisationService;
import com.beautica.booking.service.BookingLinkRetirementService;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ConflictException;
import com.beautica.common.exception.GlobalExceptionHandler;
import com.beautica.common.exception.ServiceUnavailableMessages;
import com.beautica.common.security.PhoneHasher;
import com.beautica.config.BookingLinksProperties;
import com.beautica.config.TestSecurityConfig;
import com.beautica.notification.telegram.link.TelegramLinkRows;
import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.beautica.notification.telegram.link.TelegramLinkTestSupport;
import com.beautica.service.dto.BulkCreateServicesRequest;
import com.beautica.service.dto.BulkServiceItemRequest;
import com.beautica.service.entity.PriceType;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.HeldDbLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.beautica.notification.telegram.link.TelegramLinkTestSupport.GUEST_PHONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Phase 704 — how a real Postgres {@code lock_timeout} (55P03) or {@code statement_timeout} (57014) is answered today,
 * for the places no earlier test pinned with a held lock. A second connection holds the lock ({@link HeldDbLock},
 * closed by try-with-resources); no exception is mocked, so a change in Hibernate's or Spring's translation shows here.
 */
@Import(TestSecurityConfig.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("Phase 704 — real lock and statement timeouts are translated as today")
class DbTimeoutBaselineIT extends AbstractIntegrationTest {

    private static final Duration LOCK_TIMEOUT_FLOOR = Duration.ofMillis(2_500);
    private static final Duration STATEMENT_TIMEOUT_FLOOR = Duration.ofMillis(4_500);
    private static final String RETENTION_ABORT = "Guest PII retention: claim batch aborted";

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private DataSource dataSource;
    @Autowired private BookingLinksProperties bookingLinksProperties;
    @Autowired private BookingLinkRetirementService retirementService;
    @Autowired private GuestPiiAnonymisationService anonymisationService;
    @Autowired private PhoneHasher phoneHasher;

    private BookingTestFixtures fixtures() {
        return new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    private <T> ResponseEntity<String> send(HttpMethod method, String url, String token, T body) {
        return restTemplate.exchange(url, method, new HttpEntity<>(body, fixtures().bearerHeaders(token)), String.class);
    }

    private void assertErrorBody(ResponseEntity<String> response, HttpStatus status, String message) throws Exception {
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(status);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("success").asBoolean(true)).isFalse();
        assertThat(body.path("data").isNull()).as("body=%s", response.getBody()).isTrue();
        assertThat(body.path("message").asText()).isEqualTo(message);
    }

    private static void assertOneTimeoutErrorLine(CapturedOutput output, String place) {
        assertThat(output.getOut().lines()
                .filter(line -> line.contains("service=postgres") && line.contains("reason=statement_timeout")))
                .singleElement().asString()
                .contains("ERROR", place)
                .doesNotContain("SELECT");
    }

    private static void assertWaited(long startedNanos, Duration floor) {
        assertThat(Duration.ofNanos(System.nanoTime() - startedNanos))
                .as("answered only after waiting on the held lock").isGreaterThanOrEqualTo(floor);
    }

    @Test
    @DisplayName("GlobalExceptionHandler: HTTP call on a locked row past lock_timeout is 409 with the general text")
    void should_return409GeneralText_when_httpCallWaitsOnLockedRow() throws Exception {
        bookingLinksProperties.setShareEnabled(true);
        UUID salonId = BookableMasterSeeder.insertSalon(jdbcTemplate, "Baseline Row Lock");
        String email = "b704-admin-" + UUID.randomUUID() + "@beautica.test";
        fixtures().createUser(email, "SALON_ADMIN", salonId);
        String token = fixtures().tokenFor(email);

        long started;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.salonRow(dataSource, salonId)) {
            started = System.nanoTime();
            response = send(HttpMethod.GET, "/api/v1/booking-links/mine", token, null);
        }

        assertWaited(started, LOCK_TIMEOUT_FLOOR);
        assertErrorBody(response, HttpStatus.CONFLICT, GlobalExceptionHandler.GENERIC_CONFLICT_MESSAGE);
    }

    @Test
    @DisplayName("GlobalExceptionHandler: HTTP call past statement_timeout is 503 with the general text")
    void should_return503GeneralText_when_httpCallExceedsStatementTimeout() throws Exception {
        String email = "b704-slow-" + UUID.randomUUID() + "@beautica.test";
        UUID userId = fixtures().createUser(email, "CLIENT", null);
        String token = fixtures().tokenFor(email);

        long started;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.userRow(dataSource, userId)) {
            started = System.nanoTime();
            response = send(HttpMethod.PATCH, "/api/v1/users/me", token, Map.of("firstName", "Оновлене"));
        }

        assertWaited(started, STATEMENT_TIMEOUT_FLOOR);
        assertErrorBody(response, HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.GENERIC);
        assertThat(jdbcTemplate.queryForObject("SELECT first_name FROM users WHERE id = ?", String.class, userId))
                .as("nothing written").isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/search/masters", "/api/v1/search/salons"})
    @DisplayName("GlobalExceptionHandler: search past statement_timeout is 503 then 200 after the release")
    void should_return503GeneralText_when_searchExceedsStatementTimeout(String url, CapturedOutput output)
            throws Exception {
        long started;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.masterServicesTable(dataSource)) {
            started = System.nanoTime();
            response = restTemplate.getForEntity(url, String.class);
        }

        assertWaited(started, STATEMENT_TIMEOUT_FLOOR);
        assertErrorBody(response, HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.GENERIC);
        ResponseEntity<String> retried = restTemplate.getForEntity(url, String.class);
        assertThat(retried.getStatusCode()).as("body=%s", retried.getBody()).isEqualTo(HttpStatus.OK);
        assertOneTimeoutErrorLine(output, "at StrictBookableResolver.candidateIds(");
    }

    @Test
    @DisplayName("GlobalExceptionHandler: dashboard revenue past statement_timeout is 503, then 200 after the release")
    void should_return503GeneralText_when_dashboardExceedsStatementTimeout(CapturedOutput output) throws Exception {
        String email = "b769-dash-" + UUID.randomUUID() + "@beautica.test";
        fixtures().createIndependentMaster(email);
        String token = fixtures().tokenFor(email);

        long started;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.bookingsTable(dataSource)) {
            started = System.nanoTime();
            response = send(HttpMethod.GET, "/api/v1/dashboard/revenue", token, null);
        }

        assertWaited(started, STATEMENT_TIMEOUT_FLOOR);
        assertErrorBody(response, HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.GENERIC);
        ResponseEntity<String> retried = send(HttpMethod.GET, "/api/v1/dashboard/revenue", token, null);
        assertThat(retried.getStatusCode()).as("body=%s", retried.getBody()).isEqualTo(HttpStatus.OK);
        assertOneTimeoutErrorLine(output, "at DashboardService.executeQuery(");
    }

    @Test
    @DisplayName("ServiceCatalogService: bulk setup behind a held setup lock is 503 «setup busy»")
    void should_return503SetupBusy_when_bulkSetupLockHeld() throws Exception {
        String email = "b704-bulk-" + UUID.randomUUID() + "@beautica.test";
        UUID masterId = fixtures().createIndependentMaster(email);
        String token = fixtures().tokenFor(email);
        UUID typeId = jdbcTemplate.queryForObject("SELECT id FROM service_types WHERE is_active "
                + "AND platform_category_name = 'NAIL_SERVICE' ORDER BY id LIMIT 1", UUID.class);
        BulkCreateServicesRequest request = new BulkCreateServicesRequest(List.of(
                new BulkServiceItemRequest(typeId, 60, PriceType.FIXED, new BigDecimal("500.00"), null, null, null)));

        long started;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.bulkSetupLock(dataSource, masterId)) {
            started = System.nanoTime();
            response = send(HttpMethod.POST, "/api/v1/independent-masters/me/services/bulk", token, request);
        }

        assertWaited(started, LOCK_TIMEOUT_FLOOR);
        assertErrorBody(response, HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.SERVICE_SETUP_BUSY);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM service_definitions WHERE owner_id = ?",
                Integer.class, masterId)).isZero();
    }

    @Test
    @DisplayName("BookingLinkRetirementService: a held slug lock is the «changed, refresh» conflict (409 on the wire)")
    void should_throwStaleConflict_when_slugLockHeld() throws Exception {
        bookingLinksProperties.setShareEnabled(true);
        String slug = "b704-slug-ab12";
        UUID masterId = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, "Baseline");
        jdbcTemplate.update("UPDATE masters SET booking_slug = ? WHERE id = ?", slug, masterId);
        UUID userId = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        String token = jwtTokenProvider.generateAccessToken(
                userId, "u-" + userId + "@beautica.test", Role.INDEPENDENT_MASTER);
        String staleMessage = (String) ReflectionTestUtils.getField(
                Class.forName("com.beautica.booking.service.BookingLinkRetirementWriter"), "STALE_MESSAGE");

        Throwable thrown;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.salonSlugCandidates(dataSource, new String[] {slug})) {
            thrown = catchThrowable(() -> retirementService.regenerateMaster(userId, slug));
            response = send(HttpMethod.POST, "/api/v1/booking-links/master/regenerate", token,
                    Map.of("currentSlug", slug));
        }

        assertThat(thrown).isInstanceOf(ConflictException.class).hasMessage(staleMessage);
        assertThat(((BusinessException) thrown).getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorBody(response, HttpStatus.CONFLICT, GlobalExceptionHandler.GENERIC_CONFLICT_MESSAGE);
        assertThat(jdbcTemplate.queryForObject("SELECT booking_slug FROM masters WHERE id = ?", String.class, masterId))
                .isEqualTo(slug);
    }

    private UUID dueGuestBookingWithLink() {
        UUID bookingId = new TelegramLinkTestSupport(jdbcTemplate, passwordEncoder).guestBooking(GUEST_PHONE);
        new TelegramLinkRows(jdbcTemplate).link(phoneHasher.hash(GUEST_PHONE).hash(), 7_040_000_001L,
                TelegramLinkStatus.ACTIVE, Instant.now());
        return bookingId;
    }

    private void assertRunStoppedCleanly(UUID bookingId, GuestPiiAnonymisationResult result, CapturedOutput output,
                                         String exceptionName) {
        assertThat(result.bookingsAnonymised()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT guest_phone FROM bookings WHERE id = ?", String.class,
                bookingId)).as("batch rolled back").isEqualTo(GUEST_PHONE);
        assertThat(output.getOut().split(RETENTION_ABORT, -1)).as("exactly one warning").hasSize(2);
        assertThat(output.getOut().lines().filter(line -> line.contains(RETENTION_ABORT)).findFirst().orElseThrow())
                .contains("WARN").contains("(" + exceptionName + ")");
    }

    @Test
    @DisplayName("GuestPiiAnonymisationService: lock_timeout in the claim batch ends the run with one warning")
    void should_stopRunAndWarnOnce_when_claimBatchHitsRealLockTimeout(CapturedOutput output) throws Exception {
        UUID bookingId = dueGuestBookingWithLink();

        GuestPiiAnonymisationResult result;
        try (HeldDbLock ignored = HeldDbLock.telegramPhoneRetentionLock(
                dataSource, phoneHasher.hash(GUEST_PHONE).hash())) {
            result = anonymisationService.anonymiseDue(Instant.now());
        }

        assertRunStoppedCleanly(bookingId, result, output, "CannotAcquireLockException");
    }

    @Test
    @DisplayName("GuestPiiAnonymisationService: statement_timeout in the claim batch ends the run with one warning")
    void should_stopRunAndWarnOnce_when_claimBatchHitsStatementTimeout(CapturedOutput output) throws Exception {
        // No Telegram link: the retention lock would set a 3 s lock_timeout first and turn the wait into 55P03.
        UUID bookingId = new TelegramLinkTestSupport(jdbcTemplate, passwordEncoder).guestBooking(GUEST_PHONE);

        GuestPiiAnonymisationResult result;
        try (HeldDbLock ignored = HeldDbLock.clientNotesTable(dataSource)) {
            result = anonymisationService.anonymiseDue(Instant.now());
        }

        assertRunStoppedCleanly(bookingId, result, output, "QueryTimeoutException");
    }
}
