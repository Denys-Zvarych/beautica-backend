package com.beautica;

import com.beautica.auth.appcheck.AppCheckProofTestSupport;
import com.beautica.auth.appcheck.AppCheckProofs;
import com.beautica.config.TestAsyncConfig;
import com.beautica.config.TestPoolSessionResetConfig;
import com.beautica.notification.EmailService;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.service.service.PlatformCategoryLabelResolver;
import com.beautica.support.ClientIpHeaders;
import com.beautica.support.LocalityTestLookup;
import com.beautica.support.SlowTestExtension;
import com.beautica.support.TestHttpClients;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.UUID;

/**
 * Singleton-container base class for all full-context integration tests.
 *
 * The PostgreSQL container is started ONCE per JVM in a static initialiser and
 * never stopped between test classes. Spring's test-context cache can therefore
 * reuse the same application context across classes that share the same
 * configuration — the datasource URL is stable for the entire test run.
 *
 * @DynamicPropertySource overrides the placeholder datasource values in
 * application-test.yml with the live Testcontainers port at context-load time,
 * regardless of how many Spring contexts are created (e.g. due to @MockitoBean).
 */
@AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@ExtendWith(SlowTestExtension.class)
@Import({TestAsyncConfig.class, TestPoolSessionResetConfig.class})
public abstract class AbstractIntegrationTest {

    @MockitoBean
    protected EmailNotificationService emailNotificationService;

    @MockitoBean
    protected EmailService emailService;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected AppCheckProofs appCheckProofs;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private TestRestTemplate baseRestTemplate;

    @Autowired
    private PlatformCategoryLabelResolver categoryLabelResolver;

    /**
     * B504 (track D18) — fills the {@code platform-category-labels} cache that {@link #cleanDb()} cleared, the way it is
     * warm in production (60-min TTL, evicted only by catalog-admin writes). Booking reads resolve
     * {@code categoryDisplayName} through it once per request; a statement-count test that measures a cold first read
     * would charge that one-per-hour lookup to the request under test. Call from a subclass {@code @BeforeEach}, never
     * between the two reads being compared.
     */
    protected final void warmCategoryLabelCache() {
        categoryLabelResolver.displayNamesIncludingHidden();
    }

    @AfterEach
    protected void cleanDb() {
        // Phase 332 (V181): in_app_notification FKs users/bookings/appointments/salons (booking_id
        // and appointment_id ON DELETE CASCADE, salon_id ON DELETE SET NULL) — delete first, before
        // any of those parents, so cleanup does not rely on CASCADE (§O-7).
        // Phase 395 (V207) / 396 (V208): content_reports.reporter_user_id FK -> users(id) ON DELETE SET NULL; no FK
        // points at it. Deleted explicitly before users so cleanup does not rely on the FK action (§O-7).
        jdbcTemplate.execute("DELETE FROM content_reports");
        // Phase 786 (V288): watch_state has no FK in either direction; cleared so streaks never leak between tests.
        jdbcTemplate.execute("DELETE FROM watch_state");
        // Phase 793: the proof row is gone, the memory of it must go too.
        AppCheckProofTestSupport.forget(appCheckProofs);
        // Phase 414 (V218): moderation_action_tokens has no FK in either direction (polymorphic target, like
        // content_reports); deleted explicitly so no live link leaks between tests (§O-7).
        jdbcTemplate.execute("DELETE FROM moderation_action_tokens");
        // Phase 397 (V210): client_blocks FKs masters/salons/users (CASCADE) and users (SET NULL); no FK points at
        // it. Deleted explicitly before every parent so cleanup does not rely on the FK actions (§O-7).
        jdbcTemplate.execute("DELETE FROM client_blocks");
        // B564 (V268): client_list_removals FKs salons/masters/users (CASCADE) and users (SET NULL); no FK points at
        // it. Deleted explicitly before every parent so cleanup does not rely on the FK actions (§O-7).
        jdbcTemplate.execute("DELETE FROM client_list_removals");
        // Phase 399 (V213): review_invites.appointment_id FK -> appointments(id) ON DELETE CASCADE; no FK points at
        // it. V215 (phase 400 D7) adds review_invites.booking_id FK -> bookings(id) ON DELETE CASCADE, so this row also
        // stays ahead of DELETE FROM bookings. Deleted explicitly before appointments so cleanup does not rely on
        // CASCADE (§O-7). sms_opt_outs has no
        // FK either way (a phone hash only) and would otherwise leak opt-outs between tests.
        jdbcTemplate.execute("DELETE FROM review_invites");
        jdbcTemplate.execute("DELETE FROM sms_opt_outs");
        jdbcTemplate.execute("DELETE FROM in_app_notification");
        jdbcTemplate.execute("DELETE FROM notification_outbox");
        // favorites FK → users ON DELETE CASCADE, but §O-7 forbids relying on CASCADE
        // here; delete explicitly (no child tables reference favorites).
        jdbcTemplate.execute("DELETE FROM favorites");
        jdbcTemplate.execute("DELETE FROM reviews");
        // Phase 27.4 (V128): client_reviews.booking_id FK -> bookings(id) ON DELETE RESTRICT, so
        // it must be deleted before bookings, mirroring reviews above.
        jdbcTemplate.execute("DELETE FROM client_reviews");
        // Phase 29.6 (V132): booking_closure_reminders.booking_id FK -> bookings(id) ON DELETE
        // CASCADE, but §O-7 forbids relying on CASCADE here — delete explicitly, before bookings.
        jdbcTemplate.execute("DELETE FROM booking_closure_reminders");
        // Phase 431 (V223): guest_reschedule_sms_sends.booking_id FK -> bookings(id) ON DELETE CASCADE;
        // §O-7 — deleted explicitly, before bookings.
        jdbcTemplate.execute("DELETE FROM guest_reschedule_sms_sends");
        jdbcTemplate.execute("DELETE FROM guest_provider_reschedules");
        // Phase 405 (V224): telegram_link_tokens.booking_id FK -> bookings(id) ON DELETE CASCADE; §O-7 — deleted
        // explicitly, before bookings. telegram_links has no FK either way (phone hash + chat id) and would otherwise
        // leak links between tests.
        jdbcTemplate.execute("DELETE FROM telegram_account_link_tokens");
        jdbcTemplate.execute("DELETE FROM telegram_account_links");
        jdbcTemplate.execute("DELETE FROM telegram_link_tokens");
        jdbcTemplate.execute("DELETE FROM telegram_links");
        // Phase 622 (V275): client_note_photos FKs client_notes, client_notes FKs bookings/salons/users (all ON DELETE
        // CASCADE / SET NULL); deleted explicitly, children first, ahead of bookings so cleanup does not rely on CASCADE (§O-7).
        jdbcTemplate.execute("DELETE FROM client_note_photos");
        jdbcTemplate.execute("DELETE FROM client_notes");
        // Phase 627 (V276): private_blob_purge has no FK (keys outlive their notes by design); plain table, delete explicitly.
        jdbcTemplate.execute("DELETE FROM private_blob_purge");
        jdbcTemplate.execute("DELETE FROM bookings");
        // BE-1 (V124/V125): bookings.appointment_id FK → appointments(id), so bookings above must
        // be deleted FIRST; appointments in turn FK users(id)/salons(id), so it precedes both.
        jdbcTemplate.execute("DELETE FROM appointments");
        jdbcTemplate.execute("DELETE FROM media_files");
        jdbcTemplate.execute("DELETE FROM master_services");
        jdbcTemplate.execute("DELETE FROM service_definitions");
        jdbcTemplate.execute("DELETE FROM working_hours");
        // Phase 15.1 / 15.8 / 15.9 / 15.12: schedule model. FK order — interval/discrete-time/day-window
        // children before their parents, then weekly_schedules/schedule_exceptions before masters.
        // working_interval_times (V84), schedule_exception_times (V85) and weekly_schedule_day_windows
        // (V129) FK their parents with ON DELETE CASCADE, but we DELETE them explicitly here (in FK order)
        // so cleanup does not rely on CASCADE and stays robust if that clause is ever removed.
        jdbcTemplate.execute("DELETE FROM working_intervals");
        jdbcTemplate.execute("DELETE FROM working_interval_times");
        jdbcTemplate.execute("DELETE FROM weekly_schedule_day_windows");
        jdbcTemplate.execute("DELETE FROM schedule_exception_intervals");
        jdbcTemplate.execute("DELETE FROM schedule_exception_times");
        // B561 (V272): extra hours — children before parent; the parent FKs masters (ON DELETE CASCADE) but is
        // deleted explicitly here, in FK order, so cleanup does not rely on CASCADE.
        jdbcTemplate.execute("DELETE FROM schedule_extra_hours_intervals");
        jdbcTemplate.execute("DELETE FROM schedule_extra_hours_times");
        jdbcTemplate.execute("DELETE FROM schedule_extra_hours");
        jdbcTemplate.execute("DELETE FROM weekly_schedules");
        jdbcTemplate.execute("DELETE FROM schedule_exceptions");
        // Phase 611 (V274): master calendar notes FK masters (ON DELETE CASCADE); deleted explicitly, in FK order (§O-7).
        jdbcTemplate.execute("DELETE FROM master_time_blocks");
        // Phase 378 — tombstones reference masters / salons / users (ON DELETE SET NULL): delete first.
        jdbcTemplate.execute("DELETE FROM retired_booking_slugs");
        jdbcTemplate.execute("DELETE FROM masters");
        jdbcTemplate.execute("DELETE FROM invite_tokens");
        // B520 audit-fix 2 (V252): no FK in or out — the per-phone invite-SMS cap log; cleared so caps never leak.
        jdbcTemplate.execute("DELETE FROM invite_sms_phone_sends");
        jdbcTemplate.execute("DELETE FROM salons");
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        // Phase 11.1 / A1: password_reset_tickets (renamed from password_reset_tokens) has FK
        // to users (ON DELETE CASCADE) but we delete it explicitly before users to stay
        // consistent with FK ordering and make the cleanup intent clear. Must precede the
        // users DELETE.
        jdbcTemplate.execute("DELETE FROM password_reset_tickets");
        jdbcTemplate.execute("DELETE FROM device_tokens");
        // Phase 13.2: phone_otps had no FK (guest flow, no user row). B514 (V244) adds phone_otps.user_id ->
        // users(id) ON DELETE CASCADE, so it must precede the users DELETE (§O-7, no reliance on CASCADE).
        jdbcTemplate.execute("DELETE FROM phone_otps");
        // V258 — the per-(phone, network) failed-verify log; no FK, listed explicitly (§O7).
        jdbcTemplate.execute("DELETE FROM phone_otp_failures");
        // B514 (V244): phone_registration_tickets has no FK either way (phone + hash only).
        jdbcTemplate.execute("DELETE FROM phone_registration_tickets");
        // B516 (V245): user_pending_emails.user_id -> users(id) ON DELETE CASCADE; deleted explicitly first (§O-7).
        jdbcTemplate.execute("DELETE FROM user_pending_emails");
        // B671 (V278/V279): user_identity and social_signup_ticket.matched_user_id FK users(id) ON DELETE CASCADE; deleted
        // explicitly, before users (§O-7). auth_replay_guard has no FK. pending_provider_revocation (V282, B674) has no FK either.
        jdbcTemplate.execute("DELETE FROM pending_provider_revocation");
        jdbcTemplate.execute("DELETE FROM auth_replay_guard");
        jdbcTemplate.execute("DELETE FROM social_signup_ticket");
        jdbcTemplate.execute("DELETE FROM user_identity");
        jdbcTemplate.execute("DELETE FROM users");
        // Phase 368 (V195): singleton environment stamp; no FK. Only staging/prod boots write it.
        jdbcTemplate.execute("DELETE FROM deployment_environment");
        // B501 (V264): catalog_admin_audit has no FK either way (polymorphic target). Its append-only row trigger
        // rejects DELETE, and row triggers do not fire on TRUNCATE, so it is TRUNCATEd here so audit rows never leak
        // between tests (§O-7).
        jdbcTemplate.execute("TRUNCATE catalog_admin_audit");

        cacheManager.getCacheNames().forEach(name -> {
            var cache = cacheManager.getCache(name);
            if (cache != null) cache.clear();
        });
    }

    /**
     * Installs the timeout-bounded, zero-retry request factory on the shared
     * {@link TestRestTemplate} before EVERY test in EVERY subclass.
     *
     * <p><b>This hook is the reason no subclass may install its own.</b> 96 classes used to open
     * their own {@code @BeforeEach} with a bare {@code HttpClients.createDefault()}, which runs
     * AFTER this one (JUnit 5 orders superclass {@code @BeforeEach} first) and therefore threw the
     * policy away: a default HC5 client has an infinite response timeout and retries, so a
     * rate-limit 429 whose socket the server resets hung the entire suite instead of failing one
     * case. Installing it here — and nowhere else — makes that drift unrepresentable.
     *
     * <p>A fresh pool per test, not a shared static one, so no case inherits a stale or closed
     * connection from a context-sharing sibling. Allocation is one object; the pool opens sockets
     * lazily, so this is cheaper than the per-test factory it replaces (which ran in
     * {@code @AfterEach} on top of each subclass's own copy).
     *
     * <p>Standalone {@code @SpringBootTest} classes that cannot extend this base call
     * {@link TestHttpClients#timeoutBoundedRequestFactory()} directly.
     */
    @BeforeEach
    void installTimeoutBoundedHttpClient() {
        baseRestTemplate.getRestTemplate()
                .setRequestFactory(TestHttpClients.timeoutBoundedRequestFactory());
    }

    /**
     * Phase 525 (AUTH-D21) — every request of the shared client carries the header Railway's edge always sets;
     * without it the first one logs the once-per-start {@code client_ip_header_unusable} ERROR, which fails tests
     * asserting an ERROR-free log. A header the test sets itself replaces this one (the request entity's headers are
     * {@code put} after the initializer). A test of the missing header uses MockMvc or a unit request.
     */
    @BeforeEach
    void installDefaultClientIpHeader() {
        baseRestTemplate.getRestTemplate().setClientHttpRequestInitializers(List.of(
                request -> request.getHeaders().set(ClientIpHeaders.CLIENT_IP, "127.0.0.1")));
    }

    /**
     * Resolves a selectable service type this owner does not already have an ACTIVE service
     * definition for.
     *
     * <p>Owner-scoped on purpose: V233 (phase 464, replacing V121's per-type index) keeps
     * {@code ux_service_def_owner_type_duration_name_active}, a partial UNIQUE index on
     * {@code (owner_type, owner_id, service_type_id, base_duration_minutes, lower(btrim(name)))
     * WHERE is_active}. A deterministic resolver ({@code ORDER BY st.name_uk LIMIT 1}) hands back
     * the SAME type on every call, so seeding a second ACTIVE definition for one owner with the same
     * duration and name raises a unique violation. The {@code NOT EXISTS} guard is deliberately
     * STRICTER than that index (any active definition of the type, whatever its duration/name): it
     * is stateless, can never collide, and degenerates to the previous behaviour for an owner's
     * first definition.
     *
     * <p>Sound only because callers INSERT the definition before asking again. Throws on an empty
     * result rather than silently reusing a type if an owner exhausts the seeded selectable types.
     *
     * @param ownerType {@code service_definitions.owner_type} — e.g. {@code SALON},
     *                  {@code INDEPENDENT_MASTER}
     * @param ownerId   {@code service_definitions.owner_id} — the salon or master id
     */
    /**
     * Resolves a real, persisted {@code cities.id} row for fixtures that INSERT a {@code salons}
     * row via raw SQL.
     *
     * <p>{@code salons.city_id} carries {@code fk_salons_city_id} (V54) to {@code cities(id)} and,
     * as of V150, is {@code NOT NULL} — a literal {@code UUID.randomUUID()} fails the FK check
     * outright, so every fixture that persists a salon must resolve a seeded row instead of
     * inventing one. Vinnytsia is used everywhere for consistency with
     * {@link com.beautica.service.ServiceTestFixtures#createSalon} and because it has no urban
     * districts in the KATOTTH classifier, so no {@code districtId} is required alongside it.
     *
     * <p>This is the single shared helper for the ~50 {@code AbstractIntegrationTest} subclasses
     * that build a salon fixture with raw SQL — do not re-query {@code cities} ad hoc in a new
     * test; call this instead.
     */
    protected UUID testCityId() {
        // Keyed on the KATOTTH code, not on name_uk. Phase 325 widened `cities` from 356 rows to
        // 25 698, and 2 990 distinct names are now shared by 12 833 rows — «Київ» is both the
        // capital and a village in Миколаївська oblast. «Вінниця» happens to still be unique, so
        // this resolves the same row it always did, but a `WHERE name_uk = ? LIMIT 1` fixture is
        // one classifier update away from silently pointing ~50 salon fixtures at a village.
        return jdbcTemplate.queryForObject(
                "SELECT id FROM cities WHERE katotth_code = 'UA05020030010063857'", UUID.class);
    }

    /**
     * Resolves the {@code cities.id} of a well-known CITY by its Ukrainian name.
     *
     * <p>The single shared replacement for the four hand-copied
     * {@code cityIdByName(name) -> "... WHERE name_uk = ? ORDER BY katotth_code LIMIT 1"} helpers
     * the search suites carried. Phase 325 widened {@code cities} from 356 category-M rows to
     * 25 698 settlements, and 2 990 names are now shared by 12 833 rows — «Київ» is also a village
     * in Миколаївська oblast and «Львів» is also villages in Дніпропетровська and Миколаївська.
     * Both of those villages sort BEFORE the real city by {@code katotth_code}, so the old helper
     * silently resolved onto a village with no districts and no salons.
     *
     * <p>Two deliberate choices make this hard to defang again: the {@code settlement_type = 'CITY'}
     * predicate drops the namesake villages, and there is NO {@code LIMIT} — a name that is still
     * ambiguous among cities raises {@code IncorrectResultSizeDataAccessException} instead of
     * quietly picking one.
     *
     * <p>The query itself lives in {@link LocalityTestLookup} so the fixture classes that do not
     * extend this base (they run their own containers, or are plain collaborator objects) share the
     * one definition instead of re-copying the SQL.
     *
     * @param nameUk canonical Ukrainian city name, e.g. {@code "Київ"}
     * @return the id of the one CITY with that name
     */
    protected UUID majorCityIdByName(String nameUk) {
        return LocalityTestLookup.majorCityIdByName(jdbcTemplate, nameUk);
    }

    protected UUID resolveUnusedServiceTypeId(String ownerType, UUID ownerId) {
        return jdbcTemplate.queryForObject(
                """
                SELECT st.id FROM service_types st
                JOIN platform_categories pc ON pc.name = st.platform_category_name
                WHERE st.is_active = TRUE AND pc.active = TRUE AND pc.status = 'APPROVED'
                  AND NOT EXISTS (SELECT 1 FROM service_definitions sd
                                  WHERE sd.owner_type = ? AND sd.owner_id = ?
                                    AND sd.service_type_id = st.id AND sd.is_active = TRUE)
                ORDER BY st.name_uk LIMIT 1
                """,
                UUID.class, ownerType, ownerId);
    }

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(TestPostgresImage.IMAGE)
                    // Every cached Spring context holds its own Hikari pool; the default
                    // max_connections=100 is exhausted on CI ("too many clients already").
                    .withCommand("postgres", "-c", "max_connections=300");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void registerDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
