package com.beautica.auth.social;

import com.beautica.auth.AuthResponseBuilder;
import com.beautica.support.LockWaiters;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * B673 (S6, D11) — {@code POST /auth/refresh} takes the users row lock, so a refresh racing unlink / reset-password /
 * logout can never leave a refresh token behind that the session end's {@code deleteByUserId} missed. The refresh is
 * paused (latch in {@code AuthResponseBuilder#buildAuthResponse(User, UUID)}, after it holds the lock); the session end
 * runs in a second thread and must be seen waiting on the lock; the refresh is released well inside the 3 s lock timeout.
 */
@DisplayName("refresh vs session end — serialised by the users row lock (B673, S6)")
class RefreshSessionEndRaceIT extends AbstractIdentityIT {

    private static final String REFRESH_URL = "/api/v1/auth/refresh";
    private static final String LOGOUT_URL = "/api/v1/auth/logout";
    private static final Duration WAIT = Duration.ofSeconds(2);

    @MockitoSpyBean
    private AuthResponseBuilder authResponseBuilder;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private record Session(UUID userId, String identifier, String access, String refresh) {
    }

    private Session signIn(UUID userId, String identifier) {
        ResponseEntity<String> login = post(LOGIN_URL, Map.of("identifier", identifier, "password", FIXTURE_PASSWORD));
        assertThat(login.getStatusCode().value()).as(login.getBody()).isEqualTo(200);
        return new Session(userId, identifier, json(login).at("/data/accessToken").asText(),
                json(login).at("/data/refreshToken").asText());
    }

    private Session emailSession() {
        String email = newEmail();
        UUID id = seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);
        linkIdentity(id, "g-" + UUID.randomUUID(), "race-" + UUID.randomUUID() + "@gmail.com");
        return signIn(id, email);
    }

    private ResponseEntity<String> refresh(String refreshToken) {
        return post(REFRESH_URL, Map.of("refreshToken", refreshToken));
    }

    /** Pauses every refresh (a non-null family id) after it holds the lock; its pair is minted at T, then the clock moves on. */
    private void pauseRefresh(CountDownLatch entered, CountDownLatch release) {
        AtomicBoolean armed = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (invocation.getArgument(1) == null || !armed.getAndSet(false)) {
                return invocation.callRealMethod();
            }
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            Object pair = invocation.callRealMethod();
            // the session end stamps tokens_valid_after only after this transaction commits: strictly later than this iat
            clock.advance(Duration.ofSeconds(2));
            return pair;
        }).when(authResponseBuilder).buildAuthResponse(any(User.class), any(UUID.class));
    }

    /** Runs {@code sessionEnd} while a refresh of {@code session} is paused holding the lock; returns [refresh, end]. */
    private List<ResponseEntity<String>> raceRefreshAgainst(Session session, Supplier<ResponseEntity<String>> sessionEnd)
            throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch endDone = new CountDownLatch(1);
        pauseRefresh(entered, release);
        CompletableFuture<ResponseEntity<String>> refreshing =
                CompletableFuture.supplyAsync(() -> refresh(session.refresh()));
        assertThat(entered.await(10, TimeUnit.SECONDS)).as("refresh reached the pause, holding the lock").isTrue();
        CompletableFuture<ResponseEntity<String>> ending = CompletableFuture.supplyAsync(() -> {
            try {
                return sessionEnd.get();
            } finally {
                endDone.countDown();
            }
        });

        boolean blocked = LockWaiters.awaitBlockedOnLock(jdbcTemplate, "from users", endDone, WAIT);
        release.countDown();

        assertThat(blocked).as("the session end waits on the users row lock held by the refresh").isTrue();
        return List.of(refreshing.get(20, TimeUnit.SECONDS), ending.get(20, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("unlink during a refresh: the user ends with only the unlink's new refresh token; the refresh's pair is dead")
    void should_leaveOnlyUnlinkPair_when_unlinkRacesRefresh() throws Exception {
        Session session = emailSession();

        List<ResponseEntity<String>> results = raceRefreshAgainst(session,
                () -> unlink(session.access(), "GOOGLE", FIXTURE_PASSWORD, null));

        ResponseEntity<String> refreshed = results.get(0);
        ResponseEntity<String> unlinked = results.get(1);
        assertThat(refreshed.getStatusCode().value()).as(refreshed.getBody()).isEqualTo(200);
        assertThat(unlinked.getStatusCode().value()).as(unlinked.getBody()).isEqualTo(200);
        assertThat(refreshTokenRows(session.userId())).as("only the unlink's new token").isOne();
        assertThat(refresh(data(refreshed).at("/refreshToken").asText()).getStatusCode().value()).isEqualTo(401);
        assertThat(list(data(refreshed).at("/accessToken").asText()).getStatusCode().value()).isEqualTo(401);
        assertThat(list(data(unlinked).at("/accessToken").asText()).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("forgot-password reset during a refresh: no refresh token survives; the refresh's pair is dead")
    void should_leaveNoRefreshToken_when_resetRacesRefresh() throws Exception {
        String phone = newPhone();
        UUID id = seedAccount("CLIENT", null, false, phone, FIXTURE_PASSWORD);
        linkIdentity(id, "g-" + UUID.randomUUID(), "race-" + UUID.randomUUID() + "@gmail.com");
        Session session = signIn(id, phone);
        assertThat(post(FORGOT_URL, Map.of("identifier", phone)).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> verified = post(VERIFY_OTP_URL, Map.of("identifier", phone, "code", lastCodeSentTo(phone)));
        String ticket = json(verified).at("/data/resetTicket").asText();

        List<ResponseEntity<String>> results = raceRefreshAgainst(session,
                () -> post(RESET_URL, Map.of("resetTicket", ticket, "newPassword", NEW_PASSWORD)));

        ResponseEntity<String> refreshed = results.get(0);
        assertThat(refreshed.getStatusCode().value()).as(refreshed.getBody()).isEqualTo(200);
        assertThat(results.get(1).getStatusCode().value()).as(results.get(1).getBody()).isEqualTo(200);
        assertThat(refreshTokenRows(id)).as("every session ended").isZero();
        assertThat(refresh(data(refreshed).at("/refreshToken").asText()).getStatusCode().value()).isEqualTo(401);
        assertThat(list(data(refreshed).at("/accessToken").asText()).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("logout during a refresh: no refresh token survives; the racing refresh's refresh token is 401, its access token stays valid (ruling Q2)")
    void should_leaveNoRefreshToken_when_logoutRacesRefresh() throws Exception {
        Session session = emailSession();

        List<ResponseEntity<String>> results = raceRefreshAgainst(session,
                () -> exchangeAs(session.access(), HttpMethod.POST, LOGOUT_URL, Map.of("refreshToken", session.refresh())));

        ResponseEntity<String> refreshed = results.get(0);
        assertThat(refreshed.getStatusCode().value()).as(refreshed.getBody()).isEqualTo(200);
        assertThat(results.get(1).getStatusCode().value()).as(results.get(1).getBody()).isLessThan(300);
        assertThat(refreshTokenRows(session.userId())).as("logout ended every session").isZero();
        assertThat(refresh(data(refreshed).at("/refreshToken").asText()).getStatusCode().value()).isEqualTo(401);
        // Architect ruling Q2 (2026-12-20): logout never stamps tokens_valid_after (AUTH-10); it denylists only the presented
        // access jti, so an access token minted just before logout lives to exp with or without the race. The race outcome
        // equals the non-race outcome; what must not survive is a refresh token (asserted above). If logout ever starts
        // stamping, flip this to 401 deliberately.
        assertThat(me(data(refreshed).at("/accessToken").asText()).getStatusCode().value())
                .as("ruling Q2: the racing refresh's access token is still valid after logout").isEqualTo(200);
    }

    @Test
    @DisplayName("logout first: a refresh waiting on the users lock while logout deletes its family answers 401, nothing survives")
    void should_answer401_when_refreshWaitsOnLogoutHoldingLock() throws Exception {
        Session session = emailSession();
        UUID family = jdbcTemplate.queryForObject("SELECT family_id FROM refresh_tokens WHERE user_id = ?",
                UUID.class, session.userId());
        CountDownLatch refreshDone = new CountDownLatch(1);
        AtomicBoolean refreshWaitedOnLock = new AtomicBoolean();
        List<CompletableFuture<ResponseEntity<String>>> refreshing = new java.util.ArrayList<>();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            userRepository.findByIdForUpdate(session.userId()).orElseThrow();
            refreshTokenRepository.deleteByFamilyId(family);
            refreshing.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return refresh(session.refresh());
                } finally {
                    refreshDone.countDown();
                }
            }));
            refreshWaitedOnLock.set(LockWaiters.awaitBlockedOnLock(jdbcTemplate, "from users", refreshDone, WAIT));
        });

        assertThat(refreshing.get(0).get(20, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(401);
        assertThat(refreshWaitedOnLock).isTrue();
        assertThat(refreshTokenRows(session.userId())).isZero();
    }

    @Test
    @DisplayName("two parallel refreshes of the same token: one 200, one 401, never a 500")
    void should_answerOne200AndOne401_when_sameTokenRefreshedInParallel() throws Exception {
        Session session = emailSession();
        Callable<ResponseEntity<String>> call = () -> refresh(session.refresh());

        List<ResponseEntity<String>> results = together(List.of(call, call));

        assertThat(results).extracting(r -> r.getStatusCode().value()).containsExactlyInAnyOrder(200, 401);
    }

    @Test
    @DisplayName("L1: a refresh waiting on the users lock while a session end deletes its token answers the not-found 401, never 500")
    void should_answer401_when_refreshWaitsOnSessionEndHoldingLock() throws Exception {
        Session session = emailSession();
        CountDownLatch refreshDone = new CountDownLatch(1);
        AtomicBoolean refreshWaitedOnLock = new AtomicBoolean();
        List<CompletableFuture<ResponseEntity<String>>> refreshing = new java.util.ArrayList<>();

        // The session end's exact effect (users lock, then refresh_tokens delete), kept open until the refresh waits.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            userRepository.findByIdForUpdate(session.userId()).orElseThrow();
            refreshTokenRepository.deleteByUserId(session.userId());
            refreshing.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return refresh(session.refresh());
                } finally {
                    refreshDone.countDown();
                }
            }));
            refreshWaitedOnLock.set(LockWaiters.awaitBlockedOnLock(jdbcTemplate, "from users", refreshDone, WAIT));
        });

        ResponseEntity<String> refreshed = refreshing.get(0).get(20, TimeUnit.SECONDS);
        assertThat(refreshWaitedOnLock).as("the refresh waits on the users row lock").isTrue();
        assertThat(refreshed.getStatusCode().value()).as(refreshed.getBody()).isEqualTo(401);
        ResponseEntity<String> neverIssued = refresh("never-issued-" + UUID.randomUUID());
        assertThat(neverIssued.getStatusCode().value()).isEqualTo(401);
        assertThat(json(refreshed).at("/message").asText()).as("same body as the plain not-found 401")
                .isEqualTo(json(neverIssued).at("/message").asText());
        assertThat(refreshTokenRows(session.userId())).as("no refresh token created or left").isZero();
    }
}
