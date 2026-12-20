package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B673 (R-BQ21) — the identity routes act on the JWT subject only: there is no id parameter to swap, a body field
 * naming another user is ignored, and one account's list / unlink never reads or changes another's rows or sessions.
 */
@DisplayName("/users/me/identities — user A can neither list nor unlink user B's identity (B673, IDOR)")
class IdentityIdorIT extends AbstractIdentityIT {

    @Test
    @DisplayName("A lists only A's identity; B's provider email and subject never appear in A's response")
    void should_listOnlyOwnIdentity_when_bothAccountsHaveGoogle() {
        Account a = passwordAndGoogleAccount();
        Account b = passwordAndGoogleAccount();

        ResponseEntity<String> listA = list(a.accessToken());

        assertThat(listA.getStatusCode().value()).isEqualTo(200);
        assertThat(data(listA)).hasSize(1);
        assertThat(listA.getBody()).doesNotContain(b.sub());
        assertThat(identityCount(b.id())).isOne();
    }

    @Test
    @DisplayName("A has no Google but B has: A's unlink is 404 IDENTITY_NOT_FOUND and B's identity and session are untouched")
    void should_return404AndTouchNothingOfB_when_aHasNoIdentity() {
        Account a = passwordAccount("CLIENT");
        Account b = passwordAndGoogleAccount();
        int bRefreshBefore = refreshTokenRows(b.id());

        ResponseEntity<String> response = unlink(a.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(errorCode(json(response))).isEqualTo("IDENTITY_NOT_FOUND");
        assertThat(identityCount(b.id())).isOne();
        assertThat(refreshTokenRows(b.id())).isEqualTo(bRefreshBefore);
        assertThat(list(b.accessToken()).getStatusCode().value()).as("B's session intact").isEqualTo(200);
    }

    @Test
    @DisplayName("A unlinks their own Google while B has one: only A's row and sessions change")
    void should_affectOnlyA_when_aUnlinksOwn() {
        Account a = passwordAndGoogleAccount();
        Account b = passwordAndGoogleAccount();
        int bRefreshBefore = refreshTokenRows(b.id());
        clock.advance(java.time.Duration.ofSeconds(5));

        ResponseEntity<String> response = unlink(a.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null);

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        assertThat(identityCount(a.id())).isZero();
        assertThat(identityCount(b.id())).isOne();
        assertThat(refreshTokenRows(b.id())).as("B's refresh tokens untouched").isEqualTo(bRefreshBefore);
        assertThat(list(b.accessToken()).getStatusCode().value()).as("B's old access token still valid").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_IDENTITY_UNLINKED'", b.id())).as("no notice for B").isZero();
    }

    @Test
    @DisplayName("a userId smuggled into the unlink body is ignored: B's identity survives")
    void should_ignoreForeignUserId_when_bodyNamesAnotherUser() {
        Account a = passwordAndGoogleAccount();
        Account b = passwordAndGoogleAccount();

        ResponseEntity<String> response = postAs(a.accessToken(), IDENTITIES_URL + "/GOOGLE/unlink",
                Map.of("currentPassword", FIXTURE_PASSWORD, "userId", b.id().toString()));

        assertThat(response.getStatusCode().value()).as(response.getBody()).isIn(200, 400);
        assertThat(identityCount(b.id())).as("B's identity never touched").isOne();
        assertThat(list(b.accessToken()).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @DisplayName("B's identity subject in the path is not a provider: 404 and B untouched")
    void should_return404_when_pathCarriesAnotherAccountsValue() {
        Account a = passwordAndGoogleAccount();
        Account b = passwordAndGoogleAccount();

        ResponseEntity<String> byId = unlink(a.accessToken(), b.id().toString(), FIXTURE_PASSWORD, null);
        ResponseEntity<String> bySub = unlink(a.accessToken(), b.sub(), FIXTURE_PASSWORD, null);

        assertThat(byId.getStatusCode().value()).isEqualTo(404);
        assertThat(bySub.getStatusCode().value()).isEqualTo(404);
        assertThat(identityCount(b.id())).isOne();
        assertThat(identityCount(a.id())).isOne();
    }

    @Test
    @DisplayName("without a token both routes are 401")
    void should_return401_when_unauthenticated() {
        ResponseEntity<String> list = restTemplate.getForEntity(IDENTITIES_URL, String.class);
        ResponseEntity<String> unlink = post(IDENTITIES_URL + "/GOOGLE/unlink", Map.of("currentPassword", FIXTURE_PASSWORD));

        assertThat(list.getStatusCode().value()).isEqualTo(401);
        assertThat(unlink.getStatusCode().value()).isEqualTo(401);
    }
}
