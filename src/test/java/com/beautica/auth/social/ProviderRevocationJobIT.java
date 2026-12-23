package com.beautica.auth.social;

import com.beautica.auth.social.crypto.SocialTokenCipher;
import com.beautica.auth.social.support.AppleWireMockSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("ProviderRevocationJob — the retried Apple revoke queue and the grant-in-use guard (B674, D7, DV1, DV4, DV5, M1, N1)")
class ProviderRevocationJobIT extends AbstractAppleIT {

    private static final String GAVE_UP = "reason=revoke_gave_up";

    @Autowired
    private ProviderRevocationJob job;

    @Autowired
    private SocialAuthCleanupJob cleanupJob;

    @Autowired
    private PendingProviderRevocationRepository repository;

    @Autowired
    private PlatformTransactionManager txManager;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private com.beautica.auth.social.apple.AppleAuthClient appleAuthClient;

    private static String sub() {
        return "apple-" + UUID.randomUUID();
    }

    private Map<String, Object> onlyRow() {
        return jdbcTemplate.queryForMap("SELECT client_id, token_enc, subject_enc, attempts, next_attempt_at "
                + "FROM pending_provider_revocation");
    }

    private Instant nextAttemptAt() {
        return jdbcTemplate.queryForObject("SELECT next_attempt_at FROM pending_provider_revocation", Timestamp.class)
                .toInstant();
    }

    private ResponseEntity<String> deleteMe(String token) {
        return exchangeAs(token, HttpMethod.DELETE, ME_URL, null);
    }

    /** Flips one bit of the sealed {@code column} of every queue row (an AES-GCM tag failure on open). */
    private void tamper(String column) {
        jdbcTemplate.update("UPDATE pending_provider_revocation SET " + column + " = set_byte(" + column + ", 20, "
                + "get_byte(" + column + ", 20) # 1)");
    }

    private Account passwordAppleAccountAdvanced(String sub, String clientId, String token) {
        Account account = passwordAppleAccount(sub, clientId, token);
        clock.advance(Duration.ofSeconds(5));
        return account;
    }

    // ── the main path ───────────────────────────────────────────────────────

    @Test
    @DisplayName("unlink enqueues one row; the job POSTs /auth/revoke with the decrypted token, the client ID and a client_secret, then deletes the row")
    void should_revokeAndDeleteRow_when_identityUnlinked() {
        String sub = sub();
        Account account = passwordAppleAccountAdvanced(sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> unlink = unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null);

        assertThat(unlink.getStatusCode().value()).as(unlink.getBody()).isEqualTo(200);
        assertThat(queueSize()).isOne();
        assertThat(APPLE.revokeCount()).as("enqueue never calls Apple").isZero();
        assertThat(job.runOnce()).isOne();
        assertThat(APPLE.revokeForms()).hasSize(1);
        Map<String, String> form = APPLE.revokeForms().get(0);
        assertThat(form).containsEntry("client_id", CLIENT_ID).containsEntry("token", REFRESH_TOKEN)
                .containsEntry("token_type_hint", "refresh_token");
        assertThat(AppleWireMockSupport.claimsOf(form.get("client_secret")).at("/sub").asText()).isEqualTo(CLIENT_ID);
        assertThat(queueSize()).isZero();
    }

    @Test
    @DisplayName("the queue stores the token and the sub sealed: neither plain value appears in the DB bytes")
    void should_storeTokenAndSubjectSealed_when_enqueued() {
        String sub = sub();
        Account account = passwordAppleAccountAdvanced(sub, CLIENT_ID, REFRESH_TOKEN);
        unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null);

        Map<String, Object> row = onlyRow();

        String tokenBytes = new String((byte[]) row.get("token_enc"), java.nio.charset.StandardCharsets.ISO_8859_1);
        String subjectBytes = new String((byte[]) row.get("subject_enc"), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(tokenBytes).doesNotContain(REFRESH_TOKEN);
        assertThat(subjectBytes).doesNotContain(sub);
        String aad = SocialTokenCipher.aad(SocialProvider.APPLE, CLIENT_ID);
        assertThat(cipher.open((byte[]) row.get("subject_enc"), aad + ProviderRevocationQueue.SUBJECT_AAD_SUFFIX))
                .isEqualTo(sub);
        assertThat(cipher.open((byte[]) row.get("token_enc"), aad)).isEqualTo(REFRESH_TOKEN);
    }

    @Test
    @DisplayName("DV1: a token issued to the 2nd client ID is revoked with that client_id and a client_secret whose sub is the same")
    void should_revokeWithTheIssuingClientId_when_tokenCameFromTheSecondBundleId() {
        Account account = passwordAppleAccountAdvanced(sub(), CLIENT_ID_2, REFRESH_TOKEN);
        unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null);

        job.runOnce();

        assertThat(APPLE.revokeForms()).hasSize(1);
        Map<String, String> form = APPLE.revokeForms().get(0);
        assertThat(form).containsEntry("client_id", CLIENT_ID_2).containsEntry("token", REFRESH_TOKEN);
        assertThat(AppleWireMockSupport.claimsOf(form.get("client_secret")).at("/sub").asText()).isEqualTo(CLIENT_ID_2);
    }

    // ── failure, backoff, give-up ───────────────────────────────────────────

    @Test
    @DisplayName("a 500 counts an attempt and pushes the row out by the exponential backoff (10 min, then 20); it is not due again at once")
    void should_backOffExponentially_when_revokeFails() {
        APPLE.revokeReturns(500);
        queueRow(CLIENT_ID, sub(), REFRESH_TOKEN, 0);
        Instant first = clock.instant();

        job.runOnce();

        assertThat(onlyRow().get("attempts")).isEqualTo(1);
        assertThat(nextAttemptAt()).isEqualTo(first.plus(Duration.ofMinutes(10)));
        assertThat(job.runOnce()).as("not due again at once").isZero();
        clock.advance(Duration.ofMinutes(10));
        Instant second = clock.instant();
        job.runOnce();
        assertThat(onlyRow().get("attempts")).isEqualTo(2);
        assertThat(nextAttemptAt()).isEqualTo(second.plus(Duration.ofMinutes(20)));
        assertThat(APPLE.revokeCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("the 10th failure logs ERROR revoke_gave_up and deletes the row; nine failures keep it")
    void should_giveUpAndDeleteRow_when_tenthAttemptFails(CapturedOutput output) {
        APPLE.revokeReturns(500);
        queueRow(CLIENT_ID, sub(), REFRESH_TOKEN, 0);

        for (int attempt = 1; attempt <= 9; attempt++) {
            job.runOnce();
            assertThat(onlyRow().get("attempts")).isEqualTo(attempt);
            clock.advance(Duration.ofHours(13));
        }
        assertThat(output.getAll()).doesNotContain(GAVE_UP);
        job.runOnce();

        assertThat(queueSize()).isZero();
        assertThat(APPLE.revokeCount()).isEqualTo(10);
        assertThat(output.getAll()).contains(GAVE_UP).contains("service=apple op=revoke").doesNotContain(REFRESH_TOKEN);
    }

    @Test
    @DisplayName("DV4: an unreadable token is a failed attempt (ERROR revoke_token_unreadable), the row is kept, no POST; the 10th attempt deletes it with revoke_gave_up")
    void should_keepRowAndCountAttempt_when_tokenUnreadable(CapturedOutput output) {
        queueRow(CLIENT_ID, sub(), REFRESH_TOKEN, 0);
        tamper("token_enc");

        job.runOnce();

        assertThat(onlyRow().get("attempts")).isEqualTo(1);
        assertThat(APPLE.revokeCount()).isZero();
        assertThat(output.getAll()).contains("reason=revoke_token_unreadable").doesNotContain(GAVE_UP);
        jdbcTemplate.update("UPDATE pending_provider_revocation SET attempts = 9, next_attempt_at = ?",
                Timestamp.from(clock.instant()));
        job.runOnce();
        assertThat(queueSize()).isZero();
        assertThat(output.getAll()).contains(GAVE_UP);
        assertThat(APPLE.revokeCount()).isZero();
    }

    @Test
    @DisplayName("DV5: unlinking an identity whose stored token is corrupt is 200, the identity is gone, no queue row, ERROR enqueue_token_unreadable")
    void should_unlinkAndSkipQueue_when_storedTokenCorrupt(CapturedOutput output) {
        String sub = sub();
        Account account = passwordAccount("CLIENT");
        jdbcTemplate.update("INSERT INTO user_identity (id, user_id, provider, subject, email_verified, "
                        + "apple_refresh_token_enc, apple_client_id, created_at, updated_at) "
                        + "VALUES (?, ?, 'APPLE', ?, true, ?, ?, now(), now())", UUID.randomUUID(), account.id(), sub,
                new byte[]{1, 9, 8, 7, 6, 5, 4, 3, 2, 1, 9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 9, 8, 7, 6, 5, 4, 3, 2}, CLIENT_ID);
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> unlink = unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null);

        assertThat(unlink.getStatusCode().value()).as(unlink.getBody()).isEqualTo(200);
        assertThat(identityCount(account.id())).isZero();
        assertThat(queueSize()).isZero();
        assertThat(output.getAll()).contains("reason=enqueue_token_unreadable");
    }

    // ── SKIP LOCKED ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("a row locked by another instance is skipped, not waited for (FOR UPDATE SKIP LOCKED); it is revoked once the lock is released")
    void should_skipLockedRows_when_anotherInstanceHoldsThem() throws Exception {
        queueRow(CLIENT_ID, sub(), "r-1", 0);
        queueRow(CLIENT_ID, sub(), "r-2", 0);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = other.submit(() -> new TransactionTemplate(txManager).executeWithoutResult(status -> {
                repository.claimDue(clock.instant(), 50);
                locked.countDown();
                await(release);
            }));
            assertThat(locked.await(20, TimeUnit.SECONDS)).isTrue();

            int claimedWhileLocked = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> job.runOnce());

            assertThat(claimedWhileLocked).as("both rows are locked by the other instance").isZero();
            assertThat(APPLE.revokeCount()).isZero();
            release.countDown();
            holder.get(20, TimeUnit.SECONDS);
            assertThat(job.runOnce()).isEqualTo(2);
            assertThat(APPLE.revokeCount()).isEqualTo(2);
        } finally {
            release.countDown();
            other.shutdownNow();
        }
    }

    @Test
    @DisplayName("two job instances running in parallel revoke every row exactly once")
    void should_revokeEachRowOnce_when_twoInstancesRunInParallel() throws Exception {
        APPLE.revokeSlowly(200);
        Set<String> tokens = new HashSet<>();
        for (int i = 0; i < 6; i++) {
            String token = "r-par-" + i;
            tokens.add(token);
            queueRow(CLIENT_ID, sub(), token, 0);
        }
        List<Callable<ResponseEntity<String>>> instances = new ArrayList<>();
        int[] claimed = new int[2];
        for (int i = 0; i < 2; i++) {
            int slot = i;
            instances.add(() -> {
                claimed[slot] = job.runOnce();
                return null;
            });
        }

        together(instances);

        assertThat(claimed[0] + claimed[1]).isEqualTo(6);
        assertThat(APPLE.revokeForms()).extracting(form -> form.get("token")).containsExactlyInAnyOrderElementsOf(tokens);
        assertThat(queueSize()).isZero();
    }

    // ── enqueue never blocks the delete or the sweep ────────────────────────

    @ParameterizedTest(name = "role {0}")
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "INDEPENDENT_MASTER"})
    @DisplayName("deleting each of the three account kinds enqueues exactly one row and commits without calling Apple")
    void should_enqueueOneRowAndDelete_when_accountDeleted(String role) {
        String sub = sub();
        Account account = passwordAccount(role);
        if ("INDEPENDENT_MASTER".equals(role)) {
            jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, "
                    + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0.00, 0, true, NOW(), NOW())",
                    UUID.randomUUID(), account.id());
        }
        linkAppleIdentityWithToken(account.id(), sub, CLIENT_ID, REFRESH_TOKEN);

        ResponseEntity<String> response = deleteMe(account.accessToken());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).isZero();
        assertThat(queueSize()).isOne();
        assertThat(APPLE.revokeCount()).isZero();
        assertThat(APPLE.tokenCount()).isZero();
    }

    @Test
    @DisplayName("an expired, unused Apple ticket is queued by the cleanup sweep (one row) without calling Apple")
    void should_enqueueOneRow_when_expiredUnusedTicketSwept() {
        appleSignupTicket(sub(), REFRESH_TOKEN);
        assertThat(queueSize()).isZero();
        clock.advance(Duration.ofMinutes(16));

        cleanupJob.sweepExpired();

        assertThat(queueSize()).isOne();
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).as("the ticket row is deleted").isZero();
        assertThat(APPLE.revokeCount()).isZero();
    }

    // ── M1: a live grant is never revoked ───────────────────────────────────

    @Test
    @DisplayName("M1-1: a sign-in discarded for a linked sub (inactive account) queues a row; the job makes 0 POSTs, deletes the row, and the identity's stored token is byte-identical")
    void should_notRevoke_when_discardedSignInBelongsToLinkedSub() {
        String sub = sub();
        UUID id = seedAccount("CLIENT", null, false, newPhone(), null);
        jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", id);
        linkAppleIdentityWithToken(id, sub, CLIENT_ID, "r-old");
        byte[] before = identityTokenBytes(sub);

        ResponseEntity<String> signIn = appleSignInOf(sub, CLIENT_ID, "r-new");

        assertThat(signIn.getStatusCode().value()).as(signIn.getBody()).isEqualTo(401);
        assertThat(queueSize()).as("the discarded exchange token is queued").isOne();
        job.runOnce();
        assertThat(APPLE.revokeCount()).isZero();
        assertThat(queueSize()).isZero();
        assertThat(identityTokenBytes(sub)).isEqualTo(before);
    }

    @Test
    @DisplayName("M1-2: a Settings link refused with 409 IDENTITY_IN_USE queues the discarded token; the job makes 0 POSTs")
    void should_notRevoke_when_linkRefusedBecauseSubInUse() {
        String sub = sub();
        Account owner = passwordAppleAccount(sub, CLIENT_ID, "r-owner");
        Account other = passwordAccount("CLIENT");

        ResponseEntity<String> link = linkApple(other.accessToken(), sub, CLIENT_ID, "r-other", FIXTURE_PASSWORD);

        assertThat(link.getStatusCode().value()).as(link.getBody()).isEqualTo(409);
        assertThat(errorCode(json(link))).isEqualTo("IDENTITY_IN_USE");
        assertThat(queueSize()).isOne();
        job.runOnce();
        assertThat(APPLE.revokeCount()).isZero();
        assertThat(queueSize()).isZero();
        assertThat(cipher.open(identityTokenBytes(sub), SocialTokenCipher.aad(SocialProvider.APPLE, sub)))
                .isEqualTo("r-owner");
        assertThat(identityCount(owner.id())).isOne();
    }

    @Test
    @DisplayName("M1-3: unlink, then the same sub re-links before the job runs: 0 POSTs and the new identity is intact")
    void should_notRevoke_when_subRelinkedBeforeTheJobRuns() {
        String sub = sub();
        Account account = passwordAppleAccountAdvanced(sub, CLIENT_ID, "r-1");
        ResponseEntity<String> unlink = unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null);
        String freshAccess = data(unlink).at("/accessToken").asText();
        ResponseEntity<String> relink = linkApple(freshAccess, sub, CLIENT_ID, "r-2", FIXTURE_PASSWORD);
        assertThat(relink.getStatusCode().value()).as(relink.getBody()).isEqualTo(201);
        assertThat(queueSize()).isOne();
        byte[] linked = identityTokenBytes(sub);

        job.runOnce();

        assertThat(APPLE.revokeCount()).isZero();
        assertThat(queueSize()).isZero();
        assertThat(identityTokenBytes(sub)).isEqualTo(linked);
        assertThat(cipher.open(linked, SocialTokenCipher.aad(SocialProvider.APPLE, sub))).isEqualTo("r-2");
    }

    @Test
    @DisplayName("M1-4: account deletion, then the same sub signs up again and holds a live ticket: 0 POSTs")
    void should_notRevoke_when_subHoldsALiveTicketAfterDeletion() {
        String sub = sub();
        Account account = passwordAppleAccount(sub, CLIENT_ID, "r-1");
        assertThat(deleteMe(account.accessToken()).getStatusCode().value()).isEqualTo(204);
        assertThat(queueSize()).isOne();
        appleSignupTicket(sub, "r-2");

        job.runOnce();

        assertThat(APPLE.revokeCount()).isZero();
        assertThat(queueSize()).isZero();
    }

    @Test
    @DisplayName("M1-5: an expired ticket while a newer unused ticket of the same sub is live: 0 POSTs; once the newer one expires too, sweep + job make exactly 1 POST")
    void should_revokeOnlyOnce_when_theNewerTicketOfTheSubExpiresToo() {
        String sub = sub();
        appleSignupTicket(sub, "r-1");
        clock.advance(Duration.ofMinutes(16));
        appleSignupTicket(sub, "r-2");

        cleanupJob.sweepExpired();
        assertThat(queueSize()).as("the expired ticket's token is queued").isOne();
        job.runOnce();

        assertThat(APPLE.revokeCount()).as("the newer ticket is live").isZero();
        assertThat(queueSize()).isZero();
        clock.advance(Duration.ofMinutes(16));
        cleanupJob.sweepExpired();
        job.runOnce();
        assertThat(APPLE.revokeForms()).hasSize(1);
        assertThat(APPLE.revokeForms().get(0)).containsEntry("token", "r-2");
        assertThat(queueSize()).isZero();
    }

    @Test
    @DisplayName("N1 / M1-6: a consumed ticket that expires queues nothing and leaves the identity's token intact; an unused expired ticket in the same sweep queues one row")
    void should_queueOnlyUnusedExpiredTickets_when_sweepRuns() {
        String usedSub = sub();
        String unusedSub = sub();
        String used = appleSignupTicket(usedSub, "r-used");
        ResponseEntity<String> registered = post(REGISTER_URL, consent(Map.of("socialTicket", used,
                "registrationTicket", ticketFor(newPhone()), "role", "CLIENT", "firstName", "Олена")));
        assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(201);
        appleSignupTicket(unusedSub, "r-unused");
        byte[] identityToken = identityTokenBytes(usedSub);
        assertThat(identityToken).as("the registered identity holds a sealed token to leave intact").isNotNull();
        clock.advance(Duration.ofMinutes(16));

        cleanupJob.sweepExpired();

        assertThat(queueSize()).as("only the unused ticket").isOne();
        assertThat(identityTokenBytes(usedSub)).isEqualTo(identityToken);
        assertThat(count("SELECT count(*) FROM social_signup_ticket")).as("both ticket rows are deleted").isZero();
        job.runOnce();
        assertThat(APPLE.revokeForms()).hasSize(1);
        assertThat(APPLE.revokeForms().get(0)).containsEntry("token", "r-unused");
    }

    @Test
    @DisplayName("M1-7: a linked sign-in that replaces the stored token queues nothing (the old token is never revoked)")
    void should_queueNothing_when_linkedSignInReplacesTheToken() {
        String sub = sub();
        passwordAppleAccount(sub, CLIENT_ID, "r-old");

        ResponseEntity<String> response = appleSignInOf(sub, CLIENT_ID, "r-new");

        assertThat200(response);
        assertThat(data(response).at("/outcome").asText()).isEqualTo("SIGNED_IN");
        assertThat(queueSize()).isZero();
        assertThat(cipher.open(identityTokenBytes(sub), SocialTokenCipher.aad(SocialProvider.APPLE, sub)))
                .isEqualTo("r-new");
        job.runOnce();
        assertThat(APPLE.revokeCount()).isZero();
    }

    @Test
    @DisplayName("M1-8: subject_enc in the DB is not the plain sub; a tampered subject_enc is a failed attempt: attempts + 1, row kept, 0 POSTs")
    void should_keepRowAndCountAttempt_when_subjectEncTampered(CapturedOutput output) {
        String sub = sub();
        queueRow(CLIENT_ID, sub, REFRESH_TOKEN, 0);
        String subjectBytes = new String((byte[]) onlyRow().get("subject_enc"), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(subjectBytes).doesNotContain(sub);
        assertThat(Arrays.equals((byte[]) onlyRow().get("subject_enc"), sub.getBytes())).isFalse();
        tamper("subject_enc");

        job.runOnce();

        assertThat(onlyRow().get("attempts")).isEqualTo(1);
        assertThat(APPLE.revokeCount()).isZero();
        assertThat(output.getAll()).contains("reason=revoke_token_unreadable");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── B687 (D6): batch of 10, 30 s budget, a failed revoke stays due ───────────────

    private void dueRows(int n) {
        for (int i = 0; i < n; i++) {
            queueRow(CLIENT_ID, sub(), "r-" + i, 0);
        }
    }

    @Test
    @DisplayName("11 due rows: 10 are processed, the 11th is still due")
    void should_processTen_when_elevenRowsDue() {
        dueRows(11);

        assertThat(job.runOnce()).isEqualTo(10);

        assertThat(queueSize()).isOne();
        assertThat(job.runOnce()).isOne();
    }

    @Test
    @DisplayName("the 30 s budget stops the pass early and the unreached rows keep their attempts")
    void should_stopEarly_when_runBudgetSpent() {
        dueRows(3);
        APPLE.revokeSlowly(0);
        org.mockito.Mockito.doAnswer(invocation -> {
            clock.advance(Duration.ofSeconds(31));
            return invocation.callRealMethod();
        }).when(appleAuthClient).revoke(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString());

        assertThat(job.runOnce()).isOne();

        assertThat(queueSize()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM pending_provider_revocation WHERE attempts = 0")).isEqualTo(2);
    }
}
