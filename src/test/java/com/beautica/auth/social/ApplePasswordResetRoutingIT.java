package com.beautica.auth.social;

import com.beautica.auth.appcheck.AppCheckGuard;
import com.beautica.common.exception.IdentityException;
import com.beautica.notification.inapp.push.PushTestSupport;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.support.RepositorySpies;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@TestPropertySource(properties = "FIREBASE_ENABLED=true")
@Import(PushTestSupport.class)
@DisplayName("Apple-managed accounts reset by SMS on the phone paths (B689 D20)")
class ApplePasswordResetRoutingIT extends AbstractAppleIT {

    @MockitoSpyBean
    private AppCheckGuard appCheckGuard;
    @MockitoSpyBean
    private UserRepository userRepository;

    private record Managed(UUID id, String phone, String email, String sub) {
    }

    /** A password account whose confirmed email is the Apple relay, verified phone. */
    private Managed appleManaged() {
        String relay = "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", relay, true, phone, FIXTURE_PASSWORD);
        String sub = "a-" + UUID.randomUUID();
        linkAppleIdentity(id, sub, relay, false, clock.instant());
        jdbcTemplate.update("UPDATE users SET email_source = 'APPLE' WHERE id = ?", id);
        return new Managed(id, phone, relay, sub);
    }

    private void failAppCheck() {
        doThrow(new IdentityException(IdentityException.Code.APP_CHECK_FAILED))
                .when(appCheckGuard).checkCurrentRequest();
    }

    private ResponseEntity<String> forgot(String identifier) {
        return post(FORGOT_URL, Map.of("identifier", identifier));
    }

    private ResponseEntity<String> verifyOtp(String identifier, String code) {
        return post(VERIFY_OTP_URL, Map.of("identifier", identifier, "code", code));
    }

    private void assertEmailedNothing() {
        verify(emailNotificationService, never()).sendPasswordResetOtpEmail(any(User.class), anyString());
    }

    private int otpRows(String phone) {
        return count("SELECT count(*) FROM phone_otps WHERE phone = ?", phone);
    }

    @Test
    @DisplayName("reset by phone sends the code by SMS and the notice by mail")
    void should_sendSmsAndNotifyByMail_when_resetByPhone() {
        Managed account = appleManaged();
        PushTestSupport.registerAndroidDevice(jdbcTemplate, account.id(), "fcm-" + UUID.randomUUID());

        String ticket = forgotTicket(account.phone(), account.phone(), false);
        assertEmailedNothing();
        ResponseEntity<String> reset = resetPassword(ticket, NEW_PASSWORD);

        assertThat200(reset);
        assertThat(smsCountTo(account.phone())).isOne();
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_PASSWORD_RESET'", account.id())).isOne();
        assertThat(count("SELECT count(*) FROM notification_outbox o JOIN in_app_notification n "
                + "ON n.id = o.aggregate_id WHERE o.event_type = 'INAPP_PUSH' AND n.recipient_user_id = ? "
                + "AND n.type = 'SECURITY_PASSWORD_RESET'", account.id())).isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(account.email()), eq(ContactChangeKind.PASSWORD), any());
    }

    @Test
    @DisplayName("reset by phone without App Check is 403 and sends nothing")
    void should_answer403AndSendNothing_when_resetByPhoneWithoutAppCheck() {
        Managed account = appleManaged();
        failAppCheck();

        ResponseEntity<String> response = forgot(account.phone());

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(smsCountTo(account.phone())).isZero();
        assertEmailedNothing();
    }

    @Test
    @DisplayName("reset by email mails the code only, without App Check")
    void should_mailOnlyWithoutAppCheck_when_resetByEmail() {
        Managed account = appleManaged();
        failAppCheck();

        assertThat200(forgot(account.email()));
        String code = resetCode(account.phone(), true);

        assertThat(smsCountTo(account.phone())).isZero();
        assertThat(otpRows(account.phone())).isZero();
        assertThat200(verifyOtp(account.email(), code));
    }

    @Test
    @DisplayName("with both codes pending, each verifies only with its own identifier")
    void should_verifyEachCodeOnlyByItsOwnIdentifier_when_bothPending() {
        Managed account = appleManaged();
        assertThat200(forgot(account.email()));
        String emailed = resetCode(account.phone(), true);
        assertThat200(forgot(account.phone()));
        String sms = lastCodeSentTo(account.phone());

        assertThat(verifyOtp(account.phone(), emailed).getStatusCode().value()).isEqualTo(400);
        assertThat(verifyOtp(account.email(), sms).getStatusCode().value()).isEqualTo(400);
        assertThat(jdbcTemplate.queryForObject("SELECT password_reset_failed_total FROM users WHERE id = ?",
                Integer.class, account.id())).isEqualTo(2);
        assertThat200(verifyOtp(account.phone(), sms));
        assertThat200(verifyOtp(account.email(), emailed));
    }

    @Test
    @DisplayName("a reset through the SMS code kills the pending emailed code")
    void should_killEmailedCode_when_resetThroughSmsCode() {
        Managed account = appleManaged();
        assertThat200(forgot(account.email()));
        String emailed = resetCode(account.phone(), true);
        String ticket = forgotTicket(account.phone(), account.phone(), false);

        assertThat200(resetPassword(ticket, NEW_PASSWORD));

        ResponseEntity<String> late = verifyOtp(account.email(), emailed);
        assertThat(late.getStatusCode().value()).as(late.getBody()).isEqualTo(400);
        assertThat(errorCode(json(late))).isEqualTo("CODE_EXPIRED");
    }

    @Test
    @DisplayName("change password sends the code by SMS, under App Check and the cooldown")
    void should_sendChangePasswordCodeBySmsUnderAppCheckAndCooldown_when_appleManaged() {
        Managed account = appleManaged();
        String token = accessToken(account.phone());
        failAppCheck();
        assertThat(postAs(token, CHANGE_OTP_URL, Map.of()).getStatusCode().value()).isEqualTo(403);
        assertThat(smsCountTo(account.phone())).isZero();
        org.mockito.Mockito.doNothing().when(appCheckGuard).checkCurrentRequest();

        ResponseEntity<String> sent = postAs(token, CHANGE_OTP_URL, Map.of());
        ResponseEntity<String> again = postAs(token, CHANGE_OTP_URL, Map.of());

        assertThat(sent.getStatusCode().is2xxSuccessful()).as(sent.getBody()).isTrue();
        assertThat(again.getStatusCode().value()).isEqualTo(429);
        assertThat(again.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(jdbcTemplate.queryForObject("SELECT password_reset_sms_sent_at FROM users WHERE id = ?",
                java.sql.Timestamp.class, account.id())).isNotNull();
        verifyResetCode(account.phone(), lastCodeSentTo(account.phone()));
        assertEmailedNothing();
    }

    @Test
    @DisplayName("App Check is re-checked under the lock when the account became Apple-managed after the pre-read")
    void should_checkAppCheckAfterTheLock_when_accountBecameAppleManagedAfterThePreRead() {
        String email = newEmail();
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", email, true, phone, FIXTURE_PASSWORD);
        String token = accessToken(email);
        doAnswer(invocation -> {
            Object answer = RepositorySpies.passThrough(userRepository, invocation);
            jdbcTemplate.update("UPDATE users SET email_source = 'APPLE' WHERE id = ?", id);
            return answer;
        }).when(userRepository).findPasswordResetSmsBranchById(id);
        failAppCheck();

        ResponseEntity<String> response = postAs(token, CHANGE_OTP_URL, Map.of());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(403);
        assertThat(smsCountTo(phone)).isZero();
    }

    @Test
    @DisplayName("a Google-managed or plain confirmed email keeps the email channel")
    void should_useTheEmailChannel_when_googleManagedOrPlainConfirmedEmail() {
        for (String source : new String[] {"GOOGLE", null}) {
            String email = newEmail();
            String phone = newPhone();
            UUID id = seedAccount("CLIENT", email, true, phone, FIXTURE_PASSWORD);
            jdbcTemplate.update("UPDATE users SET email_source = ? WHERE id = ?", source, id);
            org.mockito.Mockito.clearInvocations(emailNotificationService);

            assertThat200(forgot(phone));
            String code = resetCode(phone, true);

            assertThat200(verifyOtp(phone, code));
            assertThat(smsCountTo(phone)).isZero();
            org.mockito.Mockito.clearInvocations(emailNotificationService);
            assertThat(postAs(accessToken(email), CHANGE_OTP_URL, Map.of()).getStatusCode().is2xxSuccessful())
                    .isTrue();
            assertThat200(verifyOtp(phone, resetCode(phone, true)));
            assertThat(smsCountTo(phone)).isZero();
        }
    }

    @Test
    @DisplayName("after Apple is unlinked the restored address is mailed")
    void should_mailTheRestoredAddress_when_appleReleased() {
        Managed account = appleManaged();
        String own = newEmail();
        jdbcTemplate.update("UPDATE users SET manual_email = ? WHERE id = ?", own, account.id());
        assertThat200(unlink(accessToken(account.phone()), "APPLE", FIXTURE_PASSWORD, null));

        assertThat200(forgot(account.phone()));

        org.mockito.ArgumentCaptor<User> mailed = org.mockito.ArgumentCaptor.forClass(User.class);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendPasswordResetOtpEmail(mailed.capture(), anyString());
        assertThat(mailed.getValue().getEmail()).isEqualTo(own);
        assertThat(smsCountTo(account.phone())).isZero();
    }
}
