package com.beautica.support;

import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Raw-SQL seeding shared by the schedule integration tests ({@code MasterExtraHoursIT},
 * {@code MasterScheduleOverrideConflictIT}, {@code WeeklyScheduleReplacesOverridesIT}): users, independent /
 * salon masters, salons, master services and CONFIRMED bookings — the rows the product APIs cannot produce
 * without a full onboarding flow. The base-class helpers ({@code testCityId}, {@code resolveUnusedServiceTypeId})
 * are protected on {@code AbstractIntegrationTest}, so the owning IT passes them in as method references.
 *
 * <p>{@code tag} is a short per-IT marker baked into e-mails / salon names (purely cosmetic: UUIDs keep them
 * unique).
 */
public final class ScheduleTestFixtures {

    public record Actor(UUID userId, String email, Role role) {}

    public record SeededMaster(UUID masterId, Actor user) {}

    public record SeededSalon(UUID salonId, Actor owner, Actor admin) {}

    private final JdbcTemplate jdbcTemplate;
    private final String tag;
    private final Supplier<UUID> cityId;
    private final BiFunction<String, UUID, UUID> unusedServiceTypeId;

    public ScheduleTestFixtures(JdbcTemplate jdbcTemplate, String tag, Supplier<UUID> cityId,
                                BiFunction<String, UUID, UUID> unusedServiceTypeId) {
        this.jdbcTemplate = jdbcTemplate;
        this.tag = tag;
        this.cityId = cityId;
        this.unusedServiceTypeId = unusedServiceTypeId;
    }

    public Actor seedUser(Role role) {
        UUID userId = UUID.randomUUID();
        String email = role.name().toLowerCase() + "-" + tag + "-" + userId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', ?, 'Fn', 'Ln', true, true)",
                userId, email, role.name());
        return new Actor(userId, email, role);
    }

    public SeededMaster seedIndependentMaster() {
        Actor user = seedUser(Role.INDEPENDENT_MASTER);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, "
                        + "is_active, created_at, updated_at) "
                        + "VALUES (?, ?, 'INDEPENDENT_MASTER', 0.00, 0, true, NOW(), NOW())",
                masterId, user.userId());
        return new SeededMaster(masterId, user);
    }

    public SeededSalon seedSalon() {
        Actor owner = seedUser(Role.SALON_OWNER);
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                        + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)",
                salonId, owner.userId(), tag + " salon " + salonId, cityId.get());
        UUID adminId = UUID.randomUUID();
        String adminEmail = "salonadmin-" + tag + "-" + adminId + "@beautica.test";
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, salon_id, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', 'SALON_ADMIN', ?, 'Fn', 'Ln', true, true)",
                adminId, adminEmail, salonId);
        return new SeededSalon(salonId, owner, new Actor(adminId, adminEmail, Role.SALON_ADMIN));
    }

    /** A {@code SALON_MASTER} user + master row in the salon. */
    public SeededMaster seedSalonMaster(SeededSalon salon) {
        return seedSalonMaster(salon, Role.SALON_MASTER, "SALON_MASTER", null);
    }

    /** {@code user == null} seeds a fresh user with {@code userRole}; otherwise the master row reuses that user. */
    public SeededMaster seedSalonMaster(SeededSalon salon, Role userRole, String masterType, Actor user) {
        Actor masterUser = user != null ? user : seedUser(userRole);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, review_count, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, 0, true, NOW(), NOW())",
                masterId, masterUser.userId(), salon.salonId(), masterType);
        return new SeededMaster(masterId, masterUser);
    }

    public UUID createMasterService(SeededMaster master, String serviceName) {
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'INDEPENDENT_MASTER', ?, ?, ?, 60, 500.00, 0, true, NOW(), NOW())",
                serviceDefId, master.user().userId(), serviceName,
                unusedServiceTypeId.apply("INDEPENDENT_MASTER", master.user().userId()));
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, true, NOW(), NOW())", masterServiceId, master.masterId(), serviceDefId);
        return masterServiceId;
    }

    public UUID insertConfirmedBooking(UUID clientId, UUID masterId, UUID masterServiceId,
                                       OffsetDateTime startsAt, OffsetDateTime endsAt) {
        UUID bookingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 60, 0, 'APP', NOW(), NOW())",
                bookingId, clientId, masterId, masterServiceId, startsAt, endsAt);
        return bookingId;
    }

    /** One-hour CONFIRMED booking starting at {@code start} Kyiv time on {@code date}. */
    public UUID insertConfirmedBooking(UUID clientId, UUID masterId, UUID masterServiceId, LocalDate date,
                                       LocalTime start) {
        OffsetDateTime startsAt = date.atTime(start).atZone(TimeZones.KYIV).toOffsetDateTime();
        return insertConfirmedBooking(clientId, masterId, masterServiceId, startsAt, startsAt.plusMinutes(60));
    }
}
