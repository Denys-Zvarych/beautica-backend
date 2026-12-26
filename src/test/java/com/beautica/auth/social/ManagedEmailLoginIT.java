package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("The notifications email is the email sign-in identifier: it follows the provider and back (B689 rule 9)")
class ManagedEmailLoginIT extends AbstractIdentityIT {

    private int login(String identifier) {
        return post(LOGIN_URL, Map.of("identifier", identifier, "password", FIXTURE_PASSWORD))
                .getStatusCode().value();
    }

    @Test
    @DisplayName("sign-in works with the provider email, and with the own email again after unlink")
    void should_signInWithProviderEmail_thenWithOwnEmailAfterUnlink() {
        Account account = passwordAccount("CLIENT");
        String google = "y-" + UUID.randomUUID() + "@gmail.com";
        assertThat(link(account.accessToken(), googleToken().claim("email", google).rs256(), FIXTURE_PASSWORD, null)
                .getStatusCode().value()).isEqualTo(201);
        clock.advance(Duration.ofSeconds(1));

        assertThat(login(google)).isEqualTo(200);
        assertThat(login(account.email())).isEqualTo(401);

        assertThat200(unlink(account.accessToken(), "GOOGLE", FIXTURE_PASSWORD, null));

        assertThat(login(account.email())).isEqualTo(200);
        assertThat(login(google)).isEqualTo(401);
    }
}
