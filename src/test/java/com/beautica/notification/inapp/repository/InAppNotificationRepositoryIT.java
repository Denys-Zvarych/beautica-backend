package com.beautica.notification.inapp.repository;

import com.beautica.notification.telegram.account.TelegramAccountFanOut;
import com.beautica.AbstractDataJpaTest;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.auth.Role;
import com.beautica.booking.entity.Appointment;
import com.beautica.booking.entity.Booking;
import com.beautica.booking.enums.BookingStatus;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.MasterType;
import com.beautica.notification.inapp.entity.InAppNotification;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.salon.entity.Salon;
import com.beautica.service.entity.CatalogCategory;
import com.beautica.service.entity.MasterServiceAssignment;
import com.beautica.service.entity.OwnerType;
import com.beautica.service.entity.PriceType;
import com.beautica.service.entity.ServiceDefinition;
import com.beautica.service.entity.ServiceType;
import com.beautica.support.IndexCapabilityProbe;
import com.beautica.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 332 — schema + persistence contract for the in-app notification feed
 * ({@code V181__create_in_app_notification.sql}). Real PostgreSQL via {@link AbstractDataJpaTest}
 * (Testcontainers) — the CHECK constraint, the FK cascades and the partial index are all DB-level
 * and would never fire under {@code ddl-auto=validate} or an in-memory database.
 *
 * <p>Every write in this class goes through {@link InAppNotificationRepository#insertIgnoringDuplicate}
 * or raw JDBC, never {@code repository.save(entity)} — matching the production write path (phase
 * 333 always uses the {@code ON CONFLICT DO NOTHING} insert), and letting the dedup/CHECK tests
 * control every column precisely.
 */
class InAppNotificationRepositoryIT extends AbstractDataJpaTest {

    @Autowired
    private TestEntityManager em;

    @Autowired
    private InAppNotificationRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final AtomicInteger SORT_ORDER_SEQ = new AtomicInteger(340_000);

    private User client;
    private User teammate;
    private Booking booking;
    private Appointment appointment;
    private Salon salon;

    @BeforeEach
    void setUp() {
        client = persistUser("inapp-client-" + UUID.randomUUID() + "@example.com", Role.CLIENT);
        teammate = persistUser("inapp-teammate-" + UUID.randomUUID() + "@example.com", Role.SALON_MASTER);
        User masterUser = persistUser("inapp-master-" + UUID.randomUUID() + "@example.com", Role.INDEPENDENT_MASTER);
        User salonOwner = persistUser("inapp-owner-" + UUID.randomUUID() + "@example.com", Role.SALON_OWNER);

        Master master = Master.builder()
                .user(masterUser)
                .masterType(MasterType.INDEPENDENT_MASTER)
                .avgRating(BigDecimal.ZERO)
                .reviewCount(0)
                .isActive(true)
                .build();
        em.persist(master);

        CatalogCategory category = CatalogCategory.builder()
                .nameUk("Нігті")
                .nameEn("Nails")
                .sortOrder(SORT_ORDER_SEQ.getAndIncrement())
                .build();
        em.persist(category);

        ServiceType serviceType = ServiceType.builder()
                .category(category)
                .nameUk("Манікюр")
                .nameEn("Manicure")
                .slug("type-" + UUID.randomUUID())
                .platformCategoryName("NAIL_SERVICE")
                .build();
        em.persist(serviceType);

        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(master.getId())
                .name("Gel Manicure")
                .category("MANICURE")
                .baseDurationMinutes(60)
                .priceType(PriceType.FIXED)
                .basePrice(new BigDecimal("450.00"))
                .serviceType(serviceType)
                .isActive(true)
                .build();
        em.persist(serviceDefinition);

        MasterServiceAssignment masterService = MasterServiceAssignment.builder()
                .master(master)
                .serviceDefinition(serviceDefinition)
                .isActive(true)
                .build();
        em.persist(masterService);

        salon = Salon.builder()
                .cityId(testCityId())
                .owner(salonOwner)
                .name("Test Salon " + UUID.randomUUID())
                .isActive(true)
                .build();
        em.persist(salon);

        appointment = Appointment.builder()
                .client(client)
                .status(BookingStatus.CONFIRMED)
                .build();
        em.persist(appointment);

        OffsetDateTime startsAt = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime endsAt = OffsetDateTime.of(2026, 6, 1, 11, 0, 0, 0, ZoneOffset.UTC);
        booking = Booking.builder()
                .client(client)
                .master(master)
                .masterService(masterService)
                .salon(null)
                .status(BookingStatus.CONFIRMED)
                .startsAt(startsAt)
                .endsAt(endsAt)
                .priceAtBooking(new BigDecimal("450.00"))
                .durationMinutesAtBooking(60)
                .bufferMinutesAtBooking(0)
                .idempotencyKey("inapp-idem-" + UUID.randomUUID())
                .build();
        em.persist(booking);

        em.flush();
    }

    private User persistUser(String email, Role role) {
        User user = new User(email, "$2a$10$hashedpassword", role, "Anna", "Kovalenko", "+380501111113");
        em.persist(user);
        return user;
    }

    private User persistUser(String email, Role role, UUID salonId) {
        User user = new User(email, "$2a$10$hashedpassword", role, "Anna", "Kovalenko", "+380501111113", salonId);
        em.persist(user);
        return user;
    }

    /**
     * A fresh, self-contained {@link ServiceDefinition} owned by {@code master} — the bulk-insert
     * tests need their OWN master service assignment (a different {@link Master} than
     * {@link #setUp()}'s), so this builds the full category/type/definition chain rather than
     * reusing {@code setUp()}'s locals, which are not fields.
     */
    private ServiceDefinition serviceDefinitionFor(Master master) {
        CatalogCategory category = CatalogCategory.builder()
                .nameUk("Брови")
                .nameEn("Brows")
                .sortOrder(SORT_ORDER_SEQ.getAndIncrement())
                .build();
        em.persist(category);
        ServiceType serviceType = ServiceType.builder()
                .category(category)
                .nameUk("Корекція брів")
                .nameEn("Brow shaping")
                .slug("bulk-type-" + UUID.randomUUID())
                // NAIL_SERVICE (not a brow-specific category) — the same pre-seeded (V75)
                // platform_categories value setUp() already uses; this helper's fixture data does
                // not need to be topically accurate, only FK-valid.
                .platformCategoryName("NAIL_SERVICE")
                .build();
        em.persist(serviceType);
        ServiceDefinition serviceDefinition = ServiceDefinition.builder()
                .ownerType(OwnerType.INDEPENDENT_MASTER)
                .ownerId(master.getId())
                .name("Bulk Test Service")
                .category("BROW")
                .baseDurationMinutes(60)
                .priceType(PriceType.FIXED)
                .basePrice(new BigDecimal("450.00"))
                .serviceType(serviceType)
                .isActive(true)
                .build();
        em.persist(serviceDefinition);
        return serviceDefinition;
    }

    // ── Dedup (idempotency) ─────────────────────────────────────────────────

    @Test
    @DisplayName("in_app_notification_dedup_uq — a second insertIgnoringDuplicate with the same "
            + "(recipient, dedup_key) is a no-op via ON CONFLICT DO NOTHING")
    void should_ignoreDuplicate_when_sameDedupKey() {
        String dedupKey = "BOOKING_CREATED:" + booking.getId();

        int first = insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null, dedupKey);
        int second = insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null, dedupKey);

        assertThat(first).as("first insert creates the row").isEqualTo(1);
        assertThat(second).as("second insert is suppressed by the conflict guard").isEqualTo(0);
        assertThat(countRows()).as("exactly one row exists, not two").isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_dedup_uq is scoped PER RECIPIENT — the same dedup_key for a "
            + "different recipient inserts a second, independent row")
    void should_insertBothRows_when_sameDedupKeyDifferentRecipient() {
        String dedupKey = "BOOKING_CREATED:" + booking.getId();

        int forClient = insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null, dedupKey);
        int forTeammate = insert(teammate.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null, dedupKey);

        assertThat(forClient).isEqualTo(1);
        assertThat(forTeammate).isEqualTo(1);
        assertThat(countRows()).isEqualTo(2);
    }

    // ── CHECK constraint ────────────────────────────────────────────────────

    @Test
    @DisplayName("in_app_notification_type_chk — a raw INSERT with a type outside the 10-value set is rejected by the DB")
    void should_rejectUnknownType_when_rawInsert() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key)
                VALUES (?, ?, 'BOGUS_TYPE', ?, ?)
                """, UUID.randomUUID(), client.getId(), booking.getId(), "BOGUS_TYPE:" + UUID.randomUUID()))
                .isInstanceOf(DataAccessException.class);
    }

    // ── dedup_key shape CHECK (audit-fix cycle 1, finding 5) ───────────────────

    @Test
    @DisplayName("in_app_notification_dedup_key_chk — TYPE:id is accepted (the common-case format)")
    void should_insertDedupKey_when_typeColonIdFormat() {
        int inserted = insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + booking.getId());

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_dedup_key_chk — TYPE:id:epochSeconds is accepted "
            + "(BOOKING_RESCHEDULED's new-start-time suffix)")
    void should_insertDedupKey_when_rescheduleEpochSecondsSuffix() {
        String dedupKey = "BOOKING_RESCHEDULED:" + booking.getId() + ":" + Instant.now().getEpochSecond();

        int inserted = insert(client.getId(), InAppNotificationType.BOOKING_RESCHEDULED, booking.getId(), null, null, null, dedupKey);

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_dedup_key_chk — TYPE:salonId:userId is accepted (INVITE_ACCEPTED's format)")
    void should_insertDedupKey_when_inviteAcceptedSalonAndUserIdFormat() {
        int inserted = repository.insertIgnoringDuplicate(UUID.randomUUID(), teammate.getId(),
                InAppNotificationType.INVITE_ACCEPTED.name(), null, null, salon.getId(), client.getId(),
                "INVITE_ACCEPTED:" + salon.getId() + ":" + client.getId());

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_dedup_key_chk — a raw INSERT with non-id characters (an email) in dedup_key is rejected")
    void should_rejectDedupKeyWithNonIdCharacters_when_rawInsert() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key)
                VALUES (?, ?, 'BOOKING_CREATED', ?, ?)
                """, UUID.randomUUID(), client.getId(), booking.getId(), "client@example.com"))
                .isInstanceOf(DataAccessException.class);
    }

    // ── dedup_key_chk V183 (cheaper split_part/ANY form) — accept/reject language parity ──────
    //
    // Extends the four tests immediately above (not a fork): those already prove the three
    // documented formats and the email-rejection case through the REAL DB constraint, unchanged by
    // V183's rewrite (same table, same constraint NAME, same call paths). The two tests below add
    // the coverage the orchestrator asked for specifically because it moved with V183: every one of
    // the 10 TYPE literals (not just the 2-3 spot-checked above), and the malformed-shape matrix
    // ('@', spaces, '+', non-hex letters, wrong segment counts INCLUDING the "TYPE:uuid:" trailing-
    // colon case the migration's own comment calls out, and an unknown TYPE prefix).

    @ParameterizedTest
    @EnumSource(value = InAppNotificationType.class, mode = EnumSource.Mode.EXCLUDE, names = {
            "CATEGORY_REQUEST_APPROVED", "CATEGORY_REQUEST_REJECTED",
            "SERVICE_TYPE_SUGGESTION_APPROVED", "SERVICE_TYPE_SUGGESTION_REJECTED",
            // phase 415: moderation outcomes carry no booking — covered by their own shape/push tests
            "REPORT_CONTENT_REMOVED", "REPORT_NO_VIOLATION", "REPORT_REVIEWED", "CONTENT_REMOVED",
            "REVIEW_ABOUT_YOU_REMOVED",
            // B516: security notices carry no booking — covered by V246InAppSecurityNoticeTypeMigrationTest
            "SECURITY_PHONE_CHANGED", "SECURITY_EMAIL_CHANGED", "SECURITY_PASSWORD_RESET",
            "SECURITY_IDENTITY_LINKED", "SECURITY_IDENTITY_UNLINKED", "SECURITY_STEP_UP_LOCKOUT", "SECURITY_TELEGRAM_LINKED"})
    @DisplayName("in_app_notification_dedup_key_chk (V183) — every one of the 10 booking-keyed TYPE literals accepts "
            + "the common TYPE:uuid form, not just the 2-3 spot-checked above")
    void should_acceptTypeColonUuid_when_everyEnumType(InAppNotificationType type) {
        // INVITE_ACCEPTED alone needs salon_id OR subject_user_id set — an UNRELATED trigger
        // (in_app_notification_reject_empty_invite_accepted_trg, V181), not dedup_key_chk, which
        // this test is not exercising and must not trip on. Every other type is fine with neither.
        UUID salonId = type == InAppNotificationType.INVITE_ACCEPTED ? salon.getId() : null;

        int inserted = repository.insertIgnoringDuplicate(UUID.randomUUID(), client.getId(), type.name(),
                booking.getId(), null, salonId, null, type.name() + ":" + booking.getId());

        assertThat(inserted).as(type + " must be accepted by the ANY(ARRAY[...]) type-literal set").isEqualTo(1);
    }

    private static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> rejectedDedupKeyShapes() {
        String uuid = UUID.randomUUID().toString();
        String uuid2 = UUID.randomUUID().toString();
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(
                        "email address instead of a uuid", "BOOKING_CREATED:client@example.com"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "space after the colon", "BOOKING_CREATED: " + uuid),
                org.junit.jupiter.params.provider.Arguments.of(
                        "plus sign in the id segment", "BOOKING_CREATED:+" + uuid.substring(1)),
                org.junit.jupiter.params.provider.Arguments.of(
                        "letters outside the hex alphabet (g-z)", "BOOKING_CREATED:zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "unknown TYPE prefix", "TOTALLY_UNKNOWN_TYPE:" + uuid),
                org.junit.jupiter.params.provider.Arguments.of(
                        "lowercase/mismatched TYPE prefix (case-sensitive membership)", "booking_created:" + uuid),
                org.junit.jupiter.params.provider.Arguments.of(
                        "too few segments — TYPE alone, no colon at all", "BOOKING_CREATED"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "too many segments — a 4th, unexpected segment", "BOOKING_CREATED:" + uuid + ":" + uuid2 + ":extra"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "trailing colon with an EMPTY third segment — split_part(...,3) = '' looks "
                                + "identical to \"no third segment\" unless segment COUNT is checked "
                                + "(V183 migration comment's own called-out edge case)",
                        "BOOKING_CREATED:" + uuid + ":"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "second segment too short to be a uuid", "BOOKING_CREATED:" + uuid.substring(0, 8)),
                org.junit.jupiter.params.provider.Arguments.of(
                        "newline embedded inside segment 1 (the TYPE literal) — split_part/ANY must not "
                                + "be tricked by a value that CONTAINS a valid literal plus trailing "
                                + "whitespace-like control characters",
                        "BOOKING_CREATED\n:" + uuid),
                org.junit.jupiter.params.provider.Arguments.of(
                        "empty dedup_key — must not slip through as some degenerate zero-segment case",
                        "")
        );
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("rejectedDedupKeyShapes")
    @DisplayName("in_app_notification_dedup_key_chk (V183) — every shape the OLD regex rejected is "
            + "still rejected by the cheaper split_part/ANY form")
    void should_rejectMalformedDedupKey_when_rawInsert(String description, String dedupKey) {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key)
                VALUES (?, ?, 'BOOKING_CREATED', ?, ?)
                """, UUID.randomUUID(), client.getId(), booking.getId(), dedupKey))
                .as(description + " — dedup_key=" + dedupKey)
                .isInstanceOf(DataAccessException.class);
    }

    // ── Phase 372 (V196) — request-decision types ───────────────────────────────────────────

    private long insertCategoryRequest(String name) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO platform_categories (name, display_name, active, status, requested_by_user_id)
                VALUES (?, 'Тест', false, 'PENDING', ?) RETURNING id
                """, Long.class, name, client.getId());
    }

    private UUID insertSuggestion() {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO service_type_suggestion (id, requested_by_user_id, category_name, suggested_name, status)
                VALUES (?, ?, 'NAIL_ART_V196', 'Гель', 'PENDING')
                """, id, client.getId());
        return id;
    }

    private int rawInsertDecision(String type, Long categoryRequestId, UUID suggestionId, UUID bookingId,
                                  String dedupKey) {
        return jdbcTemplate.update("""
                INSERT INTO in_app_notification
                    (id, recipient_user_id, type, booking_id, category_request_id, service_type_suggestion_id, dedup_key)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), client.getId(), type, bookingId, categoryRequestId, suggestionId, dedupKey);
    }

    @Test
    @DisplayName("V196 — a category-request item with its own FK and the digit dedup key is accepted; a duplicate "
            + "dedup key is a no-op through the repository insert")
    void should_acceptCategoryDecisionAndSuppressDuplicate_when_v196() {
        long categoryId = insertCategoryRequest("V196_CAT_A");
        String key = "CATEGORY_REQUEST_APPROVED:" + categoryId;

        int first = repository.insertRequestDecision("CATEGORY_REQUEST_APPROVED", client.getId(), categoryId, null, key);
        int second = repository.insertRequestDecision("CATEGORY_REQUEST_APPROVED", client.getId(), categoryId, null, key);

        assertThat(first).isEqualTo(1);
        assertThat(second).as("ON CONFLICT DO NOTHING").isZero();
        assertThat(countRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("V196 — insertRequestDecisionWithPush enqueues one id-only INAPP_PUSH row for a token holder, "
            + "none for a token-less requester, and none for a conflict-suppressed duplicate")
    void should_enqueueOnePushRowOnlyForTokenHolder_when_insertRequestDecisionWithPush() {
        long categoryId = insertCategoryRequest("V196_CAT_G");
        String key = "CATEGORY_REQUEST_REJECTED:" + categoryId;

        repository.insertRequestDecisionWithPush("CATEGORY_REQUEST_REJECTED", client.getId(), categoryId, null, key);
        assertThat(countPushRows()).as("token-less requester: feed row yes, push row no").isZero();
        assertThat(countRows()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM in_app_notification");
        giveUserAToken(client.getId(), true);
        int first = repository.insertRequestDecisionWithPush(
                "CATEGORY_REQUEST_REJECTED", client.getId(), categoryId, null, key);
        int duplicate = repository.insertRequestDecisionWithPush(
                "CATEGORY_REQUEST_REJECTED", client.getId(), categoryId, null, key);

        assertThat(first).isEqualTo(1);
        assertThat(duplicate).isZero();
        assertThat(countPushRows()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT payload FROM notification_outbox WHERE event_type = 'INAPP_PUSH'", String.class)).isNull();
    }

    @Test
    @DisplayName("V196 — a suggestion item with its own FK and TYPE:uuid dedup key is accepted")
    void should_acceptSuggestionDecision_when_v196() {
        UUID suggestionId = insertSuggestion();

        int inserted = repository.insertRequestDecision("SERVICE_TYPE_SUGGESTION_REJECTED", client.getId(), null,
                suggestionId, "SERVICE_TYPE_SUGGESTION_REJECTED:" + suggestionId);

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("V196 shape CHECK — a new type WITHOUT its FK is rejected")
    void should_rejectNewType_when_itsFkMissing() {
        long categoryId = insertCategoryRequest("V196_CAT_B");

        assertThatThrownBy(() -> rawInsertDecision("CATEGORY_REQUEST_APPROVED", null, null, null,
                "CATEGORY_REQUEST_APPROVED:" + categoryId)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("SERVICE_TYPE_SUGGESTION_APPROVED", null, null, null,
                "SERVICE_TYPE_SUGGESTION_APPROVED:" + UUID.randomUUID())).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 shape CHECK — a new type with the WRONG FK (or an extra booking_id) is rejected")
    void should_rejectNewType_when_wrongFkOrExtraBooking() {
        long categoryId = insertCategoryRequest("V196_CAT_C");
        UUID suggestionId = insertSuggestion();

        assertThatThrownBy(() -> rawInsertDecision("CATEGORY_REQUEST_REJECTED", null, suggestionId, null,
                "CATEGORY_REQUEST_REJECTED:" + categoryId)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("SERVICE_TYPE_SUGGESTION_REJECTED", categoryId, null, null,
                "SERVICE_TYPE_SUGGESTION_REJECTED:" + suggestionId)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("CATEGORY_REQUEST_APPROVED", categoryId, null, booking.getId(),
                "CATEGORY_REQUEST_APPROVED:" + categoryId)).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 dedup CHECK — the digit key is accepted ONLY for the CATEGORY_REQUEST_* types")
    void should_acceptDigitDedupKey_onlyForCategoryRequestTypes() {
        long categoryId = insertCategoryRequest("V196_CAT_D");

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key)
                VALUES (?, ?, 'BOOKING_CREATED', ?, 'BOOKING_CREATED:12345')
                """, UUID.randomUUID(), client.getId(), booking.getId())).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("CATEGORY_REQUEST_APPROVED", categoryId, null, null,
                "CATEGORY_REQUEST_APPROVED:" + categoryId + "x")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("CATEGORY_REQUEST_APPROVED", categoryId, null, null,
                "CATEGORY_REQUEST_APPROVED:" + categoryId + ":")).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 shape CHECK — a booking type carrying category_request_id is rejected")
    void should_rejectBookingType_when_carryingCategoryRequestId() {
        long categoryId = insertCategoryRequest("V196_CAT_SHAPE");

        assertThatThrownBy(() -> rawInsertDecision("BOOKING_CREATED", categoryId, null, booking.getId(),
                "BOOKING_CREATED:" + UUID.randomUUID())).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("BOOKING_CREATED", null, insertSuggestion(), booking.getId(),
                "BOOKING_CREATED:" + UUID.randomUUID())).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 shape CHECK — INVITE_ACCEPTED carrying a request FK is rejected")
    void should_rejectInviteAccepted_when_carryingRequestFk() {
        long categoryId = insertCategoryRequest("V196_CAT_INVITE");

        assertThatThrownBy(() -> rawInsertDecision("INVITE_ACCEPTED", categoryId, null, null,
                "INVITE_ACCEPTED:" + UUID.randomUUID() + ":" + UUID.randomUUID()))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 dedup CHECK — category types reject a UUID suffix; suggestion types reject a digit suffix")
    void should_rejectDedupKey_when_categoryTypeHasUuidSuffix() {
        long categoryId = insertCategoryRequest("V196_CAT_UUIDKEY");
        UUID suggestionId = insertSuggestion();

        assertThatThrownBy(() -> rawInsertDecision("CATEGORY_REQUEST_APPROVED", categoryId, null, null,
                "CATEGORY_REQUEST_APPROVED:" + UUID.randomUUID())).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("SERVICE_TYPE_SUGGESTION_APPROVED", null, suggestionId, null,
                "SERVICE_TYPE_SUGGESTION_APPROVED:12345")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> rawInsertDecision("SERVICE_TYPE_SUGGESTION_APPROVED", null, suggestionId, null,
                "SERVICE_TYPE_SUGGESTION_APPROVED:" + suggestionId + ":" + suggestionId))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 dedup CHECK — the correct per-type suffix forms are accepted (inverse case)")
    void should_acceptDedupKey_when_suffixMatchesType() {
        long categoryId = insertCategoryRequest("V196_CAT_OKKEY");
        UUID suggestionId = insertSuggestion();

        int cat = rawInsertDecision("CATEGORY_REQUEST_REJECTED", categoryId, null, null,
                "CATEGORY_REQUEST_REJECTED:" + categoryId);
        int sug = rawInsertDecision("SERVICE_TYPE_SUGGESTION_REJECTED", null, suggestionId, null,
                "SERVICE_TYPE_SUGGESTION_REJECTED:" + suggestionId);

        assertThat(cat).isEqualTo(1);
        assertThat(sug).isEqualTo(1);
    }

    @Test
    @DisplayName("V196 — an existing booking type without booking or appointment is STILL rejected")
    void should_stillRejectBookingType_when_noBookingOrAppointment() {
        assertThatThrownBy(() -> rawInsertDecision("BOOKING_CREATED", null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID())).isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("V196 — deleting the request cascades its feed item away (shape CHECK stays satisfiable)")
    void should_cascadeItem_when_requestDeleted() {
        long categoryId = insertCategoryRequest("V196_CAT_E");
        repository.insertRequestDecision("CATEGORY_REQUEST_APPROVED", client.getId(), categoryId, null,
                "CATEGORY_REQUEST_APPROVED:" + categoryId);

        jdbcTemplate.update("DELETE FROM platform_categories WHERE id = ?", categoryId);

        assertThat(countRows()).isZero();
    }

    @Test
    @DisplayName("V196 — decision_reason accepts 300 chars and rejects 301 on both request tables")
    void should_boundDecisionReasonAt300_when_v196() {
        long categoryId = insertCategoryRequest("V196_CAT_F");
        UUID suggestionId = insertSuggestion();

        assertThat(jdbcTemplate.update("UPDATE platform_categories SET decision_reason = ? WHERE id = ?",
                "ж".repeat(300), categoryId)).isEqualTo(1);
        assertThat(jdbcTemplate.update("UPDATE service_type_suggestion SET decision_reason = ? WHERE id = ?",
                "ж".repeat(300), suggestionId)).isEqualTo(1);
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE platform_categories SET decision_reason = ? WHERE id = ?",
                "ж".repeat(301), categoryId)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE service_type_suggestion SET decision_reason = ? WHERE id = ?",
                "ж".repeat(301), suggestionId)).isInstanceOf(DataAccessException.class);
    }

    // ── FK cascades ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("recipient_user_id FK ON DELETE CASCADE — deleting the recipient user deletes their feed rows")
    void should_cascade_when_userDeleted() {
        insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + booking.getId());
        assertThat(countRows()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM bookings WHERE id = ?", booking.getId());
        jdbcTemplate.update("DELETE FROM appointments WHERE id = ?", appointment.getId());
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", client.getId());

        assertThat(countRows())
                .as("the row must be gone once its recipient user is deleted")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("booking_id FK ON DELETE CASCADE — deleting the booking deletes rows pointing at it")
    void should_cascade_when_bookingDeleted() {
        insert(teammate.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + booking.getId());
        assertThat(countRows()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM bookings WHERE id = ?", booking.getId());

        assertThat(countRows())
                .as("the row must be gone once the booking it points at is deleted")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("appointment_id FK ON DELETE CASCADE — deleting the appointment deletes rows pointing at it")
    void should_cascade_when_appointmentDeleted() {
        insert(teammate.getId(), InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT, null, appointment.getId(), null, null,
                "BOOKING_CANCELLED_BY_CLIENT:" + appointment.getId());
        assertThat(countRows()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM bookings WHERE id = ?", booking.getId());
        jdbcTemplate.update("DELETE FROM appointments WHERE id = ?", appointment.getId());

        assertThat(countRows())
                .as("the row must be gone once the appointment it points at is deleted")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("salon_id FK ON DELETE SET NULL — deleting the salon nulls salon_id but keeps the row")
    void should_setSalonIdNull_when_salonDeleted() {
        UUID id = UUID.randomUUID();
        repository.insertIgnoringDuplicate(id, teammate.getId(), InAppNotificationType.INVITE_ACCEPTED.name(),
                null, null, salon.getId(), client.getId(), "INVITE_ACCEPTED:" + salon.getId() + ":" + client.getId());

        jdbcTemplate.update("DELETE FROM salons WHERE id = ?", salon.getId());

        InAppNotification reloaded = em.find(InAppNotification.class, id);
        assertThat(reloaded.getSalonId()).as("ON DELETE SET NULL, not CASCADE — the row survives").isNull();
    }

    @Test
    @DisplayName("subject_user_id FK ON DELETE SET NULL — deleting the subject (teammate) user nulls "
            + "subject_user_id but keeps the recipient's row (audit-fix cycle 1, finding 7: was CASCADE, "
            + "which would have deleted a DIFFERENT user's — the recipient's — feed history)")
    void should_surviveWithNullSubject_when_subjectUserDeleted() {
        UUID id = UUID.randomUUID();
        repository.insertIgnoringDuplicate(id, salon.getOwner().getId(), InAppNotificationType.INVITE_ACCEPTED.name(),
                null, null, salon.getId(), teammate.getId(), "INVITE_ACCEPTED:" + salon.getId() + ":" + teammate.getId());
        assertThat(countRows()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM users WHERE id = ?", teammate.getId());

        assertThat(countRows())
                .as("the recipient's row must survive the subject (teammate) user's deletion")
                .isEqualTo(1);
        InAppNotification reloaded = em.find(InAppNotification.class, id);
        assertThat(reloaded.getSubjectUserId())
                .as("ON DELETE SET NULL, not CASCADE")
                .isNull();
    }

    // ── shape CHECK (audit-fix cycle 1, finding 8) ─────────────────────────────

    @ParameterizedTest
    @EnumSource(value = InAppNotificationType.class, names = {"INVITE_ACCEPTED",
            // B516: security notices carry no booking by design (V246 shape) — see V246InAppSecurityNoticeTypeMigrationTest
            "SECURITY_PHONE_CHANGED", "SECURITY_EMAIL_CHANGED", "SECURITY_PASSWORD_RESET",
            "SECURITY_IDENTITY_LINKED", "SECURITY_IDENTITY_UNLINKED", "SECURITY_STEP_UP_LOCKOUT", "SECURITY_TELEGRAM_LINKED"}, mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("in_app_notification_shape_chk — every booking/review type requires booking_id or "
            + "appointment_id; a raw INSERT with neither set is rejected")
    void should_rejectWithNoBookingOrAppointment_when_rawInsert(InAppNotificationType type) {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, dedup_key)
                VALUES (?, ?, ?, ?)
                """, UUID.randomUUID(), client.getId(), type.name(), type.name() + ":" + UUID.randomUUID()))
                .isInstanceOf(DataAccessException.class);
    }

    @ParameterizedTest
    @EnumSource(value = InAppNotificationType.class, mode = EnumSource.Mode.EXCLUDE, names = {"INVITE_ACCEPTED",
            "CATEGORY_REQUEST_APPROVED", "CATEGORY_REQUEST_REJECTED", "SERVICE_TYPE_SUGGESTION_APPROVED", "SERVICE_TYPE_SUGGESTION_REJECTED",
            // phase 415: moderation outcomes carry no booking — covered by their own shape/push tests
            "REPORT_CONTENT_REMOVED", "REPORT_NO_VIOLATION", "REPORT_REVIEWED", "CONTENT_REMOVED",
            "REVIEW_ABOUT_YOU_REMOVED",
            // B516: security notices carry no booking — covered by V246InAppSecurityNoticeTypeMigrationTest
            "SECURITY_PHONE_CHANGED", "SECURITY_EMAIL_CHANGED", "SECURITY_PASSWORD_RESET",
            "SECURITY_IDENTITY_LINKED", "SECURITY_IDENTITY_UNLINKED", "SECURITY_STEP_UP_LOCKOUT", "SECURITY_TELEGRAM_LINKED"})
    @DisplayName("in_app_notification_shape_chk — booking_id alone satisfies every booking/review type")
    void should_acceptWithBookingIdOnly_when_rawInsert(InAppNotificationType type) {
        int inserted = repository.insertIgnoringDuplicate(UUID.randomUUID(), client.getId(), type.name(),
                booking.getId(), null, null, null, type.name() + ":" + booking.getId());

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_shape_chk — INVITE_ACCEPTED with only salon_id set is accepted "
            + "(exempted: no shape requirement, see the migration's constraint comment)")
    void should_acceptInviteAcceptedWithOnlySalonId_when_rawInsert() {
        int inserted = repository.insertIgnoringDuplicate(UUID.randomUUID(), teammate.getId(),
                InAppNotificationType.INVITE_ACCEPTED.name(), null, null, salon.getId(), null,
                "INVITE_ACCEPTED:" + salon.getId());

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_shape_chk — INVITE_ACCEPTED with only subject_user_id set is accepted "
            + "(exempted: no shape requirement, see the migration's constraint comment)")
    void should_acceptInviteAcceptedWithOnlySubjectUserId_when_rawInsert() {
        int inserted = repository.insertIgnoringDuplicate(UUID.randomUUID(), salon.getOwner().getId(),
                InAppNotificationType.INVITE_ACCEPTED.name(), null, null, null, teammate.getId(),
                "INVITE_ACCEPTED:" + teammate.getId());

        assertThat(inserted).isEqualTo(1);
    }

    @Test
    @DisplayName("in_app_notification_shape_chk — INVITE_ACCEPTED survives BOTH salon_id and subject_user_id "
            + "going null via two independent SET NULL cascades (the exact scenario that ruled out a "
            + "mandatory 'salon_id OR subject_user_id' shape requirement for this type)")
    void should_surviveWithBothNull_when_subjectUserAndSalonBothDeleted() {
        UUID id = UUID.randomUUID();
        repository.insertIgnoringDuplicate(id, salon.getOwner().getId(), InAppNotificationType.INVITE_ACCEPTED.name(),
                null, null, salon.getId(), teammate.getId(),
                "INVITE_ACCEPTED:" + salon.getId() + ":" + teammate.getId());

        jdbcTemplate.update("DELETE FROM users WHERE id = ?", teammate.getId());
        jdbcTemplate.update("DELETE FROM salons WHERE id = ?", salon.getId());

        InAppNotification reloaded = em.find(InAppNotification.class, id);
        assertThat(reloaded)
                .as("neither SET NULL cascade may violate in_app_notification_shape_chk")
                .isNotNull();
        assertThat(reloaded.getSubjectUserId()).isNull();
        assertThat(reloaded.getSalonId()).isNull();
    }

    // ── BEFORE INSERT trigger guard (audit-fix cycle 2, finding 1) ────────────

    @Test
    @DisplayName("in_app_notification_reject_empty_invite_accepted_trg — an INSERT of an INVITE_ACCEPTED "
            + "row with both salon_id and subject_user_id null is rejected by the BEFORE INSERT trigger")
    void should_rejectInviteAcceptedWithNoSalonAndNoSubject_when_insert() {
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, dedup_key)
                VALUES (?, ?, 'INVITE_ACCEPTED', ?)
                """, UUID.randomUUID(), teammate.getId(), "INVITE_ACCEPTED:" + UUID.randomUUID()))
                .isInstanceOf(DataAccessException.class);
    }

    // should_surviveWithBothNull_when_subjectUserAndSalonBothDeleted (above, in the shape-CHECK
    // section) already proves the complementary half of this guard: the trigger is BEFORE INSERT
    // only, so the two independent SET NULL cascades that leave an existing row with both columns
    // null are never re-validated and never abort.

    // ── Unread count ────────────────────────────────────────────────────────

    @Test
    @DisplayName("countByRecipientUserIdAndReadAtIsNull — counts only the recipient's unread rows")
    void should_countOnlyUnread_when_mixedReadState() {
        insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID());
        UUID readId = UUID.randomUUID();
        repository.insertIgnoringDuplicate(readId, client.getId(), InAppNotificationType.BOOKING_CREATED.name(),
                booking.getId(), null, null, null, "BOOKING_CREATED:" + UUID.randomUUID());
        repository.markRead(readId, client.getId(), Instant.now());
        // a different recipient's unread row must not be counted
        insert(teammate.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID());

        long unread = repository.countByRecipientUserIdAndReadAtIsNull(client.getId());

        assertThat(unread).as("one unread + one read for this recipient — only the unread one counts").isEqualTo(1);
    }

    @Test
    @DisplayName("acceptance criterion — EXPLAIN of the unread count uses in_app_notification_unread_idx")
    void should_useUnreadIndex_when_explainingUnreadCountQuery() {
        insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID());

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        String plan = probe.explainWithOnly("in_app_notification_unread_idx",
                "SELECT count(*) FROM in_app_notification WHERE recipient_user_id = '"
                        + client.getId() + "' AND read_at IS NULL");

        assertThat(plan)
                .as("the unread-count query must be able to use the partial unread index:\n" + plan)
                .contains("in_app_notification_unread_idx");
    }

    @Test
    @DisplayName("acceptance criterion (finding 9) — EXPLAIN of the feed page query uses in_app_notification_feed_idx")
    void should_useFeedIndex_when_explainingFeedQuery() {
        insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID());

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        String plan = probe.explainWithOnly("in_app_notification_feed_idx",
                "SELECT * FROM in_app_notification WHERE recipient_user_id = '"
                        + client.getId() + "' ORDER BY created_at DESC, id DESC LIMIT 20");

        assertThat(plan)
                .as("the feed page query (findByRecipientUserIdOrderByCreatedAtDescIdDesc) must be able "
                        + "to use the feed index:\n" + plan)
                .contains("in_app_notification_feed_idx");
    }

    // ── partial FK-support index EXPLAIN probes (audit-fix cycle 2, finding 3) ─────────────────

    @Test
    @DisplayName("acceptance criterion — EXPLAIN of a subject_user_id lookup uses in_app_notification_subject_idx")
    void should_useSubjectIndex_when_explainingSubjectLookupQuery() {
        UUID subjectId = teammate.getId();
        repository.insertIgnoringDuplicate(UUID.randomUUID(), salon.getOwner().getId(),
                InAppNotificationType.INVITE_ACCEPTED.name(), null, null, salon.getId(), subjectId,
                "INVITE_ACCEPTED:" + salon.getId() + ":" + subjectId);

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        String plan = probe.explainWithOnly("in_app_notification_subject_idx",
                "SELECT * FROM in_app_notification WHERE subject_user_id = '" + subjectId + "'");

        assertThat(plan)
                .as("a subject_user_id lookup must be able to use the partial subject index:\n" + plan)
                .contains("in_app_notification_subject_idx");
    }

    @Test
    @DisplayName("acceptance criterion — EXPLAIN of a booking_id lookup uses in_app_notification_booking_idx")
    void should_useBookingIndex_when_explainingBookingLookupQuery() {
        insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID());

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        String plan = probe.explainWithOnly("in_app_notification_booking_idx",
                "SELECT * FROM in_app_notification WHERE booking_id = '" + booking.getId() + "'");

        assertThat(plan)
                .as("a booking_id lookup must be able to use the partial booking index:\n" + plan)
                .contains("in_app_notification_booking_idx");
    }

    @Test
    @DisplayName("acceptance criterion — EXPLAIN of an appointment_id lookup uses in_app_notification_appointment_idx")
    void should_useAppointmentIndex_when_explainingAppointmentLookupQuery() {
        insert(teammate.getId(), InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT, null, appointment.getId(), null, null,
                "BOOKING_CANCELLED_BY_CLIENT:" + UUID.randomUUID());

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        String plan = probe.explainWithOnly("in_app_notification_appointment_idx",
                "SELECT * FROM in_app_notification WHERE appointment_id = '" + appointment.getId() + "'");

        assertThat(plan)
                .as("an appointment_id lookup must be able to use the partial appointment index:\n" + plan)
                .contains("in_app_notification_appointment_idx");
    }

    @Test
    @DisplayName("acceptance criterion — EXPLAIN of a salon_id lookup uses in_app_notification_salon_idx")
    void should_useSalonIndex_when_explainingSalonLookupQuery() {
        repository.insertIgnoringDuplicate(UUID.randomUUID(), teammate.getId(),
                InAppNotificationType.INVITE_ACCEPTED.name(), null, null, salon.getId(), null,
                "INVITE_ACCEPTED:" + salon.getId());

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        String plan = probe.explainWithOnly("in_app_notification_salon_idx",
                "SELECT * FROM in_app_notification WHERE salon_id = '" + salon.getId() + "'");

        assertThat(plan)
                .as("a salon_id lookup must be able to use the partial salon index:\n" + plan)
                .contains("in_app_notification_salon_idx");
    }

    @Test
    @DisplayName("acceptance criterion (phase 335) — EXPLAIN of deleteCreatedBefore's driving "
            + "subquery uses in_app_notification_created_idx")
    void should_useCreatedIndex_when_explainingRetentionSweepQuery() {
        insert(client.getId(), InAppNotificationType.BOOKING_CREATED, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + UUID.randomUUID());

        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "in_app_notification");
        // Mirrors InAppNotificationRepository#deleteCreatedBefore's driving subquery exactly —
        // the DELETE itself cannot be EXPLAINed as a nominated-index probe (explainWithOnly needs
        // a plain SELECT), but the subquery IS the statement whose plan decides whether the
        // retention sweep scans by index or falls back to a full table scan on every run.
        // ORDER BY created_at, id (audit-fix cycle 1, finding 4) — the trailing id tiebreak is a
        // sort key only, not a WHERE predicate, so the single-column created_at index still drives
        // this query; re-asserted here rather than assumed.
        String plan = probe.explainWithOnly("in_app_notification_created_idx",
                "SELECT id FROM in_app_notification WHERE created_at < now() "
                        + "ORDER BY created_at, id LIMIT 1000 FOR UPDATE SKIP LOCKED");

        assertThat(plan)
                .as("the retention sweep's driving subquery must be able to use the created_at index:\n" + plan)
                .contains("in_app_notification_created_idx");
    }

    /**
     * Regression (PR #174 CI, shard 2) — {@code deleteCreatedBefore} must never delete more than
     * {@code limit} rows, whatever plan PostgreSQL picks. The former {@code DELETE ... WHERE id IN
     * (SELECT ... LIMIT :limit FOR UPDATE SKIP LOCKED)} form, under a nested-loop semi-join that
     * re-scans the locking sublink per outer row, skipped the tuples it had already deleted and
     * returned the next ones: {@code LIMIT 5} over 20 eligible rows deleted 12. The planner settings
     * below force exactly that plan shape (it surfaced in CI only through statistics drift); with the
     * {@code MATERIALIZED} CTE the {@code LIMIT} is evaluated once and the count is exact.
     */
    @Test
    @DisplayName("deleteCreatedBefore deletes exactly `limit` rows even when the planner picks a "
            + "re-scanning nested-loop semi-join (no over-delete past LIMIT)")
    void should_deleteExactlyLimitRows_when_plannerForcesRescanningNestedLoop() {
        Instant old = Instant.parse("2020-01-01T00:00:00Z");
        Instant cutoff = Instant.parse("2021-01-01T00:00:00Z");
        for (int i = 0; i < 20; i++) {
            insertWithCreatedAt(client.getId(), old);
        }
        // Transaction-local (the @DataJpaTest transaction): the plan shape that re-scanned the old
        // IN-sublink. Reverts at the test's rollback.
        for (String knob : List.of("enable_hashagg", "enable_hashjoin", "enable_mergejoin",
                "enable_material", "enable_sort", "enable_incremental_sort")) {
            jdbcTemplate.execute("SET LOCAL " + knob + " = off");
        }

        int deleted = repository.deleteCreatedBefore(cutoff, 5);

        assertThat(deleted).as("one batch must delete exactly `limit` rows, never more").isEqualTo(5);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM in_app_notification WHERE created_at < ?", Long.class,
                java.sql.Timestamp.from(cutoff)))
                .as("15 of the 20 eligible rows must remain after one LIMIT-5 batch")
                .isEqualTo(15L);
    }

    // ── type/dedup-regex/enum drift guard (audit-fix cycle 2, finding 2) ───────────────────────

    @Test
    @DisplayName("should_keepTypeCheckDedupRegexAndEnumInSync — the 10 type literals in "
            + "in_app_notification_type_chk, the TYPE literal set embedded in "
            + "in_app_notification_dedup_key_chk's ANY(ARRAY[...]) (V183's cheaper form), and "
            + "InAppNotificationType.values() are hand-kept in sync (migration comment); this makes "
            + "any future drift between the three a red build instead of a silent runtime gap")
    void should_keepTypeCheckDedupRegexAndEnumInSync() {
        String typeChkDef = constraintDef("in_app_notification_type_chk");
        String dedupChkDef = constraintDef("in_app_notification_dedup_key_chk");

        Set<String> typeChkTypes = extractTypeChkLiterals(typeChkDef);
        Set<String> dedupChkTypes = extractDedupChkTypeArray(dedupChkDef);
        Set<String> enumTypes = Arrays.stream(InAppNotificationType.values())
                .map(Enum::name)
                .collect(Collectors.toSet());

        assertThat(enumTypes).as("sanity: the enum itself must not be empty").isNotEmpty();
        assertThat(typeChkTypes)
                .as("in_app_notification_type_chk's literal set must exactly match the enum:\n" + typeChkDef)
                .hasSize(enumTypes.size())
                .isEqualTo(enumTypes);
        assertThat(dedupChkTypes)
                .as("in_app_notification_dedup_key_chk's ANY(ARRAY[...]) type set must exactly match "
                        + "the enum:\n" + dedupChkDef)
                .hasSize(enumTypes.size())
                .isEqualTo(enumTypes);
    }

    /** Every {@code 'LITERAL'::character varying} element of an {@code IN (...)}-style CHECK's {@code ANY(ARRAY[...])}. */
    private static final Pattern TYPE_CHK_LITERAL = Pattern.compile("'([A-Z][A-Z0-9_]*)'::character varying");

    /** Any single-quoted literal chunk, in appearance order. */
    private static final Pattern QUOTED_LITERAL = Pattern.compile("'([^']*)'");

    /**
     * V183's {@code split_part(dedup_key, ':'::text, 1) = ANY (ARRAY['A'::text, 'B'::text, ...])} —
     * the {@code ARRAY[...]} bracket, non-greedily, so a LATER {@code ARRAY}-free literal elsewhere
     * in the same CHECK (the two anchored UUID/digit regexes on segments 2 and 3) is never pulled in.
     */
    private static final Pattern DEDUP_TYPE_ARRAY = Pattern.compile("ARRAY\\[(.*?)]");

    private String constraintDef(String conname) {
        return jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class, conname);
    }

    private static Set<String> extractTypeChkLiterals(String constraintDef) {
        Set<String> result = new HashSet<>();
        Matcher matcher = TYPE_CHK_LITERAL.matcher(constraintDef);
        while (matcher.find()) {
            result.add(matcher.group(1));
        }
        return result;
    }

    /**
     * Pulls every single-quoted literal OUT OF the {@code ARRAY[...]} bracket only (never the
     * standalone {@code ~ '^[0-9a-fA-F]...'} regex literals elsewhere in the same CHECK, which are
     * NOT inside an {@code ARRAY[...]} construct) — so this stays a pure "type literal set" extractor
     * exactly like its V181/regex-based predecessor, just aimed at the new shape.
     */
    private static Set<String> extractDedupChkTypeArray(String constraintDef) {
        Matcher arrayBlock = DEDUP_TYPE_ARRAY.matcher(constraintDef);
        if (!arrayBlock.find()) {
            throw new IllegalStateException(
                    "could not locate the ANY(ARRAY[...]) type-literal block in dedup_key_chk — has "
                            + "its shape changed?\nconstraintDef: " + constraintDef);
        }
        Set<String> result = new HashSet<>();
        Matcher literals = QUOTED_LITERAL.matcher(arrayBlock.group(1));
        while (literals.find()) {
            result.add(literals.group(1));
        }
        return result;
    }

    // ── markRead ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("markRead — only the owning recipient can mark a row read; a foreign recipient id updates 0 rows")
    void should_markReadOnlyOwnRow_when_otherRecipientId() {
        UUID id = UUID.randomUUID();
        repository.insertIgnoringDuplicate(id, client.getId(), InAppNotificationType.BOOKING_CREATED.name(),
                booking.getId(), null, null, null, "BOOKING_CREATED:" + UUID.randomUUID());

        int foreignAttempt = repository.markRead(id, teammate.getId(), Instant.now());
        assertThat(foreignAttempt).as("a different recipient id must never mark someone else's row read").isEqualTo(0);
        assertThat(em.find(InAppNotification.class, id).getReadAt()).isNull();

        int ownAttempt = repository.markRead(id, client.getId(), Instant.now());
        assertThat(ownAttempt).isEqualTo(1);
        assertThat(em.find(InAppNotification.class, id).getReadAt()).isNotNull();
    }

    @Test
    @DisplayName("markRead — a replay against an already-read row updates 0 rows (idempotent by consequence)")
    void should_updateZeroRows_when_alreadyRead() {
        UUID id = UUID.randomUUID();
        repository.insertIgnoringDuplicate(id, client.getId(), InAppNotificationType.BOOKING_CREATED.name(),
                booking.getId(), null, null, null, "BOOKING_CREATED:" + UUID.randomUUID());
        assertThat(repository.markRead(id, client.getId(), Instant.now())).isEqualTo(1);

        int replay = repository.markRead(id, client.getId(), Instant.now());

        assertThat(replay).isEqualTo(0);
    }

    // ── markAllRead ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("markAllRead — marks only rows created at or before the cutoff; a later row stays unread")
    void should_markAllRead_upToCutoffOnly() {
        Instant base = Instant.now().minus(1, ChronoUnit.HOURS);
        UUID beforeCutoff = insertWithCreatedAt(client.getId(), base.minusSeconds(60));
        UUID atCutoff = insertWithCreatedAt(client.getId(), base);
        UUID afterCutoff = insertWithCreatedAt(client.getId(), base.plusSeconds(60));

        int updated = repository.markAllRead(client.getId(), base, Instant.now());

        assertThat(updated).as("only the two rows at or before the cutoff are marked").isEqualTo(2);
        assertThat(em.find(InAppNotification.class, beforeCutoff).getReadAt()).isNotNull();
        assertThat(em.find(InAppNotification.class, atCutoff).getReadAt()).isNotNull();
        assertThat(em.find(InAppNotification.class, afterCutoff).getReadAt())
                .as("a row created AFTER the cutoff must remain unread")
                .isNull();
    }

    @Test
    @DisplayName("markAllRead — never touches another recipient's rows")
    void should_notMarkOtherRecipientRows_when_markAllRead() {
        UUID clientRow = insertWithCreatedAt(client.getId(), Instant.now().minusSeconds(60));
        UUID teammateRow = insertWithCreatedAt(teammate.getId(), Instant.now().minusSeconds(60));

        repository.markAllRead(client.getId(), Instant.now(), Instant.now());

        assertThat(em.find(InAppNotification.class, clientRow).getReadAt()).isNotNull();
        assertThat(em.find(InAppNotification.class, teammateRow).getReadAt())
                .as("markAllRead for the client must not touch the teammate's row")
                .isNull();
    }

    // ── bulk-insert recipient-resolution contract (audit-fix cycle 1, finding 6) ───────────────
    //
    // insertProviderSetBulk / insertClientOnlyBulk had zero tests: everything above exercises
    // insertIgnoringDuplicate (the per-row primitive) or the JPQL read methods, never the two
    // LATERAL/JOIN bulk statements the salon-closure/master-removal/master-self-delete and
    // client-self-delete cascades actually run in production.

    @Test
    @DisplayName("insertProviderSetBulk matches InAppRecipientResolver#providerSet exactly — an "
            + "owner who is ALSO the performing (SALON_OWNER-type) master is deduped to ONE row, an "
            + "inactive admin of the SAME salon is excluded, an active admin of ANOTHER salon is "
            + "excluded, and the actor is excluded")
    void should_matchResolverRecipientSet_when_insertProviderSetBulkRuns() {
        User ownerAsMaster = persistUser("bulk-owner-master-" + UUID.randomUUID() + "@example.com", Role.SALON_OWNER);
        Salon ownSalon = Salon.builder()
                .cityId(testCityId())
                .owner(ownerAsMaster)
                .name("Bulk Provider Salon " + UUID.randomUUID())
                .isActive(true)
                .build();
        em.persist(ownSalon);
        Master ownerMaster = Master.builder()
                .user(ownerAsMaster)
                .salon(ownSalon)
                .masterType(MasterType.SALON_OWNER)
                .avgRating(BigDecimal.ZERO)
                .reviewCount(0)
                .isActive(true)
                .build();
        em.persist(ownerMaster);
        // Flushed here (finding: FK violation) — Hibernate's insert-ordering optimizer batches by
        // entity type and does not guarantee this salon's INSERT precedes a later-persisted user's
        // salon_id FK referencing it once a SECOND Salon (otherSalon, below) enters the same
        // persistence-context flush.
        em.flush();

        User activeAdmin = persistUser(
                "bulk-active-admin-" + UUID.randomUUID() + "@example.com", Role.SALON_ADMIN, ownSalon.getId());
        User inactiveAdmin = persistUser(
                "bulk-inactive-admin-" + UUID.randomUUID() + "@example.com", Role.SALON_ADMIN, ownSalon.getId());
        // Already managed (persistUser returns the em.persist()-ed instance) — dirty-checked on
        // the flush() below, no explicit merge needed.
        inactiveAdmin.setActive(false);

        Salon otherSalon = Salon.builder()
                .cityId(testCityId())
                .owner(persistUser("bulk-other-owner-" + UUID.randomUUID() + "@example.com", Role.SALON_OWNER))
                .name("Other Salon " + UUID.randomUUID())
                .isActive(true)
                .build();
        em.persist(otherSalon);
        em.flush();
        persistUser("bulk-other-admin-" + UUID.randomUUID() + "@example.com", Role.SALON_ADMIN, otherSalon.getId());

        MasterServiceAssignment ownerMasterService = MasterServiceAssignment.builder()
                .master(ownerMaster)
                .serviceDefinition(serviceDefinitionFor(ownerMaster))
                .isActive(true)
                .build();
        em.persist(ownerMasterService);

        OffsetDateTime startsAt = OffsetDateTime.of(2026, 6, 2, 10, 0, 0, 0, ZoneOffset.UTC);
        Booking ownerBooking = Booking.builder()
                .client(client)
                .master(ownerMaster)
                .masterService(ownerMasterService)
                .salon(ownSalon)
                .status(BookingStatus.CONFIRMED)
                .startsAt(startsAt)
                .endsAt(startsAt.plusHours(1))
                .priceAtBooking(new BigDecimal("450.00"))
                .durationMinutesAtBooking(60)
                .bufferMinutesAtBooking(0)
                .idempotencyKey("bulk-provider-idem-" + UUID.randomUUID())
                .build();
        em.persist(ownerBooking);
        em.flush();

        int written = repository.insertProviderSetBulk(
                InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name(),
                List.of(ownerBooking.getId()), activeAdmin.getId());

        assertThat(written)
                .as("owner-as-master (1 deduped row) + active admin = 2, NOT 3 (no owner/master double-row) "
                        + "and NOT the actor (activeAdmin excluded)")
                .isEqualTo(1);
        List<UUID> recipients = jdbcTemplate.queryForList(
                "SELECT recipient_user_id FROM in_app_notification WHERE booking_id = ?", UUID.class,
                ownerBooking.getId());
        assertThat(recipients)
                .as("owner-as-master deduped to ONE row; inactive admin, other-salon admin and the "
                        + "actor (activeAdmin) all excluded")
                .containsExactly(ownerAsMaster.getId());
    }

    @Test
    @DisplayName("insertClientOnlyBulk excludes guest (LINK) and walk-in (STAFF) bookings — their "
            + "client_id is NULL, so they contribute no row, while a normal client-owned booking in "
            + "the SAME batch does")
    void should_excludeGuestAndWalkInClientsBulkRuns_when_insertClientOnlyBulkRuns() {
        OffsetDateTime guestStart = OffsetDateTime.of(2026, 6, 3, 9, 0, 0, 0, ZoneOffset.UTC);
        Booking guestBooking = Booking.guestBooking(
                booking.getMaster(), booking.getMasterService(), booking.getSalon(),
                guestStart, guestStart.plusHours(1),
                new BigDecimal("450.00"), null, 60, 0,
                "Оксана", "Гончар", "+380501234560", null);
        em.persist(guestBooking);

        OffsetDateTime walkInStart = OffsetDateTime.of(2026, 6, 3, 11, 0, 0, 0, ZoneOffset.UTC);
        Booking walkInBooking = Booking.staffBooking(
                booking.getMaster(), booking.getMasterService(), booking.getSalon(),
                walkInStart, walkInStart.plusHours(1),
                new BigDecimal("450.00"), null, 60, 0,
                "Ірина", "Бондар", "+380509876544", teammate.getId());
        em.persist(walkInBooking);
        em.flush();

        int written = repository.insertClientOnlyBulk(
                InAppNotificationType.BOOKING_CANCELLED_MASTER_REMOVED.name(),
                List.of(booking.getId(), guestBooking.getId(), walkInBooking.getId()), null);

        assertThat(written)
                .as("only the registered-client booking contributes a row — the guest and walk-in "
                        + "bookings have client_id = NULL and are silently excluded, never a row with a "
                        + "null recipient_user_id")
                .isEqualTo(1);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT booking_id, recipient_user_id FROM in_app_notification");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("booking_id")).isEqualTo(booking.getId());
        assertThat(rows.get(0).get("recipient_user_id")).isEqualTo(client.getId());
    }

    @Test
    @DisplayName("Phase 336 audit-fix: the service chunks a bulk id list so 40,000 ids (over the JDBC "
            + "32,767 bind-parameter ceiling an unchunked IN (:ids) would hit) still succeed against real "
            + "Postgres, while a real booking inside the list still gets its row")
    void should_succeedBeyondJdbcParameterLimit_when_serviceChunksBulkIds() {
        InAppNotificationService service = new InAppNotificationService(repository, null, null, false, TelegramAccountFanOut.off());
        List<UUID> ids = new java.util.ArrayList<>(
                java.util.stream.Stream.generate(UUID::randomUUID).limit(40_000).toList());
        ids.add(25_000, booking.getId());

        service.notifyClientOnlyBulk(InAppNotificationType.BOOKING_CANCELLED_MASTER_REMOVED, ids, null);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT booking_id, recipient_user_id FROM in_app_notification");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("booking_id")).isEqualTo(booking.getId());
    }

    // ── users(salon_id) WHERE role='SALON_ADMIN' AND is_active index (audit-fix cycle 1, finding 4) ──

    @Test
    @DisplayName("acceptance criterion (finding 4) — EXPLAIN of the admin-fan-out predicate uses "
            + "idx_users_salon_admin_active (V182)")
    void should_useSalonAdminActiveIndex_when_explainingAdminFanOutQuery() {
        // setUp() already persists no SALON_ADMIN row; this test only needs the index to be a legal,
        // capability-proven candidate for the shape both InAppRecipientResolver's JPQL and
        // insertProviderSetBulk's LATERAL subquery render — the probe drops every OTHER droppable
        // index on `users` so the plan's choice is structural, never cost-based (see
        // IndexCapabilityProbe's own javadoc).
        IndexCapabilityProbe probe = new IndexCapabilityProbe(jdbcTemplate, "users");
        String plan = probe.explainWithOnly("idx_users_salon_admin_active",
                "SELECT id FROM users WHERE salon_id = '" + salon.getId()
                        + "' AND role = 'SALON_ADMIN' AND is_active = true");

        assertThat(plan)
                .as("InAppRecipientResolver#addOwnerAndAdmins / insertProviderSetBulk's admin leg must "
                        + "be able to use the partial salon-admin-active index:\n" + plan)
                .contains("idx_users_salon_admin_active");
    }

    // ── dedup_key CHECK per-row cost (audit-fix cycle 1, finding 5) ────────────────────────────

    /**
     * V181's {@code in_app_notification_dedup_key_chk} is a deliberate PII guard (§A) and, per
     * migration-immutability rule §O-9, cannot be altered now that it is committed — so this test
     * measures its real MARGINAL per-row cost, isolated from the rest of the bulk INSERT statement
     * (6 indexes, 2 other CHECKs, 2 FKs), rather than proposing a change to it.
     *
     * <p><b>Method.</b> The naive "just time one 2,000-row insertForRecipients call" measures the
     * WHOLE statement, not the CHECK: a first pass at this test did exactly that and measured
     * ~0.136 ms/row — over the finding's ~0.05 ms/row budget, but that number is dominated by index
     * maintenance and FK validation, not the regex. So this version measures the DELTA between two
     * 2,000-row inserts of the SAME shape, ONE with the CHECK present (the committed, real schema)
     * and ONE with it temporarily dropped inside a transaction that always ends in {@code ROLLBACK}
     * — the exact {@code DROP}-then-{@code ROLLBACK} technique {@link IndexCapabilityProbe} already
     * uses for index capability, applied here to a CHECK constraint instead. Everything else (the 6
     * indexes, the other 2 CHECKs, both FKs) is IDENTICAL in both passes, so it cancels out of the
     * delta — what remains is the CHECK's own marginal cost.
     *
     * <p><b>V181 baseline (2026-09-28, local Testcontainers PG 16, 2,000 rows per pass, single
     * run): 240.165 ms with the CHECK present, 69.100 ms without it &rarr; ~0.0855 ms/row marginal
     * cost.</b> ABOVE finding 5's ~0.05 ms/row "negligible" bar — reported per the finding's own
     * instruction, not applied in that cycle (V181 was still the committed schema).
     *
     * <p><b>V183 follow-up (orchestrator-directed, same day) — the cheaper CHECK APPLIED via a fresh
     * migration, never editing V181 itself (§O-9).</b> {@code V183__cheaper_in_app_notification_dedup_key_chk.sql}
     * {@code DROP}s and re-{@code ADD}s {@code in_app_notification_dedup_key_chk} under its ORIGINAL
     * name with a {@code split_part}/array-membership form instead of the single ~10-way regex
     * alternation:
     * <pre>{@code
     * CHECK (
     *     split_part(dedup_key, ':', 1) = ANY (ARRAY[
     *         'BOOKING_CREATED','BOOKING_CANCELLED_BY_CLIENT','BOOKING_DECLINED',
     *         'BOOKING_NOT_COMPLETED','BOOKING_RESCHEDULED','REVIEW_REQUESTED',
     *         'BOOKING_CANCELLED_SALON_CLOSED','BOOKING_CANCELLED_MASTER_REMOVED',
     *         'REVIEW_RECEIVED','INVITE_ACCEPTED'])
     *     AND split_part(dedup_key, ':', 2) ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
     *     AND CASE array_length(string_to_array(dedup_key, ':'), 1)
     *             WHEN 2 THEN true
     *             WHEN 3 THEN split_part(dedup_key, ':', 3) ~ '^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|[0-9]{1,10})$'
     *             ELSE false
     *         END
     * )
     * }</pre>
     * {@code array_length(string_to_array(...))}, not a {@code split_part(...,3) = ''} shortcut — see
     * the migration's own comment for why that shortcut would have silently ACCEPTED a
     * {@code "TYPE:uuid:"} trailing-colon key the OLD regex rejected (a behavioural regression, not
     * just a performance one). Language EQUIVALENCE (every documented format still accepted, every
     * previously-rejected shape — {@code '@'}, spaces, {@code '+'}, non-hex letters, wrong segment
     * counts INCLUDING that trailing-colon case, an unknown TYPE — still rejected) is proven by
     * {@link #should_acceptTypeColonUuid_when_everyEnumType} and
     * {@link #should_rejectMalformedDedupKey_when_rawInsert}, immediately below.
     *
     * <p><b>Re-measured after V183 (2026-09-28, same method, 3 runs): 0.0537, 0.0694, 0.0588 ms/row
     * — average ~0.060 ms/row</b>, down from the V181 baseline's ~0.0855 ms/row (a ~30% reduction).
     * Still hovering just above the ~0.05 ms/row bar — single-run JDBC/Postgres timing noise on this
     * VM spans a wider band than the remaining gap (the three runs alone vary by ±30% around their
     * own mean), so a fourth run landing at or under 0.05 would not mean a REAL further improvement
     * either. A CHECK constraint's floor is bounded by how many string operations Postgres must run
     * per row regardless of engine (here: one {@code split_part} + one anchored regex unconditionally,
     * plus a conditional {@code string_to_array}/{@code split_part}/regex trio) — getting materially
     * under ~0.05 ms/row reliably would need moving this validation OFF the per-row CHECK path
     * entirely (e.g. an application-layer guard before the INSERT, trusted because this table is
     * never written any other way), which is a design change beyond "swap the CHECK expression" and
     * is left unrequested rather than applied speculatively.
     *
     * <p>The assertion below is deliberately set to a generous, CI-jitter-tolerant ceiling (well over
     * the measured ~0.06 ms/row average) so ordinary noise cannot flip this red — it still catches a
     * genuine order-of-magnitude regression (e.g. a future dedup_key shape that makes a regex branch
     * backtrack pathologically).
     */
    @Test
    @DisplayName("in_app_notification_dedup_key_chk's MARGINAL per-row cost (isolated from indexes/"
            + "FKs/other CHECKs via a DROP-then-ROLLBACK differential) — V183's cheaper form measured "
            + "~0.06 ms/row, down from V181's ~0.0855 ms/row, over 2,000 rows (audit-fix cycle 1)")
    void should_measureNegligiblePerRowCost_when_insertingTwoThousandRowsThroughDedupKeyCheck() {
        List<UUID> recipientIds = new java.util.ArrayList<>(2000);
        for (int i = 0; i < 2000; i++) {
            recipientIds.add(persistUser(
                    "chk-perf-" + i + "-" + UUID.randomUUID() + "@example.com", Role.CLIENT).getId());
        }
        em.flush();
        String recipientIdList = recipientIds.stream()
                .map(id -> "'" + id + "'::uuid")
                .collect(Collectors.joining(","));

        long startWith = System.nanoTime();
        int written = repository.insertForRecipients(
                InAppNotificationType.BOOKING_CREATED.name(), recipientIds, booking.getId(), null, null, null,
                "BOOKING_CREATED:" + booking.getId());
        long elapsedWithCheckNanos = System.nanoTime() - startWith;
        assertThat(written).isEqualTo(2000);

        long elapsedWithoutCheckNanos = jdbcTemplate.execute(
                (org.springframework.jdbc.core.ConnectionCallback<Long>) connection -> {
                    boolean autoCommit = connection.getAutoCommit();
                    connection.setAutoCommit(false);
                    try (java.sql.Statement statement = connection.createStatement()) {
                        statement.execute("SET LOCAL lock_timeout = '5s'");
                        statement.execute(
                                "ALTER TABLE in_app_notification DROP CONSTRAINT in_app_notification_dedup_key_chk");
                        long start = System.nanoTime();
                        statement.execute("""
                                INSERT INTO in_app_notification
                                    (id, recipient_user_id, type, booking_id, dedup_key)
                                SELECT gen_random_uuid(), u.id, 'BOOKING_CREATED', '%s'::uuid,
                                       'BOOKING_CREATED:%s:' || u.id
                                  FROM users u
                                 WHERE u.id IN (%s)
                                """.formatted(booking.getId(), booking.getId(), recipientIdList));
                        return System.nanoTime() - start;
                    } finally {
                        connection.rollback();
                        connection.setAutoCommit(autoCommit);
                    }
                });

        double deltaPerRowMs =
                ((elapsedWithCheckNanos - elapsedWithoutCheckNanos) / 1_000_000.0) / 2000.0;
        // V183 measured average ~0.060 ms/row over 3 runs (down from V181's ~0.0855 ms/row) — see
        // this test's own javadoc for the full 3-run spread and why the ceiling here is generous
        // rather than tight against that average: single-run timing noise on this VM is comparable
        // in size to the remaining gap to the ~0.05 ms/row bar.
        assertThat(deltaPerRowMs)
                .as("in_app_notification_dedup_key_chk's OWN marginal cost (with-check %.3fms minus "
                        + "without-check %.3fms, over 2,000 rows) — measured %.5f ms/row. V183's "
                        + "measured average is ~0.060 ms/row (down from V181's ~0.0855 ms/row), already "
                        + "reported in this test's javadoc. A rise PAST this generous ceiling means a "
                        + "NEW, larger regression on top of that already-reported cost — re-measure and "
                        + "update both this javadoc and the phase-333 doc",
                        elapsedWithCheckNanos / 1_000_000.0, elapsedWithoutCheckNanos / 1_000_000.0,
                        deltaPerRowMs)
                .isLessThan(0.3);
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private int insert(UUID recipientUserId, InAppNotificationType type, UUID bookingId, UUID appointmentId,
                        UUID salonId, UUID subjectUserId, String dedupKey) {
        return repository.insertIgnoringDuplicate(UUID.randomUUID(), recipientUserId, type.name(),
                bookingId, appointmentId, salonId, subjectUserId, dedupKey);
    }

    /**
     * The total row count, via raw SQL — {@link InAppNotificationRepository} no longer extends
     * {@code JpaRepository} (audit-fix cycle 1, finding 6), so an unscoped {@code count()} is not
     * available on it any more.
     */
    private long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM in_app_notification", Long.class);
        return count == null ? 0 : count;
    }

    // ── Phase 339 — push twins: one INAPP_PUSH outbox row per INSERTED feed row, atomically ──────

    private long countPushRows() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_outbox WHERE event_type = 'INAPP_PUSH'", Long.class);
        return count == null ? 0 : count;
    }

    /** Gives every existing user one active device token — the push twins only enqueue for those. */
    private void giveEveryUserAToken() {
        jdbcTemplate.update("INSERT INTO device_tokens (user_id, token, platform) "
                + "SELECT id, 'it-token-' || id, 'ANDROID' FROM users");
    }

    private void giveUserAToken(UUID userId, boolean active) {
        jdbcTemplate.update("INSERT INTO device_tokens (user_id, token, platform, is_active) "
                + "VALUES (?, ?, 'ANDROID', ?)", userId, "it-token-" + userId, active);
    }

    @ParameterizedTest
    @EnumSource(value = InAppNotificationType.class, mode = EnumSource.Mode.EXCLUDE, names = {
            "CATEGORY_REQUEST_APPROVED", "CATEGORY_REQUEST_REJECTED", "SERVICE_TYPE_SUGGESTION_APPROVED", "SERVICE_TYPE_SUGGESTION_REJECTED",
            // phase 415: moderation outcomes carry no booking — covered by their own shape/push tests
            "REPORT_CONTENT_REMOVED", "REPORT_NO_VIOLATION", "REPORT_REVIEWED", "CONTENT_REMOVED",
            "REVIEW_ABOUT_YOU_REMOVED",
            // B516: security notices carry no booking — covered by V246InAppSecurityNoticeTypeMigrationTest
            "SECURITY_PHONE_CHANGED", "SECURITY_EMAIL_CHANGED", "SECURITY_PASSWORD_RESET",
            "SECURITY_IDENTITY_LINKED", "SECURITY_IDENTITY_UNLINKED", "SECURITY_STEP_UP_LOCKOUT", "SECURITY_TELEGRAM_LINKED"})
    @DisplayName("insertForRecipientsWithFanOut writes exactly one INAPP_PUSH row per feed row, for every "
            + "type — aggregate_id is the feed row id, status PENDING, NO payload (ids only)")
    void should_writeOnePushRowPerFeedRow_when_insertForRecipientsWithFanOut(InAppNotificationType type) {
        giveEveryUserAToken();
        // V181's trigger requires salon_id + subject_user_id together on an INVITE_ACCEPTED insert.
        UUID subject = type == InAppNotificationType.INVITE_ACCEPTED ? UUID.fromString(
                jdbcTemplate.queryForObject("SELECT id FROM users LIMIT 1", String.class)) : null;
        int written = repository.insertForRecipientsWithFanOut(
                type.name(), List.of(client.getId(), teammate.getId()), booking.getId(), null, salon.getId(),
                subject, type.name() + ":" + booking.getId(), true, false);

        assertThat(written).isEqualTo(2);
        assertThat(countRows()).isEqualTo(2);
        assertThat(countPushRows()).isEqualTo(2);
        List<Map<String, Object>> push = jdbcTemplate.queryForList(
                "SELECT aggregate_id, status, attempts, payload FROM notification_outbox "
                        + "WHERE event_type = 'INAPP_PUSH'");
        List<UUID> feedIds = jdbcTemplate.queryForList("SELECT id FROM in_app_notification", UUID.class);
        assertThat(push).extracting(r -> r.get("aggregate_id")).containsExactlyInAnyOrderElementsOf(feedIds);
        assertThat(push).allSatisfy(r -> {
            assertThat(r.get("status")).isEqualTo("PENDING");
            assertThat(((Number) r.get("attempts")).intValue()).isZero();
            assertThat(r.get("payload")).as("ids only — nothing rendered or personal in the outbox").isNull();
        });
    }

    @ParameterizedTest
    @EnumSource(value = InAppNotificationType.class, names = {
            "REPORT_CONTENT_REMOVED", "REPORT_NO_VIOLATION", "REPORT_REVIEWED", "CONTENT_REMOVED",
            "REVIEW_ABOUT_YOU_REMOVED"})
    @DisplayName("phase 415: insertModerationOutcomesWithPush writes one feed row + one INAPP_PUSH row per recipient "
            + "with key '<TYPE>:<batch>'; a replay writes nothing")
    void should_writeOnePushRowPerFeedRow_when_insertModerationOutcomesWithPush(InAppNotificationType type) {
        giveEveryUserAToken();
        UUID batch = UUID.randomUUID();
        UUID[] ids = {client.getId(), teammate.getId()};
        String[] types = {type.name(), type.name()};

        int written = repository.insertModerationOutcomesWithPush(ids, types, "REVIEW", batch);
        int replay = repository.insertModerationOutcomesWithPush(ids, types, "REVIEW", batch);

        assertThat(written).isEqualTo(2);
        assertThat(replay).isZero();
        assertThat(countRows()).isEqualTo(2);
        assertThat(countPushRows()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList("SELECT dedup_key FROM in_app_notification", String.class))
                .containsOnly(type.name() + ":" + batch);
        assertThat(jdbcTemplate.queryForList("SELECT moderated_target_type FROM in_app_notification", String.class))
                .containsOnly("REVIEW");
    }

    @Test
    @DisplayName("phase 415 audit-fix PERF 5: ONE insertModerationOutcomes call writes mixed types, incl. two rows for "
            + "one recipient with two roles (reporter + subject), each with its own '<TYPE>:<batch>' key")
    void should_writeMixedTypesInOneStatement_when_insertModerationOutcomes() {
        UUID batch = UUID.randomUUID();

        int written = repository.insertModerationOutcomes(
                new UUID[] {client.getId(), client.getId(), teammate.getId()},
                new String[] {"REPORT_CONTENT_REMOVED", "REVIEW_ABOUT_YOU_REMOVED", "CONTENT_REMOVED"},
                "CLIENT_REVIEW", batch);

        assertThat(written).isEqualTo(3);
        assertThat(jdbcTemplate.queryForList(
                "SELECT recipient_user_id || '|' || type || '|' || dedup_key FROM in_app_notification", String.class))
                .containsExactlyInAnyOrder(
                        client.getId() + "|REPORT_CONTENT_REMOVED|REPORT_CONTENT_REMOVED:" + batch,
                        client.getId() + "|REVIEW_ABOUT_YOU_REMOVED|REVIEW_ABOUT_YOU_REMOVED:" + batch,
                        teammate.getId() + "|CONTENT_REMOVED|CONTENT_REMOVED:" + batch);
    }

    @Test
    @DisplayName("phase 415: insertModerationOutcomes skips a deactivated recipient")
    void should_skipInactiveRecipient_when_insertModerationOutcomes() {
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", teammate.getId());

        int written = repository.insertModerationOutcomes(new UUID[] {client.getId(), teammate.getId()},
                new String[] {"REPORT_REVIEWED", "REPORT_REVIEWED"}, "SALON_PROFILE", UUID.randomUUID());

        assertThat(written).isEqualTo(1);
        assertThat(jdbcTemplate.queryForList("SELECT recipient_user_id FROM in_app_notification", UUID.class))
                .containsExactly(client.getId());
    }

    @Test
    @DisplayName("B522 audit-fix cycle 2: insertEventRowsBulk still writes for a deactivated recipient — per-event "
            + "parity with insertForRecipients (NTF-40 mass decline); the reminder filters in its own target read")
    void should_writeForInactiveRecipient_when_insertEventRowsBulk() {
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", teammate.getId());

        int written = repository.insertEventRowsBulk("BOOKING_REMINDER",
                new UUID[] {client.getId(), teammate.getId()}, new UUID[] {booking.getId(), booking.getId()},
                new UUID[] {null, null}, new UUID[] {salon.getId(), salon.getId()},
                new String[] {"BOOKING_REMINDER:" + booking.getId() + ":1", "BOOKING_REMINDER:" + booking.getId() + ":2"});

        assertThat(written).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList("SELECT recipient_user_id FROM in_app_notification", UUID.class))
                .containsExactlyInAnyOrder(client.getId(), teammate.getId());
    }

    @Test
    @DisplayName("B522 audit-fix cycle 2: insertEventRowsBulkWithFanOut still writes for a deactivated recipient — "
            + "feed row and push, per-event parity with insertForRecipientsWithFanOut")
    void should_writeForInactiveRecipient_when_insertEventRowsBulkWithFanOut() {
        giveEveryUserAToken();
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", teammate.getId());

        repository.insertEventRowsBulkWithFanOut("BOOKING_REMINDER",
                new UUID[] {client.getId(), teammate.getId()}, new UUID[] {booking.getId(), booking.getId()},
                new UUID[] {null, null}, new UUID[] {salon.getId(), salon.getId()},
                new String[] {"BOOKING_REMINDER:" + booking.getId() + ":1", "BOOKING_REMINDER:" + booking.getId() + ":2"}, true, false);

        assertThat(jdbcTemplate.queryForList("SELECT recipient_user_id FROM in_app_notification", UUID.class))
                .containsExactlyInAnyOrder(client.getId(), teammate.getId());
        assertThat(countPushRows()).isEqualTo(2);
    }

    @Test
    @DisplayName("a duplicate write (same dedup key) writes ZERO feed rows and ZERO outbox rows")
    void should_writeNoPushRow_when_dedupSuppressesFeedRow() {
        giveEveryUserAToken();
        String dedup = "BOOKING_CREATED:" + booking.getId();
        repository.insertForRecipientsWithFanOut("BOOKING_CREATED", List.of(client.getId()), booking.getId(),
                null, salon.getId(), null, dedup, true, false);

        int second = repository.insertForRecipientsWithFanOut("BOOKING_CREATED", List.of(client.getId()),
                booking.getId(), null, salon.getId(), null, dedup, true, false);

        assertThat(second).isZero();
        assertThat(countRows()).isEqualTo(1);
        assertThat(countPushRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("a partially-duplicate write enqueues a push ONLY for the newly inserted recipient")
    void should_pushOnlyNewRecipient_when_oneOfTwoRecipientsAlreadyHasRow() {
        giveEveryUserAToken();
        String dedup = "BOOKING_CREATED:" + booking.getId();
        repository.insertForRecipientsWithFanOut("BOOKING_CREATED", List.of(client.getId()), booking.getId(),
                null, salon.getId(), null, dedup, true, false);

        int written = repository.insertForRecipientsWithFanOut("BOOKING_CREATED",
                List.of(client.getId(), teammate.getId()), booking.getId(), null, salon.getId(), null, dedup, true, false);

        assertThat(written).isEqualTo(1);
        assertThat(countRows()).isEqualTo(2);
        assertThat(countPushRows()).isEqualTo(2);
    }

    @Test
    @DisplayName("insertClientOnlyBulkWithFanOut: one push per inserted client row; a re-run adds none")
    void should_writeOnePushRow_when_insertClientOnlyBulkWithFanOut() {
        giveEveryUserAToken();
        String type = InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED.name();

        int first = repository.insertClientOnlyBulkWithFanOut(type, List.of(booking.getId()), null, true, false);
        int rerun = repository.insertClientOnlyBulkWithFanOut(type, List.of(booking.getId()), null, true, false);

        assertThat(first).isEqualTo(1);
        assertThat(rerun).isZero();
        assertThat(countRows()).isEqualTo(1);
        assertThat(countPushRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("insertProviderSetBulkWithFanOut: one push per inserted provider row; a re-run adds none")
    void should_writeOnePushRowPerProvider_when_insertProviderSetBulkWithFanOut() {
        giveEveryUserAToken();
        String type = InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name();

        int first = repository.insertProviderSetBulkWithFanOut(
                type, List.of(booking.getId()), client.getId(), true, false);
        int rerun = repository.insertProviderSetBulkWithFanOut(
                type, List.of(booking.getId()), client.getId(), true, false);

        assertThat(first).isPositive();
        assertThat(rerun).isZero();
        assertThat(countPushRows()).isEqualTo(countRows());
    }

    @Test
    @DisplayName("token-less recipient: the feed row is written but NO outbox row; a recipient with an "
            + "active token gets exactly one")
    void should_enqueuePushOnlyForRecipientWithActiveToken_when_insertForRecipientsWithFanOut() {
        giveUserAToken(teammate.getId(), true);

        int written = repository.insertForRecipientsWithFanOut("BOOKING_CREATED",
                List.of(client.getId(), teammate.getId()), booking.getId(), null, salon.getId(), null,
                "BOOKING_CREATED:" + booking.getId(), true, false);

        assertThat(written).as("push rows enqueued").isEqualTo(1);
        assertThat(countRows()).as("feed rows are still written for both").isEqualTo(2);
        assertThat(countPushRows()).isEqualTo(1);
        UUID pushed = jdbcTemplate.queryForObject(
                "SELECT n.recipient_user_id FROM notification_outbox o "
                        + "JOIN in_app_notification n ON n.id = o.aggregate_id WHERE o.event_type = 'INAPP_PUSH'",
                UUID.class);
        assertThat(pushed).isEqualTo(teammate.getId());
    }

    @Test
    @DisplayName("an INACTIVE device token does not count: no outbox row")
    void should_enqueueNoPush_when_onlyInactiveTokenExists() {
        giveUserAToken(client.getId(), false);

        repository.insertForRecipientsWithFanOut("BOOKING_CREATED", List.of(client.getId()), booking.getId(),
                null, salon.getId(), null, "BOOKING_CREATED:" + booking.getId(), true, false);

        assertThat(countRows()).isEqualTo(1);
        assertThat(countPushRows()).isZero();
    }

    @Test
    @DisplayName("client-only and provider-set twins also skip token-less recipients")
    void should_enqueueNoPush_when_bulkTwinsHaveNoTokens() {
        repository.insertClientOnlyBulkWithFanOut(
                InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED.name(), List.of(booking.getId()), null, true, false);
        repository.insertProviderSetBulkWithFanOut(
                InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name(), List.of(booking.getId()), client.getId(),
                true, false);

        assertThat(countRows()).isPositive();
        assertThat(countPushRows()).isZero();
    }

    @Test
    @DisplayName("the plain (non-push) twins never touch the outbox — prod stays dark with zero churn")
    void should_writeNoPushRow_when_plainInsertUsed() {
        repository.insertForRecipients("BOOKING_CREATED", List.of(client.getId()), booking.getId(), null,
                salon.getId(), null, "BOOKING_CREATED:" + booking.getId());
        repository.insertClientOnlyBulk(InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED.name(),
                List.of(booking.getId()), null);

        assertThat(countRows()).isEqualTo(2);
        assertThat(countPushRows()).isZero();
    }

    @Test
    @DisplayName("the service gate: pushEnabled=true writes INAPP_PUSH rows, false writes none")
    void should_gateOnFlag_when_serviceWritesBulk() {
        giveEveryUserAToken();
        new InAppNotificationService(repository, null, null, false, TelegramAccountFanOut.off())
                .notifyClientOnlyBulk(InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED,
                        List.of(booking.getId()), null);
        assertThat(countPushRows()).isZero();
        jdbcTemplate.update("DELETE FROM in_app_notification");

        new InAppNotificationService(repository, null, null, true, TelegramAccountFanOut.off())
                .notifyClientOnlyBulk(InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED,
                        List.of(booking.getId()), null);

        assertThat(countPushRows()).isEqualTo(1);
    }

    private void giveAccountLink(UUID userId, long chatId, String status) {
        jdbcTemplate.update("INSERT INTO telegram_account_links "
                + "(user_id, phone_hash, chat_id, status, linked_at, status_changed_at) "
                + "VALUES (?, decode(repeat('ab', 32), 'hex'), ?, ?, NOW(), NOW())", userId, chatId, status);
    }

    private List<UUID> telegramRecipients() {
        return jdbcTemplate.queryForList(
                "SELECT n.recipient_user_id FROM notification_outbox o "
                        + "JOIN in_app_notification n ON n.id = o.aggregate_id "
                        + "WHERE o.event_type = 'INAPP_TELEGRAM'", UUID.class);
    }

    private UUID performingMasterUserId() {
        return jdbcTemplate.queryForObject("SELECT m.user_id FROM masters m JOIN bookings b ON b.master_id = m.id "
                + "WHERE b.id = ?", UUID.class, booking.getId());
    }

    @ParameterizedTest(name = "push {0}, telegram {1}")
    @org.junit.jupiter.params.provider.CsvSource({"false, false", "false, true", "true, false", "true, true"})
    @DisplayName("phase 772 — provider set: each flag writes only its own outbox rows; no device needed for Telegram")
    void should_writeOutboxRowsByFlag_when_providerSetFansOut(boolean push, boolean telegram) {
        UUID provider = performingMasterUserId();
        giveAccountLink(provider, 7_727_000_001L, "ACTIVE");

        repository.insertProviderSetBulkWithFanOut(InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name(),
                List.of(booking.getId()), client.getId(), push, telegram);

        assertThat(countRows()).isEqualTo(1);
        assertThat(countPushRows()).as("no device").isZero();
        assertThat(telegramRecipients()).isEqualTo(telegram ? List.of(provider) : List.of());
    }

    @Test
    @DisplayName("phase 772 — provider set: a re-run adds no second Telegram row")
    void should_addNoSecondTelegramRow_when_providerSetRerun() {
        giveAccountLink(performingMasterUserId(), 7_727_000_001L, "ACTIVE");
        String type = InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name();
        repository.insertProviderSetBulkWithFanOut(type, List.of(booking.getId()), client.getId(), false, true);

        repository.insertProviderSetBulkWithFanOut(type, List.of(booking.getId()), client.getId(), false, true);

        assertThat(telegramRecipients()).hasSize(1);
    }

    @Test
    @DisplayName("phase 772 — provider set: a blocked link gets the feed row and no Telegram row")
    void should_writeNoTelegramRow_when_providerLinkBlocked() {
        giveAccountLink(performingMasterUserId(), 7_727_000_001L, "BLOCKED");

        repository.insertProviderSetBulkWithFanOut(InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name(),
                List.of(booking.getId()), client.getId(), false, true);

        assertThat(countRows()).isEqualTo(1);
        assertThat(telegramRecipients()).isEmpty();
    }

    @Test
    @DisplayName("phase 772 — provider set: the actor gets neither a feed row nor a Telegram row")
    void should_leaveOutActor_when_providerSetFansOut() {
        UUID provider = performingMasterUserId();
        giveAccountLink(provider, 7_727_000_001L, "ACTIVE");

        repository.insertProviderSetBulkWithFanOut(InAppNotificationType.BOOKING_CANCELLED_BY_CLIENT.name(),
                List.of(booking.getId()), provider, false, true);

        assertThat(countRows()).isZero();
        assertThat(telegramRecipients()).isEmpty();
    }

    /** Inserts a row with an explicit {@code created_at}, bypassing the column's {@code DEFAULT now()}. */
    private UUID insertWithCreatedAt(UUID recipientUserId, Instant createdAt) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO in_app_notification (id, recipient_user_id, type, booking_id, dedup_key, created_at)
                VALUES (?, ?, 'BOOKING_CREATED', ?, ?, ?)
                """, id, recipientUserId, booking.getId(), "BOOKING_CREATED:" + UUID.randomUUID(),
                java.sql.Timestamp.from(createdAt));
        return id;
    }
}
