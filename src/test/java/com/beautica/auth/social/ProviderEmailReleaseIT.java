package com.beautica.auth.social;

import com.beautica.notification.service.ContactChangeKind;
import com.beautica.support.RepositorySpies;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@DisplayName("Unlink of the managing provider — the own email comes back (B689 D18)")
class ProviderEmailReleaseIT extends AbstractAppleIT {

    @MockitoSpyBean
    private SocialProviderGate gate;
    @MockitoSpyBean
    private ContactChangeNotifier notifier;
    @MockitoSpyBean
    private UserRepository userRepository;
    @MockitoSpyBean
    private ProviderEmailAdopter adopter;

    @Autowired
    private DataSource dataSource;

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap(
                "SELECT email, email_verified, email_source, manual_email FROM users WHERE id = ?", id);
    }

    /** A password account with Google Y linked through the API (so Y is adopted), one second after sign-in. */
    private Account adopted(String email) {
        Account account = passwordAccount("CLIENT");
        linkGmail(account, email);
        return account;
    }

    private void linkGmail(Account account, String email) {
        String token = googleToken().claim("email", email).claim("nonce", UUID.randomUUID().toString()).rs256();
        ResponseEntity<String> response = link(account.accessToken(), token, FIXTURE_PASSWORD, null);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));
    }

    private Account phoneAccount(String email) {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", email, email != null, phone, FIXTURE_PASSWORD);
        return new Account(id, accessToken(phone), null, phone);
    }

    private ResponseEntity<String> unlinked(Account account, String provider) {
        ResponseEntity<String> response = unlink(account.accessToken(), provider, FIXTURE_PASSWORD, null);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        return response;
    }

    @Test
    @DisplayName("unlink restores the user's own email")
    void should_restoreOwnEmail_when_unlinked() {
        String provider = gmail();
        Account account = adopted(provider);

        ResponseEntity<String> response = unlinked(account, "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_verified", true)
                .containsEntry("email_source", null).containsEntry("manual_email", null);
        assertThat(data(response).at("/email").asText()).isEqualTo(account.email());
        assertThat(data(me(data(response).at("/accessToken").asText())).at("/emailManagedBy").isNull()).isTrue();
        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(401);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(provider), eq(ContactChangeKind.EMAIL), any());
    }

    @Test
    @DisplayName("unlink removes the email when there was none before")
    void should_removeEmail_when_thereWasNone() {
        Account account = phoneAccount(null);
        String provider = gmail();
        linkGmail(account, provider);

        ResponseEntity<String> response = unlinked(account, "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", null).containsEntry("email_verified", false)
                .containsEntry("email_source", null);
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_EMAIL_CHANGED' AND masked_contact IS NULL", account.id())).isOne();
        verify(notifier).emailRemoved(account.id(), provider);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(provider, ContactChangeKind.EMAIL, null);
        assertThat(feed(data(response).at("/accessToken").asText()))
                .filteredOn(row -> "SECURITY_EMAIL_CHANGED".equals(row.at("/type").asText())
                        && row.at("/params/maskedContact").isNull())
                .singleElement()
                .satisfies(row -> assertThat(row.at("/params").isNull()).isFalse());
        assertThat(post(FORGOT_URL, Map.of("identifier", account.email())).getStatusCode().value()).isEqualTo(200);
        assertThat(lastCodeSentTo(account.email())).matches("\\d{6}");
    }

    @Test
    @DisplayName("a parked address taken meanwhile leaves the account without an email")
    void should_leaveNoEmail_when_parkedAddressTakenMeanwhile() {
        String own = newEmail();
        Account account = phoneAccount(own);
        linkGmail(account, gmail());
        seedAccount("CLIENT", own, false, newPhone(), FIXTURE_PASSWORD);

        unlinked(account, "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", null).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("unlinking Apple then Google falls back to Google, then restores")
    void should_fallBackToGoogle_thenRestore_when_appleThenGoogleUnlinked() {
        String google = gmail();
        Account account = adopted(google);
        String relay = "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = now() WHERE id = ?",
                newPhone(), account.id());
        linkAppleIdentity(account.id(), "a-" + UUID.randomUUID(), relay, false, clock.instant());
        adopter.adopt(account.id(), SocialProvider.APPLE, ProviderEmailAdopter.Mode.SETTINGS_LINK);
        assertThat(user(account.id())).containsEntry("email", relay).containsEntry("email_source", "APPLE");
        clock.advance(Duration.ofSeconds(1));

        String token = data(unlinked(account, "APPLE")).at("/accessToken").asText();

        assertThat(user(account.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE")
                .containsEntry("manual_email", account.email());

        clock.advance(Duration.ofSeconds(1));
        unlinked(new Account(account.id(), token, null, account.email()), "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("an adopted email is still released after the flag is switched off")
    void should_stillRelease_when_adoptionFlagOffAfterwards() {
        Account account = adopted(gmail());
        doReturn(false).when(gate).isEmailAdoptionEnabled(any());

        unlinked(account, "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("unlinking an unmanaged account adopts the remaining provider")
    void should_adoptTheRemainingProvider_when_unmanagedUnlink() {
        doReturn(false).when(gate).isEmailAdoptionEnabled(any());
        String google = gmail();
        Account account = adopted(google);
        linkAppleIdentity(account.id(), "a-" + UUID.randomUUID(), "real@icloud.com", false, clock.instant());
        doReturn(true).when(gate).isEmailAdoptionEnabled(any());

        unlinked(account, "APPLE");

        assertThat(user(account.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE")
                .containsEntry("manual_email", account.email());
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(eq(account.email()), eq(ContactChangeKind.EMAIL), any());
    }

    @Test
    @DisplayName("a failing release notice rolls the unlink back")
    void should_rollTheUnlinkBack_when_theReleaseNoticeFails() {
        Account account = adopted(gmail());
        // Stub the target: stubbing through the MANDATORY proxy would itself need a transaction.
        ContactChangeNotifier target = AopTestUtils.getUltimateTargetObject(notifier);
        doThrow(new IllegalStateException("boom")).when(target).emailChanged(any(), any(), any());

        ResponseEntity<String> response = unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).doesNotContain("boom");
        assertThat(identityCount(account.id())).isOne();
        assertThat(user(account.id())).containsEntry("email_source", "GOOGLE");
    }

    @Test
    @DisplayName("a restore target claimed concurrently answers 409, then the retry removes the email")
    void should_answer409_thenRemoveEmail_when_restoreTargetClaimedConcurrently() throws Exception {
        String own = newEmail();
        Account account = phoneAccount(own);
        linkGmail(account, gmail());
        UUID other = seedAccount("CLIENT", null, false, newPhone(), FIXTURE_PASSWORD);

        CompletableFuture<ResponseEntity<String>> racing;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement update = holder.prepareStatement("UPDATE users SET email = ? WHERE id = ?")) {
                update.setString(1, own);
                update.setObject(2, other);
                update.executeUpdate();
            }
            racing = CompletableFuture.supplyAsync(
                    () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null));
            awaitBlockedOnLock();
            holder.commit();
        }
        ResponseEntity<String> first = racing.get(10, TimeUnit.SECONDS);

        assertThat(first.getStatusCode().value()).as(first.getBody()).isEqualTo(409);
        assertThat(identityCount(account.id())).isOne();
        unlinked(account, "GOOGLE");
        assertThat(user(account.id())).containsEntry("email", null);
    }

    // ── Apple events, ordering, blocked identity ────────────────────────────

    /** A password account (X, verified phone) whose email Apple manages through the relay R. */
    private record AppleManaged(Account account, String sub, String relay) {
    }

    private AppleManaged appleManaged() {
        Account account = passwordAccount("CLIENT");
        givePhone(account.id());
        String sub = "a-" + UUID.randomUUID();
        String relay = "r-" + UUID.randomUUID() + "@privaterelay.appleid.com";
        linkAppleIdentity(account.id(), sub, relay, false, clock.instant());
        adopter.adopt(account.id(), SocialProvider.APPLE, ProviderEmailAdopter.Mode.SETTINGS_LINK);
        assertThat(user(account.id())).containsEntry("email", relay).containsEntry("email_source", "APPLE");
        clock.advance(Duration.ofSeconds(1));
        return new AppleManaged(account, sub, relay);
    }

    private void givePhone(UUID id) {
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = now() WHERE id = ?",
                newPhone(), id);
    }

    private void event(String type, String sub, Object eventTime) {
        assertThat200(notify(notification(type, sub, eventTime).rs256()));
    }

    private Map<String, Object> relayRow(String sub) {
        return jdbcTemplate.queryForMap("SELECT email_relay_disabled, email_relay_event_at FROM user_identity "
                + "WHERE provider = 'APPLE' AND subject = ?", sub);
    }

    private int processedEvents() {
        return count("SELECT count(*) FROM auth_replay_guard WHERE kind = 'APPLE_EVENT'");
    }

    @Test
    @DisplayName("unlinking a claimed email keeps the address and sends no email notice")
    void should_keepTheAddressAndSendNoEmailNotice_when_claimedEmailIsUnlinked() {
        Account account = passwordAccount("CLIENT");
        String own = "x-" + UUID.randomUUID() + "@gmail.com";
        jdbcTemplate.update("UPDATE users SET email = ? WHERE id = ?", own, account.id());
        linkGmail(account, own);
        assertThat(user(account.id())).containsEntry("email_source", "GOOGLE").containsEntry("manual_email", own);

        unlinked(account, "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", own).containsEntry("email_verified", true)
                .containsEntry("email_source", null);
        verify(emailNotificationService, timeout(MAIL_WAIT_MS)).sendContactChangedEmail(
                eq(own), eq(ContactChangeKind.IDENTITY_UNLINKED), any(), any());
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_EMAIL_CHANGED'", account.id())).isZero();
        verify(notifier, never()).emailChanged(any(), any(), any());
        verify(notifier, never()).emailRemoved(any(), any());
    }

    @Test
    @DisplayName("relay disabled then enabled releases and adopts again")
    void should_followRelayEvents_when_appleDisabledThenEnabled() {
        AppleManaged apple = appleManaged();

        event("email-disabled", apple.sub(), clock.millis());
        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email())
                .containsEntry("email_source", null);

        clock.advance(Duration.ofSeconds(1));
        event("email-enabled", apple.sub(), clock.millis());
        assertThat(user(apple.account().id())).containsEntry("email", apple.relay())
                .containsEntry("email_source", "APPLE").containsEntry("manual_email", apple.account().email());
    }

    @Test
    @DisplayName("revoked Apple consent restores the own email and ends the sessions")
    void should_restoreOwnEmailAndEndSessions_when_appleConsentRevoked() {
        AppleManaged apple = appleManaged();

        event("consent-revoked", apple.sub(), clock.millis());

        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email())
                .containsEntry("email_source", null).containsEntry("manual_email", null);
        assertThat(refreshTokenRows(apple.account().id())).isZero();
        assertThat(identityCount(apple.account().id())).isZero();
    }

    @Test
    @DisplayName("relay enabled without a verified phone leaves the own email")
    void should_leaveOwnEmail_when_relayEnabledWithoutVerifiedPhone() {
        Account account = passwordAccount("CLIENT");
        String sub = "a-" + UUID.randomUUID();
        linkAppleIdentity(account.id(), sub, "r-" + UUID.randomUUID() + "@privaterelay.appleid.com", false,
                clock.instant());

        event("email-enabled", sub, clock.millis());

        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("stale and equal relay events are ignored")
    void should_ignoreStaleAndEqualEvents_when_disableApplied() {
        AppleManaged apple = appleManaged();
        long t2 = clock.millis();
        event("email-disabled", apple.sub(), t2);
        int processed = processedEvents();

        event("email-enabled", apple.sub(), t2 - 1_000);
        event("email-enabled", apple.sub(), t2);

        assertThat(relayRow(apple.sub())).containsEntry("email_relay_disabled", true);
        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email());
        assertThat(processedEvents()).isEqualTo(processed + 2);
    }

    @Test
    @DisplayName("a later disable after an enable ends on the own email")
    void should_endOnOwnEmail_when_laterDisableFollowsEnable() {
        AppleManaged apple = appleManaged();
        long t1 = clock.millis();

        event("email-enabled", apple.sub(), t1);
        event("email-disabled", apple.sub(), String.valueOf(t1 + 1_000));

        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email());
        assertThat(relayRow(apple.sub()).get("email_relay_event_at"))
                .isEqualTo(java.sql.Timestamp.from(java.time.Instant.ofEpochMilli(t1 + 1_000)));
    }

    @Test
    @DisplayName("an unusable event time applies a disable and ignores an enable")
    void should_applyDisableAndIgnoreEnable_when_eventTimeUnusable() {
        AppleManaged apple = appleManaged();

        event("email-disabled", apple.sub(), "soon");

        assertThat(relayRow(apple.sub())).containsEntry("email_relay_disabled", true)
                .containsEntry("email_relay_event_at", null);
        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email());
        int processed = processedEvents();
        event("email-enabled", apple.sub(), null);
        assertThat(relayRow(apple.sub())).containsEntry("email_relay_disabled", true);
        assertThat(processedEvents()).isEqualTo(processed + 1);
    }

    @Test
    @DisplayName("two relay events queued on the users row keep the later one")
    void should_keepTheLaterEvent_when_twoRelayEventsQueueOnTheUserRow() throws Exception {
        AppleManaged apple = appleManaged();
        long t2 = clock.millis();
        String disable = notification("email-disabled", apple.sub(), t2).rs256();
        String enable = notification("email-enabled", apple.sub(), t2 - 1_000).rs256();

        CompletableFuture<ResponseEntity<String>> first;
        CompletableFuture<ResponseEntity<String>> second;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, apple.account().id());
                lock.executeQuery();
            }
            first = CompletableFuture.supplyAsync(() -> notify(disable));
            awaitWaiters(1);
            second = CompletableFuture.supplyAsync(() -> notify(enable));
            awaitWaiters(2);
            holder.commit();
        }
        assertThat200(first.get(10, TimeUnit.SECONDS));
        assertThat200(second.get(10, TimeUnit.SECONDS));

        assertThat(relayRow(apple.sub())).containsEntry("email_relay_disabled", true)
                .containsEntry("email_relay_event_at",
                        java.sql.Timestamp.from(java.time.Instant.ofEpochMilli(t2)));
        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email());
    }

    @Test
    @DisplayName("a restore target taken between check and write is retried once and the email removed")
    void should_retryOnceAndRemoveEmail_when_restoreTargetTakenBetweenCheckAndWrite() {
        AppleManaged apple = appleManaged();
        String own = apple.account().email();
        doAnswer(invocation -> {
            insertAccountOnItsOwnConnection(own);
            return false;
        }).doAnswer(invocation -> RepositorySpies.passThrough(userRepository, invocation))
                .when(userRepository).existsByEmailOnOtherUser(eq(own), any());

        event("email-disabled", apple.sub(), clock.millis());

        assertThat(user(apple.account().id())).containsEntry("email", null).containsEntry("email_source", null);
        assertThat(relayRow(apple.sub())).containsEntry("email_relay_disabled", true);
    }

    @Test
    @DisplayName("another exception during an event is not retried")
    void should_notRetry_when_anotherExceptionHitsTheEvent() {
        AppleManaged apple = appleManaged();
        ContactChangeNotifier target = AopTestUtils.getUltimateTargetObject(notifier);
        doThrow(new IllegalStateException("boom")).when(target).emailChanged(any(), any(), any());
        int processed = processedEvents();

        ResponseEntity<String> response = notify(
                notification("email-disabled", apple.sub(), clock.millis()).rs256());

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        verify(target, times(1)).emailChanged(eq(apple.account().id()), eq(apple.relay()), any());
        assertThat(processedEvents()).isEqualTo(processed);
        assertThat(user(apple.account().id())).containsEntry("email", apple.relay());
    }

    private void insertAccountOnItsOwnConnection(String email) throws java.sql.SQLException {
        try (Connection own = dataSource.getConnection();
             PreparedStatement insert = own.prepareStatement("INSERT INTO users (id, email, role, first_name, "
                     + "is_active, email_verified) VALUES (?, ?, 'CLIENT', 'Тест', true, false)")) {
            insert.setObject(1, UUID.randomUUID());
            insert.setString(2, email);
            insert.executeUpdate();
        }
    }

    /** Ten wrong link step-ups from ten networks: the account is over the aggregate cap, every session ended. */
    private void exhaustStepUp(Account account) {
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 10; i++) {
            linkFrom("198.18." + i + ".9", account.accessToken(), "unused", "Wr0ng!Passw0rd#");
        }
        clock.advance(Duration.ofSeconds(1));
    }

    private boolean blocked(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT email_adoption_blocked FROM user_identity "
                + "WHERE user_id = ? AND provider = 'GOOGLE'", Boolean.class, userId);
    }

    @Test
    @DisplayName("a blocked Google identity is never adopted until it is linked again")
    void should_neverAdoptBlockedGoogle_until_relinked() {
        AppleManaged apple = appleManaged();
        Account account = apple.account();
        exhaustStepUp(account);
        Account fresh = new Account(account.id(), accessToken(apple.relay()), null, apple.relay());
        String google = gmail();
        linkGmail(fresh, google);
        assertThat(blocked(account.id())).isTrue();
        assertThat(user(account.id())).containsEntry("email_source", "APPLE");

        unlinked(fresh, "APPLE");

        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_source", null);
        clock.advance(Duration.ofMinutes(16));
        String token = accessToken(account.email());
        Account later = new Account(account.id(), token, null, account.email());
        String afterUnlink = data(unlinked(later, "GOOGLE")).at("/accessToken").asText();
        clock.advance(Duration.ofSeconds(1));
        linkGmail(new Account(account.id(), afterUnlink, null, account.email()), google);
        assertThat(user(account.id())).containsEntry("email", google).containsEntry("email_source", "GOOGLE");
    }

    @Test
    @DisplayName("the refusal is stored when linked while locked with the flag off")
    void should_storeTheRefusal_when_linkedWhileLockedWithAdoptionFlagOff() {
        AppleManaged apple = appleManaged();
        exhaustStepUp(apple.account());
        String token = accessToken(apple.relay());
        doReturn(false).when(gate).isEmailAdoptionEnabled(SocialProvider.GOOGLE);
        Account fresh = new Account(apple.account().id(), token, null, apple.relay());
        linkGmail(fresh, gmail());
        assertThat(blocked(apple.account().id())).isTrue();
        doReturn(true).when(gate).isEmailAdoptionEnabled(SocialProvider.GOOGLE);

        unlinked(fresh, "APPLE");

        assertThat(user(apple.account().id())).containsEntry("email", apple.account().email())
                .containsEntry("email_source", null);
    }

    @Test
    @DisplayName("the refusal is stored when the adopter fails after the link")
    void should_storeTheRefusal_when_adopterFailsAfterTheLink() {
        Account account = passwordAccount("CLIENT");
        exhaustStepUp(account);
        String token = accessToken(account.email());
        ProviderEmailAdopter target = AopTestUtils.getUltimateTargetObject(adopter);
        doThrow(new IllegalStateException("boom")).when(target).adopt(any(), any(), any());

        link(token, googleToken().claim("email", gmail()).rs256(), FIXTURE_PASSWORD, null);

        assertThat(blocked(account.id())).isTrue();
    }

    @Test
    @DisplayName("an adopter failure after an Apple link keeps the link and queues no revocation")
    void should_keepTheLinkAndQueueNoRevocation_when_adopterThrowsAfterAppleLink() {
        Account account = passwordAccount("CLIENT");
        ProviderEmailAdopter target = AopTestUtils.getUltimateTargetObject(adopter);
        doThrow(new IllegalStateException("boom")).when(target).adopt(any(), any(), any());

        ResponseEntity<String> response = linkApple(account.accessToken(), "a-" + UUID.randomUUID(), CLIENT_ID,
                REFRESH_TOKEN, FIXTURE_PASSWORD);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(500);
        assertThat(identityCount(account.id())).isOne();
        assertThat(queueSize()).isZero();
    }

    @Test
    @DisplayName("unlink restores the address an attacker had set before linking")
    void should_restoreTheAddressParkedByAttacker_when_attackerChangedEmailFirst() {
        Account account = passwordAccount("CLIENT");
        String attackerMailbox = newEmail();
        assertThat(postAs(account.accessToken(), ME_URL + "/email/request-code", Map.of("email", attackerMailbox))
                .getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> verified = postAs(account.accessToken(), ME_URL + "/email/verify", Map.of(
                "email", attackerMailbox, "code", mailedCodeTo(attackerMailbox), "currentPassword", FIXTURE_PASSWORD));
        assertThat200(verified);
        clock.advance(Duration.ofSeconds(1));
        linkGmail(account, gmail());

        unlinked(account, "GOOGLE");

        assertThat(user(account.id())).containsEntry("email", attackerMailbox).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("the victim's unlink returns the own email and kills the attacker's token")
    void should_returnOwnEmailAndKillAttackerToken_when_victimUnlinks() {
        Account victim = passwordAccount("CLIENT");
        String attackerToken = accessToken(victim.email());
        linkGmail(new Account(victim.id(), attackerToken, null, victim.email()), gmail());

        unlinked(victim, "GOOGLE");

        assertThat(user(victim.id())).containsEntry("email", victim.email()).containsEntry("email_source", null);
        assertThat(me(attackerToken).getStatusCode().value()).isEqualTo(401);
    }

    /** Polls {@code pg_locks} until some backend waits; no fixed sleep. */
    private void awaitBlockedOnLock() {
        awaitWaiters(1);
    }

    private void awaitWaiters(int waiters) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (count("SELECT count(*) FROM pg_locks WHERE NOT granted") < waiters) {
            assertThat(System.nanoTime()).as("the call never blocked").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }
}
