package com.beautica.auth.social;

import com.beautica.notification.inapp.push.PushTestSupport;
import com.beautica.notification.service.ContactChangeKind;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@TestPropertySource(properties = "FIREBASE_ENABLED=true")
@Import(PushTestSupport.class)
@DisplayName("Settings link of Google — the Gmail becomes the notifications email (B689 D4/D5/D6)")
class SettingsLinkEmailAdoptionIT extends AbstractAppleIT {

    @Autowired
    private MeterRegistry meterRegistry;

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private ResponseEntity<String> linkWith(Account account, String email) {
        String token = googleToken().claim("email", email).claim("nonce", UUID.randomUUID().toString()).rs256();
        return link(account.accessToken(), token, FIXTURE_PASSWORD, null);
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap(
                "SELECT email, email_verified, email_source, manual_email FROM users WHERE id = ?", id);
    }

    private int feedRows(UUID id, String type) {
        return count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? AND type = ?", id, type);
    }

    private static List<String> keys(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private double counter(String outcome, String reason) {
        var counter = meterRegistry.find("provider_email.adoption").tags("mode", "SETTINGS_LINK", "provider", "GOOGLE",
                "outcome", outcome, "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("a link adds the email to an account without one")
    void should_addEmail_when_accountHasNone() {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        Account account = new Account(id, accessToken(phone), null, null);

        ResponseEntity<String> response = linkWith(account, gmail());

        assertThat(data(response).at("/emailOutcome").asText()).isEqualTo("ADOPTED");
        assertThat(feedRows(id, "SECURITY_IDENTITY_LINKED")).isOne();
        assertThat(feedRows(id, "SECURITY_EMAIL_CHANGED")).isOne();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a link replaces the email and mails only the previous address")
    void should_replaceEmail_andMailOnlyThePreviousAddress() {
        Account account = passwordAccount("CLIENT");
        String email = gmail();
        double before = counter("ADOPTED", "REPLACED");
        assertThat(data(me(account.accessToken())).at("/email").asText()).as("warm cache").isEqualTo(account.email());

        ResponseEntity<String> response = linkWith(account, email);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        assertThat(data(response).at("/emailOutcome").asText()).isEqualTo("ADOPTED");
        assertThat(user(account.id())).containsEntry("email", email).containsEntry("email_verified", true)
                .containsEntry("manual_email", account.email());
        JsonNode profile = data(me(account.accessToken()));
        assertThat(profile.at("/email").asText()).isEqualTo(email);
        assertThat(profile.at("/emailManagedBy").asText()).isEqualTo("GOOGLE");
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(account.email()), eq(ContactChangeKind.EMAIL), any());
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(account.email()), eq(ContactChangeKind.IDENTITY_LINKED), any(), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(eq(email), any(), any());
        verify(emailNotificationService, never()).sendContactChangedEmail(eq(email), any(), any(), any());
        assertThat(counter("ADOPTED", "REPLACED") - before).isEqualTo(1);
        forgotTicket(email, null, true);
    }

    @Test
    @DisplayName("a mixed-case token email is stored in lower case")
    void should_storeLowerCase_when_tokenEmailIsMixedCase() {
        Account account = passwordAccount("CLIENT");
        String local = "A.B" + UUID.randomUUID().toString().substring(0, 8);

        linkWith(account, local + "@Gmail.com");

        assertThat(user(account.id())).containsEntry("email", local.toLowerCase(java.util.Locale.ROOT) + "@gmail.com");
    }

    @Test
    @DisplayName("an own email equal to the Gmail address is claimed")
    void should_claim_when_ownEmailEqualsGmail() {
        String email = gmail();
        UUID id = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        Account account = new Account(id, accessToken(email), null, email);

        ResponseEntity<String> response = linkWith(account, email);

        assertThat(data(response).at("/emailOutcome").asText()).isEqualTo("ADOPTED");
        assertThat(data(me(account.accessToken())).at("/emailManagedBy").asText()).isEqualTo("GOOGLE");
        assertThat(feedRows(id, "SECURITY_EMAIL_CHANGED")).isZero();
        verify(emailNotificationService, never()).sendContactChangedEmail(any(), any(), any());
    }

    @Test
    @DisplayName("a taken or unqualified address answers UNCHANGED with the same keys")
    void should_answerUnchanged_withTheSameKeys_when_takenOrNotEligible() {
        String taken = gmail();
        seedAccount("CLIENT", taken, true, null, FIXTURE_PASSWORD);
        Account first = passwordAccount("CLIENT");
        Account second = passwordAccount("CLIENT");
        double before = counter("UNCHANGED", "TAKEN");

        JsonNode takenBody = data(linkWith(first, taken));
        JsonNode otherBody = data(linkWith(second, "o-" + UUID.randomUUID() + "@salon.ua"));

        assertThat(takenBody.at("/emailOutcome").asText()).isEqualTo("UNCHANGED");
        assertThat(otherBody.at("/emailOutcome").asText()).isEqualTo("UNCHANGED");
        assertThat(keys(takenBody)).containsExactly("provider", "email", "linkedAt", "emailOutcome")
                .isEqualTo(keys(otherBody));
        assertThat(user(first.id())).containsEntry("email", first.email()).containsEntry("email_source", null);
        assertThat(data(me(first.accessToken())).at("/emailManagedBy").isNull()).isTrue();
        assertThat(counter("UNCHANGED", "TAKEN") - before).isEqualTo(1);
    }

    @Test
    @DisplayName("the identities list always answers UNCHANGED")
    void should_alwaysAnswerUnchanged_inTheIdentitiesList() {
        Account account = passwordAccount("CLIENT");
        linkWith(account, gmail());

        JsonNode rows = data(list(account.accessToken()));

        assertThat(rows.get(0).at("/emailOutcome").asText()).isEqualTo("UNCHANGED");
    }

    @Test
    @DisplayName("a passwordless account stepping up with Apple adopts and notifies the previous address")
    void should_adoptAndNotifyPreviousAddress_when_passwordlessAccountStepsUpWithApple() {
        String own = newEmail();
        UUID id = seedAccount("CLIENT", own, true, newPhone(), null);
        String sub = "a-" + UUID.randomUUID();
        linkAppleIdentityWithToken(id, sub, CLIENT_ID, REFRESH_TOKEN, clock.instant());
        clock.advance(java.time.Duration.ofSeconds(1));
        String token = data(appleSignInOf(sub, CLIENT_ID, REFRESH_TOKEN)).at("/auth/accessToken").asText();
        String google = gmail();
        String nonce = issueNonce();
        Map<String, String> reauth = Map.of("provider", "APPLE",
                "token", appleToken(sub, nonce).rs256(), "rawNonce", nonce);

        ResponseEntity<String> response = link(token,
                googleToken().claim("email", google).rs256(), null, reauth);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        assertThat(data(response).at("/emailOutcome").asText()).isEqualTo("ADOPTED");
        assertThat(user(id)).containsEntry("email", google).containsEntry("manual_email", own);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(own), eq(ContactChangeKind.EMAIL), any());
    }

    @Test
    @DisplayName("a replaced email queues one push per notice")
    void should_enqueueOnePushPerNotice_when_emailReplaced() {
        Account account = passwordAccount("CLIENT");
        PushTestSupport.registerAndroidDevice(jdbcTemplate, account.id(), "fcm-" + UUID.randomUUID());

        linkWith(account, gmail());

        assertThat(count("SELECT count(*) FROM notification_outbox o JOIN in_app_notification n "
                + "ON n.id = o.aggregate_id WHERE o.event_type = 'INAPP_PUSH' AND n.recipient_user_id = ? "
                + "AND n.type = 'SECURITY_EMAIL_CHANGED'", account.id())).isOne();
    }
}
