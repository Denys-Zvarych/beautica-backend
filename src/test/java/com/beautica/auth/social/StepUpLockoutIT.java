package com.beautica.auth.social;

import com.beautica.auth.social.support.LockOrderRaceHarness;
import com.beautica.notification.inapp.push.PushTestSupport;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.support.RepositorySpies;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@TestPropertySource(properties = "FIREBASE_ENABLED=true")
@Import(PushTestSupport.class)
@DisplayName("Ten wrong step-up passwords from any network end every session (B689 D16)")
class StepUpLockoutIT extends AbstractAppleIT {

    private static final String WRONG = "Wr0ng!Passw0rd#";
    private static final String REFRESH_URL = "/api/v1/auth/refresh";
    private static final String LOGOUT_URL = "/api/v1/auth/logout";
    private static final int CAP = 10;

    @MockitoSpyBean
    private ContactChangeNotifier notifier;

    @MockitoSpyBean
    private RefreshTokenRepository refreshTokenRepository;
    @Autowired
    @Qualifier("identityWriteUserBuckets")
    private LoadingCache<String, Bucket> identityWriteUserBuckets;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private record Session(Account account, String refreshToken) {
    }

    private Session session() {
        Account account = passwordAccount("CLIENT");
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", account.email(),
                "password", FIXTURE_PASSWORD));
        assertThat200(login);
        String access = data(login).at("/accessToken").asText();
        clock.advance(Duration.ofSeconds(1));
        return new Session(new Account(account.id(), access, null, account.email()),
                data(login).at("/refreshToken").asText());
    }

    private static String network(int i) {
        return "198.19." + i + ".7";
    }

    private void wrongLinks(Account account, int times) {
        for (int i = 0; i < times; i++) {
            ResponseEntity<String> response = linkFrom(network(i), account.accessToken(), "unused", WRONG);
            assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(400);
            assertThat(errorCode(json(response))).isEqualTo("CURRENT_PASSWORD_INVALID");
        }
    }

    private static String gmail() {
        return "y-" + UUID.randomUUID() + "@gmail.com";
    }

    private ResponseEntity<String> goodLink(String accessToken) {
        return link(accessToken, googleToken().claim("email", gmail()).rs256(), FIXTURE_PASSWORD, null);
    }

    private Map<String, Object> user(UUID id) {
        return jdbcTemplate.queryForMap("SELECT email, email_source FROM users WHERE id = ?", id);
    }

    private void assertRefusedLink(Account account, ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        assertThat(data(response).at("/emailOutcome").asText()).isEqualTo("UNCHANGED");
        assertThat(jdbcTemplate.queryForObject("SELECT email_adoption_blocked FROM user_identity "
                + "WHERE user_id = ? AND provider = 'GOOGLE'", Boolean.class, account.id())).isTrue();
    }

    private int lockoutRows(UUID id) {
        return count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_STEP_UP_LOCKOUT'", id);
    }

    @Test
    @DisplayName("the 10th wrong password from ten networks ends every session and notifies")
    void should_endEverySessionAndNotify_when_tenthWrongPasswordFromTenNetworks() {
        Session session = session();
        Account account = session.account();

        wrongLinks(account, CAP);

        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(401);
        assertThat(post(REFRESH_URL, Map.of("refreshToken", session.refreshToken())).getStatusCode().value())
                .isEqualTo(401);
        assertThat(refreshTokenRows(account.id())).isZero();
        assertThat(lockoutRows(account.id())).isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(account.email(), ContactChangeKind.STEP_UP_LOCKOUT, null);
    }

    @Test
    @DisplayName("a correct link inside the window adopts no email")
    void should_refuseAdoption_when_correctLinkInsideTheWindow() {
        Account account = session().account();
        wrongLinks(account, CAP);
        clock.advance(Duration.ofSeconds(1));

        ResponseEntity<String> response = goodLink(accessToken(account.email()));

        assertRefusedLink(account, response);
        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("9 wrong then a correct one adopts and keeps the session")
    void should_adoptAndKeepSession_when_nineWrongThenCorrect() {
        Account account = session().account();
        wrongLinks(account, CAP - 1);

        ResponseEntity<String> response = goodLink(account.accessToken());

        assertThat(data(response).at("/emailOutcome").asText()).isEqualTo("ADOPTED");
        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(200);
        assertThat(lockoutRows(account.id())).isZero();
    }

    @Test
    @DisplayName("an account without an email stays without one when linked inside the window")
    void should_keepEmailNull_when_noEmailAccountLinksInsideTheWindow() {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        Account account = new Account(id, accessToken(phone), null, null);
        clock.advance(Duration.ofSeconds(1));
        wrongLinks(account, CAP);
        clock.advance(Duration.ofSeconds(1));

        ResponseEntity<String> response = goodLink(accessToken(phone));

        assertRefusedLink(account, response);
        assertThat(user(id)).containsEntry("email", null);
    }

    @Test
    @DisplayName("10 wrong unlink step-ups end the sessions")
    void should_endSessions_when_tenWrongUnlinkStepUps() {
        Account account = session().account();
        linkAppleIdentity(account.id(), "a-" + UUID.randomUUID(), "real@icloud.com", false, clock.instant());
        for (int i = 0; i < CAP; i++) {
            assertThat(unlinkFrom(network(i), account.accessToken(), "APPLE", WRONG).getStatusCode().value())
                    .isEqualTo(400);
        }
        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(401);
        clock.advance(Duration.ofSeconds(1));

        ResponseEntity<String> response = goodLink(accessToken(account.email()));

        assertRefusedLink(account, response);
    }

    @Test
    @DisplayName("the email-verify lockout also refuses adoption")
    void should_refuseAdoption_when_emailVerifyLockoutEngaged() {
        Account account = session().account();
        for (int i = 0; i < CAP; i++) {
            postAs(account.accessToken(), ME_URL + "/email/verify",
                    Map.of("email", newEmail(), "code", "123456", "currentPassword", WRONG));
        }

        assertRefusedLink(account, goodLink(account.accessToken()));
    }

    @Test
    @DisplayName("the phone-change lockout also refuses adoption")
    void should_refuseAdoption_when_phoneChangeLockoutEngaged() {
        Account account = session().account();
        // AUTH-D19 guards a phone CHANGE only, so the account needs a verified phone already.
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = now() WHERE id = ?",
                newPhone(), account.id());
        for (int i = 0; i < CAP; i++) {
            postAs(account.accessToken(), ME_URL + "/phone/otp/verify",
                    Map.of("phone", newPhone(), "code", "123456", "currentPassword", WRONG));
        }

        assertRefusedLink(account, goodLink(account.accessToken()));
    }

    @Test
    @DisplayName("a link after the window adopts")
    void should_adopt_when_linkedAfterTheWindow() {
        Account account = session().account();
        wrongLinks(account, CAP);
        clock.advance(Duration.ofMinutes(16));

        ResponseEntity<String> response = goodLink(accessToken(account.email()));

        assertThat(data(response).at("/emailOutcome").asText()).as(response.getBody()).isEqualTo("ADOPTED");
    }

    @Test
    @DisplayName("unlink still works over the cap and restores the email")
    void should_unlinkAndRestore_when_accountIsOverTheCap() {
        Account account = session().account();
        assertThat(goodLink(account.accessToken()).getStatusCode().value()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));
        wrongLinks(account, CAP);
        clock.advance(Duration.ofSeconds(1));
        String linkedEmail = (String) user(account.id()).get("email");

        ResponseEntity<String> response = unlink(accessToken(linkedEmail), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat200(response);
        assertThat(user(account.id())).containsEntry("email", account.email()).containsEntry("email_source", null);
    }

    @Test
    @DisplayName("logout with a refresh token from before the cap is 204 and touches nothing")
    void should_answer204AndTouchNothing_when_logoutWithPreCapRefreshToken() {
        Session session = session();
        Account account = session.account();
        wrongLinks(account, CAP);
        clock.advance(Duration.ofSeconds(1));
        accessToken(account.email());
        int rows = refreshTokenRows(account.id());

        ResponseEntity<String> response = postAs(account.accessToken(), LOGOUT_URL,
                Map.of("refreshToken", session.refreshToken()));

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        assertThat(rows).isOne();
        assertThat(refreshTokenRows(account.id())).isEqualTo(rows);
    }

    @Test
    @DisplayName("30 parallel wrong step-ups send one notice")
    void should_notifyOnce_when_thirtyWrongStepUpsRunInParallel() throws Exception {
        Account account = session().account();
        PushTestSupport.registerAndroidDevice(jdbcTemplate, account.id(), "fcm-" + UUID.randomUUID());
        int requests = 30;
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> statuses = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            String ip = network(i);
            statuses.add(pool.submit(() -> {
                start.await();
                return linkFrom(ip, account.accessToken(), "unused", WRONG).getStatusCode().value();
            }));
        }

        start.countDown();
        for (Future<Integer> status : statuses) {
            assertThat(status.get(30, TimeUnit.SECONDS)).isIn(400, 401);
        }
        pool.shutdown();

        assertThat(lockoutRows(account.id())).isOne();
        assertThat(count("SELECT count(*) FROM notification_outbox o JOIN in_app_notification n "
                + "ON n.id = o.aggregate_id WHERE o.event_type = 'INAPP_PUSH' AND n.recipient_user_id = ? "
                + "AND n.type = 'SECURITY_STEP_UP_LOCKOUT'", account.id())).isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS).times(1))
                .sendContactChangedEmail(account.email(), ContactChangeKind.STEP_UP_LOCKOUT, null);
        assertThat(goodLink(account.accessToken()).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("the notice is sent when no refresh token was left to delete")
    void should_notify_when_noRefreshTokenWasLeftToDelete() {
        Account account = session().account();
        jdbcTemplate.update("DELETE FROM refresh_tokens WHERE user_id = ?", account.id());

        wrongLinks(account, CAP);

        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(401);
        assertThat(lockoutRows(account.id())).isOne();
        verify(emailNotificationService, timeout(MAIL_WAIT_MS))
                .sendContactChangedEmail(account.email(), ContactChangeKind.STEP_UP_LOCKOUT, null);
    }

    private void verifyOneLockoutMail(Account account) {
        // after(), not timeout(): a second mail would arrive on the same executor shortly after the first.
        verify(emailNotificationService, after(1_000).times(1))
                .sendContactChangedEmail(account.email(), ContactChangeKind.STEP_UP_LOCKOUT, null);
    }

    @Test
    @DisplayName("a failed session end is repeated by the next step-up")
    void should_endSessionsOnTheNextStepUp_when_firstSessionEndFailed() {
        Session session = session();
        Account account = session.account();
        doThrow(new IllegalStateException("boom"))
                .doAnswer(invocation -> RepositorySpies.passThrough(refreshTokenRepository, invocation))
                .when(refreshTokenRepository).deleteByUserId(account.id());

        wrongLinks(account, CAP);

        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(200);
        assertThat(lockoutRows(account.id())).isZero();

        assertThat(goodLink(account.accessToken()).getStatusCode().value()).isEqualTo(401);

        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(401);
        assertThat(post(REFRESH_URL, Map.of("refreshToken", session.refreshToken())).getStatusCode().value())
                .isEqualTo(401);
        assertThat(lockoutRows(account.id())).isOne();
        verifyOneLockoutMail(account);
    }

    @Test
    @DisplayName("two requests reaching the session end send one notice")
    void should_notifyOnce_when_twoRequestsReachTheSessionEnd() throws Exception {
        Account account = session().account();
        wrongLinks(account, CAP - 1);

        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race =
                new LockOrderRaceHarness(jdbcTemplate, new TransactionTemplate(transactionManager)).run(
                        () -> userRepository.findByIdForUpdate(account.id()).orElseThrow(),
                        () -> linkFrom(network(CAP), account.accessToken(), "unused", WRONG),
                        () -> goodLink(account.accessToken()));

        assertThat(race.bothQueued()).as("both requests wait on the users row lock").isTrue();
        assertThat(race.first().getStatusCode().value()).as(race.first().getBody()).isEqualTo(400);
        assertThat(race.second().getStatusCode().value()).as(race.second().getBody()).isEqualTo(401);
        assertThat(lockoutRows(account.id())).isOne();
        verifyOneLockoutMail(account);
    }

    @Test
    @DisplayName("a fresh sign-in links from the same network after the cap")
    void should_linkFromSameNetwork_when_freshSessionAfterTheCap() {
        Account account = session().account();
        String ip = network(1);
        for (int i = 0; i < CAP; i++) {
            assertThat(linkFrom(ip, account.accessToken(), "unused", WRONG).getStatusCode().value()).isEqualTo(400);
        }
        identityWriteUserBuckets.invalidateAll(); // the request limit runs on the wall clock
        clock.advance(Duration.ofSeconds(1));
        String fresh = accessToken(account.email());

        ResponseEntity<String> response =
                linkFrom(ip, fresh, googleToken().claim("email", gmail()).rs256(), FIXTURE_PASSWORD);

        assertRefusedLink(account, response);
        assertThat(me(fresh).getStatusCode().value()).isEqualTo(200);
        assertThat(lockoutRows(account.id())).isOne();
    }

    @Test
    @DisplayName("a fresh sign-in unlinks from the same network after the cap")
    void should_unlinkFromSameNetwork_when_freshSessionAfterTheCap() {
        Account account = session().account();
        linkAppleIdentity(account.id(), "a-" + UUID.randomUUID(), "real@icloud.com", false, clock.instant());
        String ip = network(2);
        for (int i = 0; i < CAP; i++) {
            assertThat(unlinkFrom(ip, account.accessToken(), "APPLE", WRONG).getStatusCode().value()).isEqualTo(400);
        }
        identityWriteUserBuckets.invalidateAll();
        clock.advance(Duration.ofSeconds(1));
        String fresh = accessToken(account.email());

        ResponseEntity<String> response = unlinkFrom(ip, fresh, "APPLE", FIXTURE_PASSWORD);

        assertThat200(response);
        assertThat(me(data(response).at("/accessToken").asText()).getStatusCode().value()).isEqualTo(200);
        assertThat(identityCount(account.id())).isZero();
        assertThat(lockoutRows(account.id())).isOne();
    }

    @Test
    @DisplayName("a failed notice still ends the sessions")
    void should_stillEndSessions_when_noticeFails() {
        Account account = session().account();
        ContactChangeNotifier target = AopTestUtils.getUltimateTargetObject(notifier);
        doThrow(new IllegalStateException("boom")).when(target).stepUpLockout(any());

        wrongLinks(account, CAP);

        assertThat(me(account.accessToken()).getStatusCode().value()).isEqualTo(401);
        assertThat(refreshTokenRows(account.id())).isZero();
        assertThat(lockoutRows(account.id())).isZero();
    }
}
