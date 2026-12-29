package com.beautica.user.email;

import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.beautica.common.util.ContactMask;
import com.beautica.notification.service.ContactChangeKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.TimeZones;
import com.beautica.notification.EmailContentExpectedCopy;
import com.beautica.notification.service.BookingVisit;
import com.beautica.notification.service.EmailNotificationService;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.support.MimeMessageBodies;
import com.beautica.support.MockedMailSender;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.time.Clock;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * B516 (AUTH-50, CLI-50, NTF-56) — any role adds an optional notifications email; it reaches {@code users.email} only
 * after the emailed code is confirmed (the unconfirmed address waits in {@code user_pending_emails}).
 */
@DisplayName("Optional notifications email stored only after its code (B516, AUTH-50)")
class NotificationEmailIT extends AbstractPhoneIdentityIT {

    private static final String REQUEST_URL = "/api/v1/users/me/email/request-code";
    private static final String VERIFY_URL = "/api/v1/users/me/email/verify";

    @Autowired
    private NotificationOutboxDrainWorker drainWorker;

    @Autowired
    private org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    @Autowired
    private SpringTemplateEngine templateEngine;

    /** Moves the pending row's sent_at past the 60 s cooldown (sent_at stays before expires_at — V245 CHECK). */
    private void passCooldown(UUID id) {
        jdbcTemplate.update("UPDATE user_pending_emails SET sent_at = sent_at - interval '2 minutes' WHERE user_id = ?",
                id);
    }

    private static String wrongCodeFor(String code) {
        return code.equals("000000") ? "111111" : "000000";
    }

    private int securityNotices(UUID id) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_EMAIL_CHANGED'", Integer.class, id);
    }

    private Map<String, Object> emailRow(UUID id) {
        return jdbcTemplate.queryForMap("SELECT email, email_verified FROM users WHERE id = ?", id);
    }

    @Test
    @DisplayName("a provider's notifications email reaches the account only after code + password are confirmed")
    void should_storeEmailOnlyAfterVerify_when_providerAddsNotificationsEmail() {
        String phone = newPhone();
        UUID id = seedUser("SALON_OWNER", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();

        ResponseEntity<String> requested = postAs(token, REQUEST_URL, Map.of("email", email.toUpperCase()));

        assertThat(requested.getStatusCode()).as("body: %s", requested.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(emailRow(id).get("email")).as("NTF-56: nothing on users before verify").isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT email FROM user_pending_emails WHERE user_id = ?",
                String.class, id)).isEqualTo(email);

        ResponseEntity<String> verified = postAs(token, VERIFY_URL, Map.of("email", email, "code", mailedCodeTo(email), "currentPassword", PASSWORD));

        assertThat(verified.getStatusCode()).as("body: %s", verified.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(emailRow(id)).containsEntry("email", email).containsEntry("email_verified", true);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM user_pending_emails WHERE user_id = ?",
                Integer.class, id)).isZero();
        ResponseEntity<String> me = exchangeAs(token, HttpMethod.GET, "/api/v1/users/me", null);
        assertThat(json(me).at("/data/email").asText()).isEqualTo(email);
        assertThat(json(me).at("/data/emailVerified").asBoolean()).isTrue();
        assertThat(securityNotices(id)).as("an email ADD gets the feed notice").isOne();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    @Test
    @DisplayName("the code e-mail for the notifications address is rendered with its own body and footer, not the "
            + "registration text")
    void should_mailNotificationsEmailText_when_codeRequested() throws Exception {
        JavaMailSender mailSender = MockedMailSender.create();
        java.util.List<MimeMessage> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        doAnswer(inv -> sent.add(inv.getArgument(0))).when(mailSender).send(any(MimeMessage.class));
        EmailNotificationService real = new EmailNotificationService(mailSender, templateEngine,
                "noreply@beautica.app", null, Clock.systemUTC());
        doAnswer(delegatesTo(real)).when(emailNotificationService).sendNotificationEmailCode(anyString(), anyString());
        String phone = newPhone();
        seedUser("SALON_OWNER", null, false, phone, null);
        String email = newEmail();

        postAs(accessToken(phone), REQUEST_URL, Map.of("email", email));
        String code = mailedCodeTo(email);

        verify(mailSender, timeout(MAIL_WAIT_MS)).send(any(MimeMessage.class));
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).getAllRecipients()).extracting(Object::toString).containsExactly(email);
        assertThat(EmailContentExpectedCopy.visible(MimeMessageBodies.htmlBodyOf(sent.get(0))))
                .contains(code, EmailContentExpectedCopy.NOTIFICATION_CODE_BODY,
                        EmailContentExpectedCopy.NOTIFICATION_CODE_FOOTER)
                .doesNotContain(EmailContentExpectedCopy.REGISTRATION_CODE_BODY,
                        EmailContentExpectedCopy.REGISTRATION_CODE_FOOTER);
    }

    @Test
    @DisplayName("a wrong code is 400 INVALID_CODE and the email stays unset")
    void should_return400AndKeepEmailUnset_when_codeWrong() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", email));
        String wrong = mailedCodeTo(email).equals("000000") ? "111111" : "000000";

        ResponseEntity<String> response = postAs(token, VERIFY_URL, Map.of("email", email, "code", wrong, "currentPassword", PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("INVALID_CODE");
        assertThat(emailRow(id).get("email")).isNull();
    }

    @Test
    @DisplayName("requesting a code for an address another account holds is no 409: the 409 comes only at verify")
    void should_mailCodeThenReturn409AtVerify_when_emailTakenByAnotherAccount() {
        String taken = newEmail();
        seedUser("CLIENT", taken, true, null, null);
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);

        ResponseEntity<String> requested = postAs(token, REQUEST_URL, Map.of("email", taken));
        ResponseEntity<String> verified = postAs(token, VERIFY_URL,
                Map.of("email", taken, "code", mailedCodeTo(taken), "currentPassword", PASSWORD));

        assertThat(requested.getStatusCode()).as("no registration oracle at request").isEqualTo(HttpStatus.OK);
        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(verified).at("/data/code").asText()).isEqualTo("EMAIL_ALREADY_REGISTERED");
        assertThat(emailRow(id).get("email")).isNull();
    }

    @Test
    @DisplayName("inside the 60 s cooldown a request for a taken address is 429, never the 409")
    void should_return429Not409_when_takenAddressRequestedWithinCooldown() {
        String taken = newEmail();
        seedUser("CLIENT", taken, true, null, null);
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        postAs(token, REQUEST_URL, Map.of("email", newEmail()));

        ResponseEntity<String> second = postAs(token, REQUEST_URL, Map.of("email", taken));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("the right code with a wrong password is 400 CURRENT_PASSWORD_INVALID (not 401) and counts one try")
    void should_return400AndCountTry_when_wrongPassword() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", email));

        ResponseEntity<String> response = postAs(token, VERIFY_URL,
                Map.of("email", email, "code", mailedCodeTo(email), "currentPassword", "Wr0ng!Passw0rd#"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(jdbcTemplate.queryForObject("SELECT attempts FROM user_pending_emails WHERE user_id = ?",
                Integer.class, id)).isEqualTo(1);
        assertThat(emailRow(id).get("email")).isNull();
    }

    @Test
    @DisplayName("after five wrong passwords the email code is spent: even code + right password is CODE_EXPIRED")
    void should_answerCodeExpired_when_fiveWrongPasswordsSpentTheCode() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", email));
        String code = mailedCodeTo(email);
        for (int i = 0; i < 5; i++) {
            postAs(token, VERIFY_URL, Map.of("email", email, "code", code, "currentPassword", "Wr0ng!Passw0rd#"));
        }

        ResponseEntity<String> response = postAs(token, VERIFY_URL,
                Map.of("email", email, "code", code, "currentPassword", PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("CODE_EXPIRED");
        assertThat(emailRow(id).get("email")).isNull();
        assertThat(securityNotices(id)).isZero();
    }

    @Test
    @DisplayName("with no pending code a wrong password answers INVALID_CODE, never CURRENT_PASSWORD_INVALID (no password oracle)")
    void should_answerInvalidCode_when_wrongPasswordAndNoPendingCode() {
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);

        ResponseEntity<String> response = postAs(token, VERIFY_URL,
                Map.of("email", newEmail(), "code", "123456", "currentPassword", "Wr0ng!Passw0rd#"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("INVALID_CODE");
    }

    @Test
    @DisplayName("an email ADD without the current password is refused: add needs the password too")
    void should_return400_when_emailAddedWithoutPassword() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", email));

        ResponseEntity<String> response = postAs(token, VERIFY_URL, Map.of("email", email, "code", mailedCodeTo(email)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(emailRow(id).get("email")).isNull();
    }

    @Test
    @DisplayName("an address another account confirms in between is a clean 409 at verify")
    void should_return409_when_emailTakenBetweenRequestAndVerify() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", email));
        String code = mailedCodeTo(email);
        seedUser("CLIENT", email, true, null, null);

        ResponseEntity<String> response = postAs(token, VERIFY_URL, Map.of("email", email, "code", code, "currentPassword", PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(emailRow(id).get("email")).isNull();
    }

    @Test
    @DisplayName("a second code request within 60 s is 429")
    void should_return429_when_secondCodeRequestedWithinCooldown() {
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);

        postAs(token, REQUEST_URL, Map.of("email", newEmail()));
        ResponseEntity<String> second = postAs(token, REQUEST_URL, Map.of("email", newEmail()));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("a code submitted for an address other than requested is INVALID_CODE")
    void should_return400AndKeepEmailUnset_when_codeSubmittedForAnotherAddress() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String requested = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", requested));
        String code = mailedCodeTo(requested);

        ResponseEntity<String> response = postAs(token, VERIFY_URL, Map.of("email", newEmail(), "code", code, "currentPassword", PASSWORD));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).at("/data/code").asText()).isEqualTo("INVALID_CODE");
        assertThat(emailRow(id).get("email")).isNull();
    }

    @Test
    @DisplayName("a confirmed email change keeps the old address until verify, then swaps and notifies the OLD address")
    void should_keepOldEmailUntilVerify_then_swap_when_confirmedEmailChanged() {
        String oldEmail = newEmail();
        UUID id = seedUser("SALON_OWNER", oldEmail, true, newPhone(), null);
        String token = accessToken(oldEmail);
        String newEmail = newEmail();

        postAs(token, REQUEST_URL, Map.of("email", newEmail));

        assertThat(emailRow(id)).as("requested, not verified: the old address stays")
                .containsEntry("email", oldEmail).containsEntry("email_verified", true);
        ResponseEntity<String> verified = postAs(token, VERIFY_URL,
                Map.of("email", newEmail, "code", mailedCodeTo(newEmail), "currentPassword", PASSWORD));
        assertThat(verified.getStatusCode()).as("body: %s", verified.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(emailRow(id)).containsEntry("email", newEmail).containsEntry("email_verified", true);
        assertThat(post(LOGIN_URL, Map.of("identifier", oldEmail, "password", PASSWORD)).getStatusCode())
                .as("the old address is no longer an identifier").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(securityNotices(id)).as("AUTH-D19 feed notice").isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(oldEmail, ContactChangeKind.EMAIL, ContactMask.email(newEmail));
    }

    @Test
    @DisplayName("ten wrong codes across a resend lock the account: even the right code is refused")
    void should_refuseEvenTheRightCode_when_tenWrongCodesAcrossAResend() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        for (int round = 0; round < 2; round++) {
            passCooldown(id);
            postAs(token, REQUEST_URL, Map.of("email", email));
            String wrong = wrongCodeFor(mailedCodeTo(email, round + 1));
            for (int i = 0; i < 5; i++) {
                postAs(token, VERIFY_URL, Map.of("email", email, "code", wrong, "currentPassword", PASSWORD));
            }
        }
        passCooldown(id);
        postAs(token, REQUEST_URL, Map.of("email", email));

        ResponseEntity<String> right = postAs(token, VERIFY_URL,
                Map.of("email", email, "code", mailedCodeTo(email, 3), "currentPassword", PASSWORD));

        assertThat(right.getStatusCode()).as("cumulative lockout survives a resend").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(right).at("/data/code").asText()).isEqualTo("INVALID_CODE");
        assertThat(emailRow(id).get("email")).isNull();
    }

    // ── B689 D22: AUTH-50 voids what was sent to the old address ────────────────

    /** Forgot-password by the current email → the code mailed there. */
    private String mailedResetCode(String email) {
        org.mockito.Mockito.clearInvocations(emailNotificationService);
        post("/api/v1/auth/forgot-password", Map.of("identifier", email));
        org.mockito.ArgumentCaptor<String> code = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendPasswordResetOtpEmail(any(com.beautica.user.User.class), code.capture());
        return code.getValue();
    }

    private void changeEmail(String token, String email) {
        postAs(token, REQUEST_URL, Map.of("email", email));
        ResponseEntity<String> verified = postAs(token, VERIFY_URL,
                Map.of("email", email, "code", mailedCodeTo(email), "currentPassword", PASSWORD));
        assertThat(verified.getStatusCode().is2xxSuccessful()).as(verified.getBody()).isTrue();
    }

    @Test
    void should_killResetCodeSentToOldAddress_when_emailChanged() {
        String oldEmail = newEmail();
        String phone = newPhone();
        UUID id = seedUser("CLIENT", oldEmail, true, phone, PASSWORD);
        String token = accessToken(oldEmail);
        String code = mailedResetCode(oldEmail);
        jdbcTemplate.update("UPDATE users SET password_reset_failed_total = 4 WHERE id = ?", id);
        String newEmail = newEmail();

        changeEmail(token, newEmail);

        for (String identifier : new String[] {newEmail, phone}) {
            ResponseEntity<String> late = post("/api/v1/auth/verify-password-reset-otp",
                    Map.of("identifier", identifier, "code", code));
            assertThat(late.getStatusCode()).as(late.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT password_reset_code_hash FROM users WHERE id = ?", String.class, id)).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT password_reset_failed_total FROM users WHERE id = ?", Integer.class, id))
                .as("cumulative lockout kept (the two late tries add to it)").isGreaterThanOrEqualTo(4);
    }

    @Test
    void should_killResetTicketIssuedForOldAddress_when_emailChanged() throws Exception {
        String oldEmail = newEmail();
        seedUser("CLIENT", oldEmail, true, newPhone(), PASSWORD);
        String token = accessToken(oldEmail);
        ResponseEntity<String> verified = post("/api/v1/auth/verify-password-reset-otp",
                Map.of("identifier", oldEmail, "code", mailedResetCode(oldEmail)));
        String ticket = json(verified).at("/data/resetTicket").asText();
        assertThat(ticket).isNotBlank();
        String newEmail = newEmail();

        changeEmail(token, newEmail);

        ResponseEntity<String> reset = post("/api/v1/auth/reset-password",
                Map.of("resetTicket", ticket, "newPassword", "N3w!Passw0rd#x"));
        assertThat(reset.getStatusCode()).as(reset.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(post(LOGIN_URL, Map.of("identifier", newEmail, "password", PASSWORD)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    // ── NTF-D15: business mail only to a CONFIRMED address ──────────────────────

    /** An independent master that registered by phone (no email), with one bookable service; returns its masters.id. */
    private UUID phoneOnlyMasterWithService(BookingTestFixtures fixtures, UUID userId) {
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0.00, 0, true, NOW(), NOW())",
                masterId, userId);
        fixtures.addWorkingHoursForEveryDay(masterId);
        return masterId;
    }

    private void clientBooks(BookingTestFixtures fixtures, String clientToken, UUID masterId, UUID masterServiceId,
                             int daysAhead) throws Exception {
        ZonedDateTime startsAt = ZonedDateTime.now(TimeZones.KYIV).plusDays(daysAhead)
                .withHour(12).withMinute(0).withSecond(0).withNano(0);
        String body = objectMapper.writeValueAsString(Map.of("masterId", masterId.toString(),
                "masterServiceId", masterServiceId.toString(), "startsAt", startsAt.toOffsetDateTime().toString()));
        ResponseEntity<String> created = restTemplate.exchange("/api/v1/bookings", HttpMethod.POST,
                new HttpEntity<>(body, fixtures.bearerHeaders(clientToken)), String.class);
        assertThat(created.getStatusCode()).as("body: %s", created.getBody()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("NTF-D15: a provider's booking email never goes to a pending address, only to the one confirmed later")
    void should_mailBookingOnlyToConfirmedEmail_when_providerAddsEmailMidway() throws Exception {
        var fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        String phone = newPhone();
        UUID providerId = seedUser("INDEPENDENT_MASTER", null, false, phone, null);
        UUID masterId = phoneOnlyMasterWithService(fixtures, providerId);
        UUID masterServiceId = fixtures.createIndependentMasterService(masterId);
        String clientEmail = newEmail();
        fixtures.createUser(clientEmail, "CLIENT", null);
        String clientToken = fixtures.tokenFor(clientEmail);
        String providerToken = accessToken(phone);
        String email = newEmail();
        postAs(providerToken, REQUEST_URL, Map.of("email", email));

        clientBooks(fixtures, clientToken, masterId, masterServiceId, 2);
        drainWorker.drain();

        verify(emailNotificationService).sendNewBookingEmail(isNull(), any(BookingVisit.class));
        verify(emailNotificationService, never()).sendNewBookingEmail(eq(email), any(BookingVisit.class));

        postAs(providerToken, VERIFY_URL, Map.of("email", email, "code", mailedCodeTo(email), "currentPassword", PASSWORD));
        clientBooks(fixtures, clientToken, masterId, masterServiceId, 3);
        drainWorker.drain();

        verify(emailNotificationService).sendNewBookingEmail(eq(email), any(BookingVisit.class));
    }

    @Test
    @DisplayName("10 wrong passwords on the phone-change path lock the email verify too: the right code and password are refused")
    void should_refuseRightPasswordAndCode_when_accountLockedByPhonePathFailures() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String email = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", email));
        for (int i = 0; i < 10; i++) {
            postAs(token, "/api/v1/users/me/phone/otp/verify",
                    Map.of("phone", newPhone(), "code", "123456", "currentPassword", "Wr0ng!Passw0rd#"));
        }

        ResponseEntity<String> verified = postAs(token, VERIFY_URL,
                Map.of("email", email, "code", mailedCodeTo(email), "currentPassword", PASSWORD));

        assertThat(verified.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(verified).at("/data/code").asText()).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(emailRow(id).get("email")).isNull();
        assertThat(securityNotices(id)).isZero();
    }

    @Test
    @DisplayName("an email notice keeps showing the address of that change after the email is changed again")
    void should_keepMaskedValueOfThatChange_when_emailChangedAgain() {
        String phone = newPhone();
        UUID id = seedUser("CLIENT", null, false, phone, null);
        String token = accessToken(phone);
        String first = newEmail();
        String second = newEmail();
        postAs(token, REQUEST_URL, Map.of("email", first));
        postAs(token, VERIFY_URL, Map.of("email", first, "code", mailedCodeTo(first), "currentPassword", PASSWORD));
        // two changes inside one second share the TYPE:<user>:<epoch s> dedup key; move the first one aside
        jdbcTemplate.update("UPDATE in_app_notification SET dedup_key = type || ':' || recipient_user_id || ':1' "
                + "WHERE recipient_user_id = ?", id);
        passCooldown(id);
        postAs(token, REQUEST_URL, Map.of("email", second));

        ResponseEntity<String> verified = postAs(token, VERIFY_URL,
                Map.of("email", second, "code", mailedCodeTo(second), "currentPassword", PASSWORD));

        assertThat(verified.getStatusCode()).as("body: %s", verified.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(jdbcTemplate.queryForList("SELECT masked_contact FROM in_app_notification "
                        + "WHERE recipient_user_id = ? AND type = 'SECURITY_EMAIL_CHANGED'", String.class, id))
                .containsExactlyInAnyOrder(ContactMask.email(first), ContactMask.email(second));
        var feed = json(exchangeAs(token, HttpMethod.GET, "/api/v1/notifications", null));
        assertThat(feed.findValuesAsString("maskedContact")).as("feed: %s", feed)
                .containsExactlyInAnyOrder(ContactMask.email(first), ContactMask.email(second));
    }
}
