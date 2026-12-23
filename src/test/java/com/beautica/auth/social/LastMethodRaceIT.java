package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B673 (D11, R-BQ5) — the last sign-in method can never be raced to zero. Every pair of {@code unlink}, {@code link},
 * create-password (the reset-password write) and account deletion takes the same {@code users} row lock
 * ({@code SELECT … FOR UPDATE}), so whichever commits second re-reads the first one's outcome. Each case fires two calls
 * at once (threads + one latch) and asserts the final state still has at least one method (or the account is gone) and
 * that the loser got a clean 4xx, never a 5xx.
 *
 * <p>The clock is never advanced here, so no racing call is refused by its own session having been ended.
 * Mutation (QA, once): remove {@code FOR UPDATE} from {@code IdentityService#lockUser} and
 * {@link #should_keepOneMethod_when_twoUnlinksRaceOnNoPasswordAccount} goes red.
 */
@DisplayName("last sign-in method — parallel unlink / link / create-password / delete never leave zero methods (B673, D11)")
class LastMethodRaceIT extends AbstractIdentityIT {

    private static final int ROUNDS = 4;

    private int methods(UUID userId) {
        return identityCount(userId) + (hasPasswordHash(userId) ? 1 : 0);
    }

    private List<String> signInMethods(UUID userId) {
        List<String> methods = new java.util.ArrayList<>(jdbcTemplate.queryForList(
                "SELECT provider FROM user_identity WHERE user_id = ?", String.class, userId));
        if (hasPasswordHash(userId)) {
            methods.add("PASSWORD");
        }
        return methods;
    }

    private static List<Integer> statuses(List<ResponseEntity<String>> results) {
        return results.stream().map(r -> r.getStatusCode().value()).toList();
    }

    @Test
    @DisplayName("no-password Google + Apple account: two parallel unlinks leave exactly one identity; the loser is 409 LAST_SIGN_IN_METHOD")
    void should_keepOneMethod_when_twoUnlinksRaceOnNoPasswordAccount() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Account account = googleAndAppleAccount();
            Callable<ResponseEntity<String>> unlinkGoogle = () -> unlink(account.accessToken(), "GOOGLE", null,
                    googleReauth(freshToken(account.sub())));
            // Apple's own verifier ships with B674, so the Apple unlink steps up with the account's Google token.
            Callable<ResponseEntity<String>> unlinkApple = () -> unlink(account.accessToken(), "APPLE", null,
                    googleReauth(freshToken(account.sub())));

            List<ResponseEntity<String>> results = together(List.of(unlinkGoogle, unlinkApple));

            assertThat(statuses(results)).as("round %d: %s", round, results).containsExactlyInAnyOrder(200, 409);
            assertThat(identityCount(account.id())).as("round %d: one identity survives", round).isOne();
            ResponseEntity<String> loser = results.stream().filter(r -> r.getStatusCode().value() == 409).findFirst()
                    .orElseThrow();
            assertThat(errorCode(json(loser))).isEqualTo("LAST_SIGN_IN_METHOD");
        }
    }

    @Test
    @DisplayName("password + Google account: two parallel unlinks of Google — one 200, the other 404 IDENTITY_NOT_FOUND; the password stays")
    void should_answerOne200AndOne404_when_sameProviderUnlinkedTwiceInParallel() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Account account = passwordAndGoogleAccount();
            Callable<ResponseEntity<String>> unlink = () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

            List<ResponseEntity<String>> results = together(List.of(unlink, unlink));

            assertThat(statuses(results)).as("round %d: %s", round, results).containsExactlyInAnyOrder(200, 404);
            assertThat(identityCount(account.id())).isZero();
            assertThat(methods(account.id())).as("the password is the surviving method").isOne();
        }
    }

    @Test
    @DisplayName("Google-only account: unlink races create-password — at least one method remains, the loser is a clean 4xx")
    void should_keepOneMethod_when_unlinkRacesCreatePassword() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String phone = newPhone();
            UUID id = seedAccount("CLIENT", null, false, phone, null);
            String sub = "g-" + UUID.randomUUID();
            linkIdentity(id, sub, "only-" + UUID.randomUUID() + "@gmail.com");
            String access = googleAccessToken(sub);
            String ticket = forgotTicket(phone, phone, false);
            Callable<ResponseEntity<String>> unlink = () -> unlink(access, "GOOGLE", null, googleReauth(freshToken(sub)));
            Callable<ResponseEntity<String>> createPassword = () -> resetPassword(ticket, NEW_PASSWORD);

            List<ResponseEntity<String>> results = together(List.of(unlink, createPassword));

            assertThat(results).as("round %d: no 5xx", round).allSatisfy(r -> assertThat(r.getStatusCode().is4xxClientError()
                    || r.getStatusCode().is2xxSuccessful()).as(r.getBody()).isTrue());
            assertThat(results.get(1).getStatusCode().value()).as("the password write always lands").isEqualTo(200);
            assertThat(signInMethods(id)).as("round %d: unlink lost, so both methods remain", round)
                    .containsExactlyInAnyOrder("GOOGLE", "PASSWORD");
            assertThat(statuses(results).get(0)).as("unlink: 409 (it ran first) or 400 (its step-up basis changed)")
                    .isIn(400, 409);
        }
    }

    @Test
    @DisplayName("password + Google account: unlink races a link of another Google — the password keeps one method, the link is 201 or 409, never a 5xx")
    void should_keepOneMethod_when_unlinkRacesLink() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Account account = passwordAndGoogleAccount();
            String newSub = "g-" + UUID.randomUUID();
            String idToken = googleToken(newSub).claim("email", "n" + round + "@gmail.com")
                    .claim("nonce", UUID.randomUUID().toString()).rs256();
            Callable<ResponseEntity<String>> unlink = () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);
            Callable<ResponseEntity<String>> link = () -> link(account.accessToken(), idToken, FIXTURE_PASSWORD, null);

            List<ResponseEntity<String>> results = together(List.of(unlink, link));

            assertThat(results.get(0).getStatusCode().value()).as(results.get(0).getBody()).isEqualTo(200);
            assertThat(results.get(1).getStatusCode().value()).as(results.get(1).getBody()).isIn(201, 409);
            if (results.get(1).getStatusCode().value() == 409) {
                assertThat(errorCode(json(results.get(1)))).isEqualTo("IDENTITY_ALREADY_LINKED");
            }
            assertThat(signInMethods(account.id())).as("round %d: exact method set", round)
                    .containsExactlyInAnyOrderElementsOf(results.get(1).getStatusCode().value() == 201
                            ? List.of("GOOGLE", "PASSWORD") : List.of("PASSWORD"));
            assertThat(identityCount(account.id())).as("at most one Google identity").isLessThanOrEqualTo(1);
        }
    }

    @Test
    @DisplayName("password + Google account: unlink races account deletion — the account ends deleted with no identity rows, the unlink is 200 or a clean 4xx")
    void should_endDeletedAndClean_when_unlinkRacesAccountDeletion() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Account account = passwordAndGoogleAccount();
            Callable<ResponseEntity<String>> unlink = () -> unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);
            Callable<ResponseEntity<String>> delete = () -> exchangeAs(account.accessToken(), HttpMethod.DELETE, ME_URL, null);

            List<ResponseEntity<String>> results = together(List.of(unlink, delete));

            assertThat(results.get(1).getStatusCode().value()).as("deletion: %s", results.get(1).getBody()).isEqualTo(204);
            assertThat(results.get(0).getStatusCode().value()).as(results.get(0).getBody()).isIn(200, 401, 404);
            assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).as("round %d", round).isZero();
            assertThat(identityCount(account.id())).isZero();
            assertThat(refreshTokenRows(account.id())).isZero();
        }
    }
}
