package com.beautica.auth.social;

import com.beautica.user.AccountIdentityCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * B673 (D6, D7, SUP-79, AUTH-E09, R-BQ24) — account deletion removes the identities and runs the cleanup hook, through
 * ALL THREE deletion services: CLIENT ({@code ClientAccountDeletionService}), SALON_OWNER
 * ({@code OwnerAccountSelfDeletionService}) and SALON_ADMIN / SALON_MASTER / INDEPENDENT_MASTER
 * ({@code StaffAccountSelfDeletionService}). {@code DELETE /users/me} takes no password.
 */
@DisplayName("DELETE /users/me — identity cleanup hook, cascade, rollback on a failing hook, all deletion services (B673, D6)")
class AccountDeletionIdentityIT extends AbstractIdentityIT {

    @MockitoBean
    private AccountIdentityCleanup cleanup;

    @AfterEach
    void resetHook() {
        reset(cleanup);
    }

    /** A no-password Google-only account of {@code role}; the two master roles also get the profile row they act through. */
    private Account accountOf(String role) {
        Account account = googleOnlyAccount(role);
        if ("SALON_MASTER".equals(role)) {
            jdbcTemplate.update("INSERT INTO masters (id, user_id, salon_id, master_type, avg_rating, review_count, "
                    + "is_active, created_at, updated_at) VALUES (?, ?, ?, 'SALON_MASTER', 0.00, 0, true, NOW(), NOW())",
                    UUID.randomUUID(), account.id(), newSalon().salonId());
        } else if ("INDEPENDENT_MASTER".equals(role)) {
            jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, avg_rating, review_count, is_active, "
                    + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0.00, 0, true, NOW(), NOW())",
                    UUID.randomUUID(), account.id());
        }
        return account;
    }

    private ResponseEntity<String> deleteMe(String token) {
        return exchangeAs(token, HttpMethod.DELETE, ME_URL, null);
    }

    @ParameterizedTest(name = "role {0}")
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "SALON_ADMIN", "SALON_MASTER", "INDEPENDENT_MASTER"})
    @DisplayName("a no-password account deletes with no password: 204, identity rows gone, old access token 401, the same Google sub is SIGNUP_REQUIRED")
    void should_deleteAndCascadeIdentities_when_noPasswordAccount(String role) {
        Account account = accountOf(role);

        ResponseEntity<String> response = deleteMe(account.accessToken());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).isZero();
        assertThat(identityCount(account.id())).isZero();
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ?", account.sub())).isZero();
        assertThat(list(account.accessToken()).getStatusCode().value()).as("old access token rejected").isEqualTo(401);
        ResponseEntity<String> signIn = googleSignIn(freshToken(account.sub()));
        assertThat(data(signIn).at("/outcome").asText()).isEqualTo("SIGNUP_REQUIRED");
    }

    @ParameterizedTest(name = "role {0}")
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "SALON_ADMIN", "SALON_MASTER", "INDEPENDENT_MASTER"})
    @DisplayName("the hook is called exactly once with the user id, while the user row and its identity still exist")
    void should_callHookOnceBeforeDelete_when_accountDeleted(String role) {
        Account account = accountOf(role);
        List<int[]> seenAtHookTime = new ArrayList<>();
        doAnswer(invocation -> {
            seenAtHookTime.add(new int[]{count("SELECT count(*) FROM users WHERE id = ?", account.id()),
                    identityCount(account.id())});
            return null;
        }).when(cleanup).beforeUserDelete(any(UUID.class));

        ResponseEntity<String> response = deleteMe(account.accessToken());

        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(204);
        verify(cleanup, times(1)).beforeUserDelete(account.id());
        assertThat(seenAtHookTime).as("hook ran before the delete: user and identity rows still present").hasSize(1);
        assertThat(seenAtHookTime.get(0)).containsExactly(1, 1);
    }

    @ParameterizedTest(name = "role {0}")
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "SALON_ADMIN", "SALON_MASTER", "INDEPENDENT_MASTER"})
    @DisplayName("a throwing hook rolls the whole deletion back: 500, the user, the identity and the session still exist")
    void should_rollBack_when_hookThrows(String role) {
        Account account = accountOf(role);
        doThrow(new IllegalStateException("revocation queue down")).when(cleanup).beforeUserDelete(any(UUID.class));

        ResponseEntity<String> response = deleteMe(account.accessToken());

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).isOne();
        assertThat(identityCount(account.id())).isOne();
        assertThat(list(account.accessToken()).getStatusCode().value()).as("session intact").isEqualTo(200);
    }

    @Test
    @DisplayName("a password account with Google deletes too (no password sent); its refresh tokens go with it")
    void should_deleteWithoutPassword_when_passwordAccountHasGoogle() {
        Account account = passwordAndGoogleAccount();

        ResponseEntity<String> response = deleteMe(account.accessToken());

        assertThat(response.getStatusCode().value()).isEqualTo(204);
        assertThat(identityCount(account.id())).isZero();
        assertThat(refreshTokenRows(account.id())).isZero();
        verify(cleanup, times(1)).beforeUserDelete(account.id());
    }

    @Test
    @DisplayName("AUTH-E09: the same Google sub signs up as a brand-new account with a NEW id; nothing relinks")
    void should_createNewAccountWithNewId_when_sameGoogleSubSignsUpAfterDeletion() {
        Account account = googleOnlyAccount();
        assertThat(deleteMe(account.accessToken()).getStatusCode().value()).isEqualTo(204);
        String socialTicket = signupTicket(account.sub());
        Map<String, Object> body = new java.util.HashMap<>(consent(Map.of("socialTicket", socialTicket,
                "registrationTicket", ticketFor(newPhone()), "role", "CLIENT", "firstName", "Олена")));
        body.put("lastName", "Коваль");

        ResponseEntity<String> registered = post(REGISTER_URL, body);

        assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(201);
        String newId = data(registered).at("/userId").asText();
        assertThat(newId).isNotEqualTo(account.id().toString());
        assertThat(count("SELECT count(*) FROM user_identity WHERE subject = ? AND user_id = ?", account.sub(),
                UUID.fromString(newId))).isOne();
        assertThat(count("SELECT count(*) FROM users WHERE id = ?", account.id())).isZero();
    }
}
