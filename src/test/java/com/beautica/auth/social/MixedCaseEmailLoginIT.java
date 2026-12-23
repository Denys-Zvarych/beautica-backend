package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Characterization: passes before V283 too. It pins the AuthService lower-casing that V283 relies on. */
@DisplayName("A lower-case stored email signs in however the user types its case (B689 D2)")
class MixedCaseEmailLoginIT extends AbstractIdentityIT {

    @Test
    @DisplayName("an email typed in mixed case signs in")
    void should_signIn_when_emailTypedInMixedCase() {
        String email = newEmail().toLowerCase(Locale.ROOT);
        seedAccount("CLIENT", email, true, null, FIXTURE_PASSWORD);

        assertThat(post(LOGIN_URL, Map.of("identifier", email.toUpperCase(Locale.ROOT),
                "password", FIXTURE_PASSWORD)).getStatusCode().value()).isEqualTo(200);
    }
}
