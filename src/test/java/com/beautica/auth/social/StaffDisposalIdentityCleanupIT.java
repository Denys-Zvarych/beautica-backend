package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.beautica.user.AccountIdentityCleanup;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@DisplayName("Staff disposal by an owner removes social identities and queues the Apple revoke (B687, D2)")
class StaffDisposalIdentityCleanupIT extends AbstractAppleIT {

    @MockitoSpyBean
    private AccountIdentityCleanup accountIdentityCleanup;

    private record Salon(UUID salonId, String ownerToken) {
    }

    private record Staff(UUID userId, UUID masterId) {
    }

    private Salon salon() {
        Account owner = passwordAccount("SALON_OWNER");
        UUID salonId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                + "VALUES (?, ?, ?, true, NOW(), NOW(), ?)", salonId, owner.id(), "Salon-" + salonId, testCityId());
        return new Salon(salonId, owner.accessToken());
    }

    private Staff staff(Salon salon, String role) {
        UUID userId = seedAccount(role, newEmail(), true, null, FIXTURE_PASSWORD);
        jdbcTemplate.update("UPDATE users SET salon_id = ? WHERE id = ?", salon.salonId(), userId);
        if (!role.equals("SALON_MASTER")) {
            return new Staff(userId, null);
        }
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, is_active, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'SALON_MASTER', true, NOW(), NOW())", masterId, userId, salon.salonId());
        return new Staff(userId, masterId);
    }

    /** A completed booking keeps the masters row (detached stub) while the account is deleted. */
    private void pastBooking(Salon salon, Staff master) {
        UUID client = seedAccount("CLIENT", newEmail(), true, null, FIXTURE_PASSWORD);
        UUID serviceDefId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'SALON', ?, 'Test Service', ?, 60, 500.00, 0, true, NOW(), NOW())",
                serviceDefId, salon.salonId(), resolveUnusedServiceTypeId("SALON", salon.salonId()));
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, true, NOW(), NOW())", masterServiceId, master.masterId(), serviceDefId);
        Instant start = Instant.now().minus(2, ChronoUnit.DAYS);
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, salon_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'COMPLETED', ?, ?, 500.00, 60, 0, 'APP', NOW(), NOW())",
                UUID.randomUUID(), client, master.masterId(), masterServiceId, salon.salonId(),
                Timestamp.from(start), Timestamp.from(start.plus(1, ChronoUnit.HOURS)));
    }

    private ResponseEntity<String> delete(Salon salon, String path) {
        return exchangeAs(salon.ownerToken(), HttpMethod.DELETE, "/api/v1/salons/" + salon.salonId() + path, null);
    }

    private String appleStaffIdentity(Staff staff) {
        String sub = "apple-" + UUID.randomUUID();
        linkAppleIdentityWithToken(staff.userId(), sub, CLIENT_ID, REFRESH_TOKEN);
        return sub;
    }

    private void assertDisposedWithoutNotice(Staff staff) {
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", staff.userId())).isZero();
        assertThat(identityCount(staff.userId())).isZero();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE type LIKE 'SECURITY_IDENTITY%'")).isZero();
        verify(emailNotificationService, never()).sendContactChangedEmail(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("removing a master with an Apple identity queues one revocation")
    void should_queueRevoke_when_masterRemoved() {
        Salon salon = salon();
        Staff master = staff(salon, "SALON_MASTER");
        appleStaffIdentity(master);

        ResponseEntity<String> response = delete(salon, "/masters/" + master.masterId());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        assertThat(queueSize()).isEqualTo(1);
        assertDisposedWithoutNotice(master);
    }

    @Test
    @DisplayName("the detached-master (stub) path also queues the revocation")
    void should_queueRevoke_when_masterIsDetached() {
        Salon salon = salon();
        Staff master = staff(salon, "SALON_MASTER");
        pastBooking(salon, master);
        appleStaffIdentity(master);

        assertThat(delete(salon, "/masters/" + master.masterId()).getStatusCode().value()).isEqualTo(204);

        assertThat(count("SELECT count(*) FROM masters WHERE id = ?", master.masterId())).isOne();
        assertThat(queueSize()).isEqualTo(1);
        assertDisposedWithoutNotice(master);
    }

    @Test
    @DisplayName("deleting the salon queues the admin's Apple revoke and drops a master's Google identity, whose "
            + "sub can sign up again")
    void should_cleanIdentities_when_salonDeleted() {
        Salon salon = salon();
        Staff admin = staff(salon, "SALON_ADMIN");
        Staff master = staff(salon, "SALON_MASTER");
        pastBooking(salon, master);
        appleStaffIdentity(admin);
        String sub = "g-" + UUID.randomUUID();
        linkIdentity(master.userId(), sub, "staff@example.com");

        ResponseEntity<String> response = delete(salon, "");

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        assertThat(queueSize()).isEqualTo(1);
        assertDisposedWithoutNotice(admin);
        assertDisposedWithoutNotice(master);
        ResponseEntity<String> signIn = googleSignIn(googleToken(sub).claim("email", "again-" + UUID.randomUUID()
                + "@example.com").rs256());
        assertThat200(signIn);
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @Test
    @DisplayName("removing a salon admin queues the revocation")
    void should_queueRevoke_when_adminRemoved() {
        Salon salon = salon();
        Staff admin = staff(salon, "SALON_ADMIN");
        appleStaffIdentity(admin);

        ResponseEntity<String> response = delete(salon, "/admins/" + admin.userId());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        assertThat(queueSize()).isEqualTo(1);
        assertDisposedWithoutNotice(admin);
    }

    @Test
    @DisplayName("a failing cleanup rolls the removal back and queues nothing")
    void should_rollBack_when_cleanupThrows() {
        Salon salon = salon();
        Staff master = staff(salon, "SALON_MASTER");
        appleStaffIdentity(master);
        AccountIdentityCleanup target = AopTestUtils.getUltimateTargetObject(accountIdentityCleanup);
        doThrow(new IllegalStateException("boom")).when(target).beforeUserDelete(master.userId());

        ResponseEntity<String> response = delete(salon, "/masters/" + master.masterId());

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", master.userId())).isOne();
        assertThat(identityCount(master.userId())).isOne();
        assertThat(queueSize()).isZero();
    }
}
