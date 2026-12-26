package com.beautica.auth.social;

import static org.mockito.Mockito.after;
import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.client.service.ClientPhoneAttachService;
import com.beautica.booking.enums.AttachReason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

@DisplayName("POST /auth/social/register — phone OTP ticket + social ticket → account with no password (B672)")
class SocialRegisterIT extends AbstractSocialAuthIT {

    @MockitoSpyBean
    private ClientPhoneAttachService clientPhoneAttachService;

    private Map<String, Object> body(String socialTicket, String registrationTicket, String role, String firstName) {
        Map<String, Object> body = new HashMap<>(consent(Map.of("socialTicket", socialTicket,
                "registrationTicket", registrationTicket, "role", role, "firstName", firstName)));
        body.put("lastName", "Коваль");
        return body;
    }

    private ResponseEntity<String> register(String socialTicket, String phone, String role) {
        return post(REGISTER_URL, body(socialTicket, ticketFor(phone), role, "Олена"));
    }

    private JsonNode stable(ResponseEntity<String> response) {
        ObjectNode node = (ObjectNode) json(response);
        node.remove("requestId");
        return node;
    }

    @Test
    @DisplayName("registers a CLIENT: 201 AuthResponse, no password, identity row, consent stamped, Gmail adopted, ticket used")
    void should_registerClient_withNoPasswordAndNoEmail() {
        String sub = "g-" + UUID.randomUUID();
        String phone = newPhone();
        String social = data(googleSignIn(googleToken(sub).claim("email", "olena@gmail.com").rs256()))
                .at("/socialTicket").asText();

        ResponseEntity<String> response = register(social, phone, "CLIENT");

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        JsonNode auth = data(response);
        assertThat(auth.at("/accessToken").asText()).isNotBlank();
        UUID userId = UUID.fromString(auth.at("/userId").asText());
        Map<String, Object> user = jdbcTemplate.queryForMap("SELECT * FROM users WHERE id = ?", userId);
        assertThat(user.get("password_hash")).isNull();
        assertThat(user).containsEntry("email", "olena@gmail.com").containsEntry("email_verified", true)
                .containsEntry("email_source", "GOOGLE").containsEntry("manual_email", null);
        assertThat(auth.at("/email").asText()).isEqualTo("olena@gmail.com");
        assertThat(user).containsEntry("phone_number", phone).containsEntry("role", "CLIENT");
        assertThat(user.get("phone_verified_at")).isNotNull();
        assertThat(user.get("terms_accepted_at")).isNotNull();
        Map<String, Object> identity = jdbcTemplate.queryForMap("SELECT * FROM user_identity WHERE user_id = ?", userId);
        assertThat(identity).containsEntry("subject", sub).containsEntry("provider", "GOOGLE");
        assertThat(ticketRow(social).get("consumed_at")).isNotNull();
        verify(clientPhoneAttachService).attachAfterCommit(any(), eq(AttachReason.PHONE_VERIFIED));
    }

    @Test
    @DisplayName("the new account signs in with Google afterwards")
    void should_signInWithGoogle_afterRegistration() {
        String sub = "g-" + UUID.randomUUID();
        String social = signupTicket(sub);
        assertThat(register(social, newPhone(), "CLIENT").getStatusCode().value()).isEqualTo(201);

        ResponseEntity<String> again = googleSignIn(googleToken(sub).rs256());

        assertThat200(again);
        assertThat(data(again).at("/outcome").asText()).isEqualTo("SIGNED_IN");
    }

    @Test
    @DisplayName("SALON_OWNER needs a businessName (same 400 as RegisterRequest) and keeps it")
    void should_requireBusinessName_forSalonOwner() {
        String social = signupTicket("g-" + UUID.randomUUID());
        String phone = newPhone();
        String registrationTicket = ticketFor(phone);
        Map<String, Object> noBusiness = body(social, registrationTicket, "SALON_OWNER", "Олена");

        ResponseEntity<String> missing = post(REGISTER_URL, noBusiness);
        noBusiness.put("businessName", "Студія Аврора");
        ResponseEntity<String> ok = post(REGISTER_URL, noBusiness);

        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(ticketRow(social)).as("a refused register leaves the social ticket usable").isNotNull();
        assertThat(ok.getStatusCode().value()).as(ok.getBody()).isEqualTo(201);
        assertThat(jdbcTemplate.queryForObject("SELECT business_name FROM users WHERE phone_number = ?",
                String.class, phone)).isEqualTo("Студія Аврора");
    }

    @Test
    @DisplayName("INDEPENDENT_MASTER gets its master profile; SALON_ADMIN is refused with a generic 400")
    void should_createMasterProfile_andRefuseSalonAdmin() {
        String phone = newPhone();

        ResponseEntity<String> master = register(signupTicket("g-" + UUID.randomUUID()), phone, "INDEPENDENT_MASTER");
        ResponseEntity<String> admin = register(signupTicket("g-" + UUID.randomUUID()), newPhone(), "SALON_ADMIN");

        assertThat(master.getStatusCode().value()).as(master.getBody()).isEqualTo(201);
        assertThat(count("SELECT count(*) FROM masters m JOIN users u ON u.id = m.user_id WHERE u.phone_number = ?",
                phone)).isOne();
        assertThat(admin.getStatusCode().value()).isEqualTo(400);
        assertThat(admin.getBody()).doesNotContain("SALON_MASTER").doesNotContain("INDEPENDENT_MASTER");
    }

    @Test
    @DisplayName("a 100-character name is accepted; 101 characters or a control character is a 400")
    void should_validateNameBoundaries() {
        String registrationTicket = ticketFor(newPhone());
        String social = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> tooLong = post(REGISTER_URL, body(social, registrationTicket, "CLIENT", "Я".repeat(101)));
        ResponseEntity<String> control = post(REGISTER_URL, body(social, registrationTicket, "CLIENT", "Оле\u0007на"));
        ResponseEntity<String> exact = post(REGISTER_URL, body(social, registrationTicket, "CLIENT", "Я".repeat(100)));

        assertThat(tooLong.getStatusCode().value()).isEqualTo(400);
        assertThat(control.getStatusCode().value()).isEqualTo(400);
        assertThat(exact.getStatusCode().value()).as(exact.getBody()).isEqualTo(201);
    }

    @Test
    @DisplayName("consent not accepted is a 400 and creates nothing")
    void should_refuse_when_consentFalse() {
        String social = signupTicket("g-" + UUID.randomUUID());
        Map<String, Object> request = body(social, ticketFor(newPhone()), "CLIENT", "Олена");
        request.put("termsAccepted", false);

        ResponseEntity<String> response = post(REGISTER_URL, request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("an unknown registration ticket is the phone-registration 400 and leaves the social ticket unconsumed")
    void should_keepSocialTicket_when_registrationTicketInvalid() {
        String social = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> response = post(REGISTER_URL, body(social, "unknown-registration-ticket", "CLIENT", "Олена"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("REGISTRATION_TICKET_INVALID");
        assertThat(ticketRow(social).get("consumed_at")).isNull();
    }

    @Test
    @DisplayName("a phone verified on another account after the ticket was issued is 409 and both tickets stay usable")
    void should_return409_when_phoneTakenMeanwhile() {
        String phone = newPhone();
        String registrationTicket = ticketFor(phone);
        seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        String social = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> response = post(REGISTER_URL, body(social, registrationTicket, "CLIENT", "Олена"));

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("PHONE_ALREADY_REGISTERED");
        assertThat(ticketRow(social).get("consumed_at")).isNull();
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("every unredeemable social ticket is the SAME 400 body: unknown, malformed, expired, used, wrong purpose")
    void should_returnIdentical400_forEveryUnredeemableTicket() {
        String registrationTicket = ticketFor(newPhone());
        String expired = signupTicket("g-" + UUID.randomUUID());
        jdbcTemplate.update("UPDATE social_signup_ticket SET expires_at = ? WHERE token_hash = ?",
                java.sql.Timestamp.from(clock.instant().minusSeconds(1)), sha256Hex(expired));
        String used = signupTicket("g-" + UUID.randomUUID());
        jdbcTemplate.update("UPDATE social_signup_ticket SET consumed_at = now() WHERE token_hash = ?", sha256Hex(used));
        String email = "wp-" + UUID.randomUUID() + "@example.com";
        seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        String accountExists = data(googleSignIn(googleToken().claim("email", email).rs256())).at("/socialTicket").asText();

        JsonNode reference = null;
        for (String ticket : new String[]{"unknown-ticket-value", "!!not a ticket!!", expired, used, accountExists}) {
            ResponseEntity<String> response = post(REGISTER_URL, body(ticket, registrationTicket, "CLIENT", "Олена"));

            assertThat(response.getStatusCode().value()).as(ticket).isEqualTo(400);
            assertThat(errorCode(json(response))).as(ticket).isEqualTo("SOCIAL_TICKET_INVALID");
            reference = reference == null ? stable(response) : reference;
            assertThat(stable(response)).as(ticket).isEqualTo(reference);
        }
        assertThat(count("SELECT count(*) FROM user_identity")).isZero();
    }

    @Test
    @DisplayName("a sub linked meanwhile is 409 IDENTITY_IN_USE and no account is created")
    void should_return409IdentityInUse_when_subLinkedMeanwhile() {
        String sub = "g-" + UUID.randomUUID();
        String social = signupTicket(sub);
        linkIdentity(seedAccount("CLIENT", null, false, newPhone(), null), sub, "x@example.com");
        String phone = newPhone();

        ResponseEntity<String> response = register(social, phone, "CLIENT");

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(errorCode(json(response))).isEqualTo("IDENTITY_IN_USE");
        assertThat(count("SELECT count(*) FROM users WHERE phone_number = ?", phone)).isZero();
        assertThat(ticketRow(social).get("consumed_at")).isNull();
    }

    @Test
    @DisplayName("a ticket of a provider that is switched off (Apple) is 403, not consumed")
    void should_return403_when_ticketProviderDisabled() {
        String raw = java.util.UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update("INSERT INTO social_signup_ticket (id, token_hash, purpose, provider, subject, expires_at, "
                + "created_at) VALUES (gen_random_uuid(), ?, 'SIGNUP', 'APPLE', 'apple-sub', ?, now())",
                sha256Hex(raw), java.sql.Timestamp.from(clock.instant().plusSeconds(600)));

        ResponseEntity<String> response = post(REGISTER_URL, body(raw, ticketFor(newPhone()), "CLIENT", "Олена"));

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(errorCode(json(response))).isEqualTo("SOCIAL_PROVIDER_DISABLED");
        assertThat(ticketRow(raw).get("consumed_at")).isNull();
    }

    /** One CONFIRMED future LINK guest booking under {@code phone}, on a fresh independent master (minimal rows). */
    private UUID seedGuestBooking(String phone) {
        UUID masterUser = seedAccount("INDEPENDENT_MASTER", null, false, newPhone(), FIXTURE_PASSWORD);
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, is_active, created_at, updated_at) "
                + "VALUES (?, ?, 'INDEPENDENT_MASTER', true, NOW(), NOW())", masterId, masterUser);
        UUID defId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO service_definitions (id, owner_type, owner_id, name, service_type_id, "
                        + "base_duration_minutes, base_price, buffer_minutes_after, is_active, created_at, updated_at) "
                        + "VALUES (?, 'INDEPENDENT_MASTER', ?, 'Послуга', ?, 60, 500.00, 0, true, NOW(), NOW())",
                defId, masterId, resolveUnusedServiceTypeId("INDEPENDENT_MASTER", masterId));
        UUID masterServiceId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO master_services (id, master_id, service_def_id, is_active, created_at, "
                + "updated_at) VALUES (?, ?, ?, true, NOW(), NOW())", masterServiceId, masterId, defId);
        UUID bookingId = UUID.randomUUID();
        Instant start = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("INSERT INTO bookings (id, client_id, master_id, master_service_id, salon_id, "
                        + "appointment_id, status, starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, guest_name, guest_surname, guest_phone, "
                        + "cancel_token_hash, created_at, updated_at) VALUES (?, NULL, ?, ?, NULL, NULL, 'CONFIRMED', "
                        + "?, ?, 500.00, 30, 0, 'LINK', 'Іванна', 'Коваль', ?, ?, NOW(), NOW())",
                bookingId, masterId, masterServiceId, Timestamp.from(start),
                Timestamp.from(start.plus(30, ChronoUnit.MINUTES)), phone,
                bookingId.toString().replace("-", "").repeat(2));
        return bookingId;
    }

    @Test
    @DisplayName("a guest booking under the registered phone is attached to the new account (PHONE_VERIFIED), exactly as in password registration")
    void should_attachGuestBooking_when_socialRegistrationVerifiesPhone() {
        String phone = newPhone();
        UUID booking = seedGuestBooking(phone);

        ResponseEntity<String> response = register(signupTicket("g-" + UUID.randomUUID()), phone, "CLIENT");

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        UUID account = UUID.fromString(data(response).at("/userId").asText());
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT client_id, client_link_reason, guest_phone FROM bookings WHERE id = ?", booking);
        assertThat(row.get("client_id")).isEqualTo(account);
        assertThat(row.get("client_link_reason")).isEqualTo("PHONE_VERIFIED");
        assertThat(row.get("guest_phone")).isNull();
    }

    @Test
    @DisplayName("AUTH-103: a non-Gmail provider email is kept on the identity only; users.email stays NULL and unconfirmed")
    void should_keepUserEmailNull_when_googleEmailVerified() {
        String sub = "g-" + UUID.randomUUID();
        String providerEmail = "verified-" + UUID.randomUUID() + "@salon.ua";
        String social = data(googleSignIn(googleToken(sub).claim("email", providerEmail)
                .claim("email_verified", true).rs256())).at("/socialTicket").asText();

        ResponseEntity<String> response = register(social, newPhone(), "CLIENT");

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        UUID userId = UUID.fromString(data(response).at("/userId").asText());
        Map<String, Object> user = jdbcTemplate.queryForMap("SELECT email, email_verified FROM users WHERE id = ?", userId);
        assertThat(user.get("email")).isNull();
        assertThat(user.get("email_verified")).isEqualTo(false);
        assertThat(jdbcTemplate.queryForObject("SELECT email FROM user_identity WHERE user_id = ?", String.class,
                userId)).isEqualTo(providerEmail);
    }

    @Test
    @DisplayName("a registration ticket already used for another sign-up is the phone-registration 400 and the second social ticket stays unconsumed")
    void should_return400_when_registrationTicketAlreadyUsed() {
        String registrationTicket = ticketFor(newPhone());
        assertThat(post(REGISTER_URL, body(signupTicket("g-" + UUID.randomUUID()), registrationTicket, "CLIENT",
                "Олена")).getStatusCode().value()).isEqualTo(201);
        String second = signupTicket("g-" + UUID.randomUUID());

        ResponseEntity<String> response = post(REGISTER_URL, body(second, registrationTicket, "CLIENT", "Олена"));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(errorCode(json(response))).isEqualTo("REGISTRATION_TICKET_INVALID");
        assertThat(ticketRow(second).get("consumed_at")).isNull();
    }

    // ── B687 (D9/D4, B-Q12): names from the provider, no notice on sign-up ───────────────

    private JsonNode signupWithGivenName(String givenName) {
        ResponseEntity<String> response = googleSignIn(googleToken().claim("email", "n-" + UUID.randomUUID()
                + "@example.com").claim("given_name", givenName).rs256());
        assertThat200(response);
        return data(response);
    }

    @Test
    @DisplayName("a 101-code-point Google given name still signs up; the ticket row holds no name")
    void should_storeNoName_when_googleGivenNameTooLong() {
        JsonNode outcome = signupWithGivenName("A".repeat(101));

        assertThat(outcome.at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
        assertThat(ticketRow(outcome.at("/socialTicket").asText()).get("given_name")).isNull();
    }

    @Test
    @DisplayName("sign-up creates no security notice and sends no mail")
    void should_recordNoNotice_when_signingUp() {
        String social = data(googleSignIn(googleToken().claim("email", "q12-" + UUID.randomUUID() + "@gmail.com")
                .rs256())).at("/socialTicket").asText();

        assertThat(register(social, newPhone(), "CLIENT").getStatusCode().value()).isEqualTo(201);

        assertThat(count("SELECT count(*) FROM in_app_notification WHERE type LIKE 'SECURITY_%'")).isZero();
        verify(emailNotificationService, after(1_000).never()).sendContactChangedEmail(any(), any(), any(), any());
    }
}
