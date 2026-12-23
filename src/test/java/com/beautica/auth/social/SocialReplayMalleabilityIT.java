package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;

import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.auth.social.dto.ReauthTokenDto;
import com.beautica.auth.social.support.SocialFixtures;
import com.beautica.user.security.ReauthCheck;
import io.jsonwebtoken.Jwts;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("ID-token replay guard cannot be bypassed by re-spelling the signature (B687, D1)")
class SocialReplayMalleabilityIT extends AbstractIdentityIT {

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ReauthCheck reauthCheck;

    private static boolean jjwtAccepts(String token) {
        try {
            Jwts.parser().verifyWith(OidcTokenFixture.publicKey())
                    .clock(() -> java.util.Date.from(java.time.Instant.now())).clockSkewSeconds(3600)
                    .build().parseSignedClaims(token);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private double replays(String route) {
        var counter = meterRegistry.find("social.token.rejected").tags("reason", "REPLAY", "route", route).counter();
        return counter == null ? 0 : counter.count();
    }

    private List<String> acceptedVariants(String token) {
        List<String> accepted = new ArrayList<>(SocialFixtures.signatureVariants(token));
        accepted.remove(token);
        accepted.removeIf(v -> !jjwtAccepts(v));
        assertThat(accepted).as("malleability not reproducible").isNotEmpty();
        return accepted;
    }

    @Test
    @DisplayName("sign-in: every one of the 15 other spellings is 401; the ones JJWT accepts are counted as REPLAY")
    void should_refuseEveryVariant_when_tokenAlreadyUsed(CapturedOutput output) {
        String token = googleToken().claim("email", "m-" + java.util.UUID.randomUUID() + "@example.com").rs256();
        List<String> accepted = acceptedVariants(token);
        assertThat200(googleSignIn(token));
        double before = replays("PUBLIC");

        List<Integer> statuses = new ArrayList<>();
        int ip = 1;
        for (String variant : SocialFixtures.signatureVariants(token).subList(1, 16)) {
            statuses.add(postFrom("10.200.0." + ip++, GOOGLE_URL, Map.of("idToken", variant)).getStatusCode().value());
        }

        assertThat(statuses).hasSize(15).containsOnly(401);
        assertThat(replays("PUBLIC") - before).isEqualTo(accepted.size());
        assertThat(output).contains("social_token_rejected reason=REPLAY route=PUBLIC");
    }

    @Test
    @DisplayName("other encodings (padding, +//, whitespace) are 401, never 200 or 500")
    void should_refuseOtherEncodings_when_tokenAlreadyUsed() {
        String token = googleToken().claim("email", "e-" + java.util.UUID.randomUUID() + "@example.com").rs256();
        assertThat200(googleSignIn(token));

        List<Integer> statuses = SocialFixtures.otherEncodings(token).stream()
                .map(variant -> googleSignIn(variant).getStatusCode().value()).toList();

        assertThat(statuses).containsOnly(401);
    }

    @Test
    @DisplayName("step-up: every accepted re-spelling of an already used re-auth token is REAUTH_INVALID")
    void should_refuseVariantOnStepUp_when_tokenAlreadyUsed() {
        Account account = googleOnlyAccount();
        String token = googleToken(account.sub()).claim("nonce", "step-up").rs256();
        List<String> accepted = acceptedVariants(token);
        ReauthTokenDto first = new ReauthTokenDto(SocialProvider.GOOGLE, token);
        assertThat(reauthCheck.verify(account.id(), null, null, first)).isEqualTo(ReauthCheck.Result.OK);

        List<ReauthCheck.Result> results = accepted.stream()
                .map(v -> reauthCheck.verify(account.id(), null, null, new ReauthTokenDto(SocialProvider.GOOGLE, v)))
                .toList();

        assertThat(results).containsOnly(ReauthCheck.Result.REAUTH_INVALID);
        assertThat(replays("REAUTH")).isGreaterThanOrEqualTo(accepted.size());
    }

    @Test
    @DisplayName("link: a re-spelled, already used token is 400")
    void should_refuseVariantOnLink_when_tokenAlreadyUsed() {
        Account first = passwordAccount("CLIENT");
        Account second = passwordAccount("CLIENT");
        String token = googleToken().rs256();
        List<String> accepted = acceptedVariants(token);
        assertThat(link(first.accessToken(), token, FIXTURE_PASSWORD, null).getStatusCode().value()).isEqualTo(201);

        ResponseEntity<String> replay = link(second.accessToken(), accepted.get(0), FIXTURE_PASSWORD, null);

        assertThat(replay.getStatusCode().value()).isEqualTo(400);
        assertThat(identityCount(second.id())).isZero();
    }
}
