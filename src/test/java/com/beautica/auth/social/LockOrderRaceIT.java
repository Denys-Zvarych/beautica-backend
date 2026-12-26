package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;

import com.beautica.auth.social.support.LockOrderRaceHarness;
import com.beautica.user.UserRepository;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@DisplayName("sign-in and link-login vs session end — both orders, serialised by the users row lock (B687, D10)")
class LockOrderRaceIT extends AbstractAppleIT {

    enum Order { SIGN_IN_FIRST, END_FIRST }

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private record Outcome(ResponseEntity<String> signIn, ResponseEntity<String> end) {
    }

    private Outcome race(Order order, UUID userId, Supplier<ResponseEntity<String>> signIn,
                         Supplier<ResponseEntity<String>> end) throws Exception {
        LockOrderRaceHarness harness =
                new LockOrderRaceHarness(jdbcTemplate, new TransactionTemplate(transactionManager));
        Runnable lock = () -> userRepository.findByIdForUpdate(userId).orElseThrow();
        boolean signInFirst = order == Order.SIGN_IN_FIRST;
        LockOrderRaceHarness.Race<ResponseEntity<String>, ResponseEntity<String>> race =
                harness.run(lock, signInFirst ? signIn : end, signInFirst ? end : signIn);
        assertThat(race.bothQueued()).as("both requests wait on the users row lock").isTrue();
        return signInFirst ? new Outcome(race.first(), race.second()) : new Outcome(race.second(), race.first());
    }

    private void assertNoSurvivingSignInSession(ResponseEntity<String> signIn) {
        assertThat(signIn.getStatusCode().value()).as(signIn.getBody()).isEqualTo(200);
        if (data(signIn).at("/outcome").asText().equals("SIGNED_IN")) {
            assertThat(post("/api/v1/auth/refresh",
                    Map.of("refreshToken", data(signIn).at("/auth/refreshToken").asText()))
                    .getStatusCode().value()).isEqualTo(401);
        }
    }

    private void assertOutcome(Order order, ResponseEntity<String> signIn) {
        assertThat(data(signIn).at("/outcome").asText())
                .isEqualTo(order == Order.SIGN_IN_FIRST ? "SIGNED_IN" : "SIGNUP_REQUIRED");
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    void should_leaveNoSignInSession_when_racingUnlink(Order order) throws Exception {
        Account account = passwordAndGoogleAccount();
        String token = freshToken(account.sub());

        Outcome outcome = race(order, account.id(), () -> googleSignIn(token),
                () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null));

        assertThat(outcome.end().getStatusCode().value()).as(outcome.end().getBody()).isEqualTo(200);
        assertNoSurvivingSignInSession(outcome.signIn());
        assertOutcome(order, outcome.signIn());
        assertThat(refreshTokenRows(account.id())).as("only the unlink's new session and the password one ended")
                .isOne();
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    void should_leaveNoSignInSession_when_racingConsentRevoked(Order order) throws Exception {
        String sub = "apple-" + UUID.randomUUID();
        Account account = passwordAppleAccount(sub, CLIENT_ID, REFRESH_TOKEN);
        String nonce = issueNonce();
        exchangeReturns(sub, CLIENT_ID, "r-new");
        Map<String, Object> body = new HashMap<>();
        body.put("identityToken", appleToken(sub, nonce).claim("email", "x-" + UUID.randomUUID() + "@example.com")
                .rs256());
        body.put("authorizationCode", "code-1");
        body.put("rawNonce", nonce);
        String event = notification("consent-revoked", sub).rs256();

        Outcome outcome = race(order, account.id(), () -> post(APPLE_URL, body), () -> notify(event));

        assertThat(outcome.end().getStatusCode().value()).as(outcome.end().getBody()).isEqualTo(200);
        assertNoSurvivingSignInSession(outcome.signIn());
        assertOutcome(order, outcome.signIn());
        assertThat(identityCount(account.id())).isZero();
        assertThat(refreshTokenRows(account.id())).isZero();
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    void should_leaveNoSignInSession_when_racingAccountDeletion(Order order) throws Exception {
        Account account = passwordAndGoogleAccount();
        String token = freshToken(account.sub());

        Outcome outcome = race(order, account.id(), () -> googleSignIn(token),
                () -> exchangeAs(account.accessToken(), HttpMethod.DELETE, ME_URL, null));

        assertThat(outcome.end().getStatusCode().value()).as(outcome.end().getBody()).isEqualTo(204);
        assertNoSurvivingSignInSession(outcome.signIn());
        assertOutcome(order, outcome.signIn());
        assertThat(refreshTokenRows(account.id())).isZero();
    }

    @ParameterizedTest
    @EnumSource(Order.class)
    void should_orderLinkLoginAgainstPasswordReset(Order order) throws Exception {
        String phone = newPhone();
        String email = "ll-" + UUID.randomUUID() + "@example.com";
        UUID userId = seedAccount("CLIENT", email, true, phone, FIXTURE_PASSWORD);
        String sub = "g-" + UUID.randomUUID();
        ResponseEntity<String> asked = googleSignIn(googleToken(sub).claim("email", email).rs256());
        String ticket = data(asked).at("/socialTicket").asText();
        String resetTicket = forgotTicket(email, phone, true);

        Outcome outcome = race(order, userId,
                () -> post(LINK_LOGIN_URL, Map.of("socialTicket", ticket, "identifier", email,
                        "password", FIXTURE_PASSWORD)),
                () -> resetPassword(resetTicket, NEW_PASSWORD));

        assertThat(outcome.end().getStatusCode().value()).as(outcome.end().getBody()).isEqualTo(200);
        assertThat(refreshTokenRows(userId)).as("reset ended every session").isZero();
        if (order == Order.SIGN_IN_FIRST) {
            assertThat(outcome.signIn().getStatusCode().value()).as(outcome.signIn().getBody()).isEqualTo(200);
            assertThat(identityCount(userId)).isOne();
        } else {
            assertThat(outcome.signIn().getStatusCode().value()).as(outcome.signIn().getBody()).isEqualTo(401);
            assertThat(identityCount(userId)).isZero();
            assertThat(ticketRow(ticket).get("consumed_at")).as("ticket stays usable").isNull();
        }
    }
}
