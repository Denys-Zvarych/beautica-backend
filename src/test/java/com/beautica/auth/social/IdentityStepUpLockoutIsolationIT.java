package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B673 (S1, AUTH-D26 c), B689 (D16) — a session holder on another network cannot keep the owner from unlinking with a
 * fresh sign-in, and the AUTH-D19 lockout never refuses a step-up. The request limit stays per account and network.
 */
@DisplayName("identity step-up: other networks and AUTH-D19 never keep the owner out (B673 S1, B689 D16)")
class IdentityStepUpLockoutIsolationIT extends AbstractIdentityIT {

    private static final int CAP = 10;
    private static final String WRONG = "Wr0ng!Passw0rd#";

    private String freshIp() {
        int n = Math.abs(UUID.randomUUID().hashCode());
        return "172.30." + (n / 250 % 250) + "." + (n % 250 + 1);
    }

    @Test
    @DisplayName("an attacker session on another network, 10 wrong passwords, does not stop the owner's unlink from a fresh sign-in")
    void should_unlinkForOwner_when_attackerOnOtherNetworkExhaustedLockoutAndBucket() {
        Account account = passwordAndGoogleAccount();
        String attackerIp = freshIp();
        String ownerIp = freshIp();
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < CAP; i++) {
            assertThat(unlinkFrom(attackerIp, account.accessToken(), "GOOGLE", WRONG).getStatusCode().value())
                    .isEqualTo(400);
        }
        assertThat(unlinkFrom(attackerIp, account.accessToken(), "GOOGLE", WRONG).getStatusCode().value())
                .as("attacker's 11th: the 10th ended this session").isEqualTo(401);
        clock.advance(Duration.ofSeconds(1));

        ResponseEntity<String> owner = unlinkFrom(ownerIp, accessToken(account.email()), "GOOGLE", FIXTURE_PASSWORD);

        assertThat(owner.getStatusCode().value()).as(owner.getBody()).isEqualTo(200);
        assertThat(identityCount(account.id())).isZero();
    }

    @Test
    @DisplayName("an AUTH-D19 lockout (10 wrong passwords on the phone-verify path) does not refuse the owner's unlink")
    void should_unlinkForOwner_when_authD19LockoutTripped() {
        String email = newEmail();
        UUID id = seedAccount("CLIENT", email, true, newPhone(), FIXTURE_PASSWORD);
        linkIdentity(id, "g-" + UUID.randomUUID(), "d19-" + UUID.randomUUID() + "@gmail.com");
        String token = accessToken(email);
        String newEmail = newEmail();
        postAs(token, "/api/v1/users/me/email/request-code", Map.of("email", newEmail));
        String code = mailedCodeTo(newEmail);
        for (int i = 0; i < CAP; i++) {
            postAs(token, "/api/v1/users/me/phone/otp/verify",
                    Map.of("phone", newPhone(), "code", "123456", "currentPassword", WRONG));
        }
        ResponseEntity<String> d19 = postAs(token, "/api/v1/users/me/email/verify",
                Map.of("email", newEmail, "code", code, "currentPassword", FIXTURE_PASSWORD));
        assertThat(errorCode(json(d19))).as("AUTH-D19 is locked").isEqualTo("CURRENT_PASSWORD_INVALID");
        clock.advance(Duration.ofSeconds(5));

        ResponseEntity<String> owner = unlinkFrom(freshIp(), token, "GOOGLE", FIXTURE_PASSWORD);

        assertThat(owner.getStatusCode().value()).as(owner.getBody()).isEqualTo(200);
        assertThat(identityCount(id)).isZero();
    }

    @Test
    @DisplayName("request limit: the same IPv6 /64 shares the 10 / 15 min bucket, so even a fresh sign-in there is 429")
    void should_refuseOwner_when_attackerOnSameIpv6Prefix() {
        Account account = passwordAndGoogleAccount();
        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < CAP; i++) {
            assertThat(unlinkFrom("2001:db8:1::2", account.accessToken(), "GOOGLE", WRONG).getStatusCode().value())
                    .isEqualTo(400);
        }
        clock.advance(Duration.ofSeconds(1));

        ResponseEntity<String> owner =
                unlinkFrom("2001:db8:1::1", accessToken(account.email()), "GOOGLE", FIXTURE_PASSWORD);

        assertThat(owner.getStatusCode().value()).as(owner.getBody()).isEqualTo(429);
        assertThat(identityCount(account.id())).isOne();
    }
}
