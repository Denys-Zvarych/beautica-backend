package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** B673 (R-BQ21) — concurrent links resolve to one winner and one clean 409 (B672 D16 mapping), never a 500. */
@DisplayName("POST /users/me/identities/google — concurrent links (B673, D11)")
class IdentityLinkConcurrencyIT extends AbstractIdentityIT {

    private String newGoogleToken(String sub, String email) {
        return googleToken(sub).claim("email", email).claim("nonce", UUID.randomUUID().toString()).rs256();
    }

    @Test
    @DisplayName("two accounts link the same Google sub at once: one 201, one 409 IDENTITY_IN_USE; the sub lives on one account")
    void should_answerOne201AndOne409InUse_when_twoAccountsLinkSameSub() throws Exception {
        Account first = passwordAccount("CLIENT");
        Account second = passwordAccount("CLIENT");
        String sub = "g-" + UUID.randomUUID();
        Callable<ResponseEntity<String>> linkFirst = () -> link(first.accessToken(), newGoogleToken(sub, "same@gmail.com"),
                FIXTURE_PASSWORD, null);
        Callable<ResponseEntity<String>> linkSecond = () -> link(second.accessToken(), newGoogleToken(sub, "same@gmail.com"),
                FIXTURE_PASSWORD, null);

        List<ResponseEntity<String>> results = together(List.of(linkFirst, linkSecond));

        assertThat(results).extracting(r -> r.getStatusCode().value()).as(results.toString())
                .containsExactlyInAnyOrder(201, 409);
        ResponseEntity<String> loser = results.stream().filter(r -> r.getStatusCode().value() == 409).findFirst().orElseThrow();
        assertThat(errorCode(json(loser))).isEqualTo("IDENTITY_IN_USE");
        assertThat(count("SELECT count(*) FROM user_identity WHERE provider = 'GOOGLE' AND subject = ?", sub)).isOne();
        assertThat(identityCount(first.id()) + identityCount(second.id())).isOne();
    }

    @Test
    @DisplayName("one account links two different Google subs at once: one 201, one 409 IDENTITY_ALREADY_LINKED; one identity row")
    void should_answerOne201AndOne409AlreadyLinked_when_oneAccountLinksTwoSubs() throws Exception {
        Account account = passwordAccount("CLIENT");
        Callable<ResponseEntity<String>> linkA = () -> link(account.accessToken(),
                newGoogleToken("g-" + UUID.randomUUID(), "a@gmail.com"), FIXTURE_PASSWORD, null);
        Callable<ResponseEntity<String>> linkB = () -> link(account.accessToken(),
                newGoogleToken("g-" + UUID.randomUUID(), "b@gmail.com"), FIXTURE_PASSWORD, null);

        List<ResponseEntity<String>> results = together(List.of(linkA, linkB));

        assertThat(results).extracting(r -> r.getStatusCode().value()).as(results.toString())
                .containsExactlyInAnyOrder(201, 409);
        ResponseEntity<String> loser = results.stream().filter(r -> r.getStatusCode().value() == 409).findFirst().orElseThrow();
        assertThat(errorCode(json(loser))).isEqualTo("IDENTITY_ALREADY_LINKED");
        assertThat(identityCount(account.id())).isOne();
    }
}
