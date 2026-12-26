package com.beautica.auth.social;

import com.beautica.auth.social.support.LockOrderRaceHarness;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@DisplayName("Link and unlink die with their session: re-checked under the users row lock (B689 D23)")
class SessionEndDuringLinkIT extends AbstractAppleIT {

    @MockitoSpyBean
    private GoogleTokenVerifier googleVerifierSpy;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;

    /** A password account signed in one second before anything ends its sessions. */
    private Account signedIn() {
        Account account = passwordAccount("CLIENT");
        clock.advance(Duration.ofSeconds(1));
        return account;
    }

    private void seedApple(Account account) {
        linkAppleIdentity(account.id(), "a-" + UUID.randomUUID(), "real-" + UUID.randomUUID() + "@icloud.com",
                false, clock.instant());
    }

    private LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> queued(
            UUID userId, Supplier<ResponseEntity<String>> first, Supplier<ResponseEntity<String>> second)
            throws Exception {
        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race =
                new LockOrderRaceHarness(jdbcTemplate, new TransactionTemplate(transactionManager))
                        .run(() -> userRepository.findByIdForUpdate(userId).orElseThrow(), first, second);
        assertThat(race.bothQueued()).as("both requests wait on the users row lock").isTrue();
        return race;
    }

    private ResponseEntity<String> googleLink(Account account, String googleEmail) {
        return link(account.accessToken(), googleToken().claim("email", googleEmail).rs256(), FIXTURE_PASSWORD, null);
    }

    private String email(UUID id) {
        return jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, id);
    }

    private int providerRows(UUID id, String provider) {
        return count("SELECT count(*) FROM user_identity WHERE user_id = ? AND provider = ?", id, provider);
    }

    @Test
    @DisplayName("a link whose session ended while it queued is 401")
    void should_refuseLink_when_sessionEndedWhileItQueued() throws Exception {
        Account account = signedIn();
        seedApple(account);

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race = queued(account.id(),
                () -> unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null),
                () -> googleLink(account, "y-" + UUID.randomUUID() + "@gmail.com"));

        assertThat200(race.first());
        assertThat(race.second().getStatusCode().value()).as(race.second().getBody()).isEqualTo(401);
        assertThat(providerRows(account.id(), "GOOGLE")).isZero();
        assertThat(email(account.id())).isEqualTo(account.email());
    }

    @Test
    @DisplayName("an unlink whose session ended while it queued is 401")
    void should_refuseUnlink_when_sessionEndedWhileItQueued() throws Exception {
        Account account = signedIn();
        seedApple(account);
        linkIdentity(account.id(), "g-" + UUID.randomUUID(), "g-" + UUID.randomUUID() + "@gmail.com");

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race = queued(account.id(),
                () -> unlink(account.accessToken(), "APPLE", FIXTURE_PASSWORD, null),
                () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null));

        assertThat200(race.first());
        assertThat(race.second().getStatusCode().value()).as(race.second().getBody()).isEqualTo(401);
        assertThat(providerRows(account.id(), "GOOGLE")).isOne();
    }

    @Test
    @DisplayName("a password reset queued first keeps the link's 400")
    void should_keepBasisAnswer_when_passwordResetQueuedFirst() throws Exception {
        Account account = signedIn();
        String ticket = forgotTicket(account.email(), null, true);

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race = queued(account.id(),
                () -> resetPassword(ticket, NEW_PASSWORD),
                () -> googleLink(account, "y-" + UUID.randomUUID() + "@gmail.com"));

        assertThat200(race.first());
        assertThat(race.second().getStatusCode().value()).as(race.second().getBody()).isEqualTo(400);
        assertThat(errorCode(json(race.second()))).isEqualTo("CURRENT_PASSWORD_INVALID");
        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("D16 cap reached while a link is past its step-up: the link is refused with 401 under the lock")
    void should_refuseLink_when_stepUpCapEndedTheSessionAfterItsStepUp() throws Exception {
        Account account = signedIn();
        for (int i = 0; i < 9; i++) {
            assertThat(linkFrom("198.19.77." + (i + 1), account.accessToken(), "unused", "Wr0ng!Passw0rd#")
                    .getStatusCode().value()).isEqualTo(400);
        }
        CountDownLatch pastStepUp = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            pastStepUp.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(googleVerifierSpy).verify(anyString());
        CompletableFuture<ResponseEntity<String>> linking = CompletableFuture.supplyAsync(
                () -> googleLink(account, "y-" + UUID.randomUUID() + "@gmail.com"));
        assertThat(pastStepUp.await(15, TimeUnit.SECONDS)).as("link passed its step-up").isTrue();

        assertThat(linkFrom("198.19.77.10", account.accessToken(), "unused", "Wr0ng!Passw0rd#")
                .getStatusCode().value()).isEqualTo(400);
        assertThat(me(account.accessToken()).getStatusCode().value()).as("cap ended the session").isEqualTo(401);
        release.countDown();

        ResponseEntity<String> response = linking.get(15, TimeUnit.SECONDS);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(401);
        assertThat(identityCount(account.id())).isZero();
        assertThat(email(account.id())).isEqualTo(account.email());
    }

    @Test
    @DisplayName("a refused Apple link queues the new token for revocation")
    void should_discardAppleToken_when_linkRefusedForEndedSession() throws Exception {
        Account account = signedIn();
        linkIdentity(account.id(), "g-" + UUID.randomUUID(), "g-" + UUID.randomUUID() + "@gmail.com");

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race = queued(account.id(),
                () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null),
                () -> linkApple(account.accessToken(), "a-" + UUID.randomUUID(), CLIENT_ID, REFRESH_TOKEN,
                        FIXTURE_PASSWORD));

        assertThat200(race.first());
        assertThat(race.second().getStatusCode().value()).as(race.second().getBody()).isEqualTo(401);
        assertThat(providerRows(account.id(), "APPLE")).isZero();
        assertThat(queueSize()).isOne();
    }
}
