package com.beautica.auth.social;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.social.support.MutableTestClockConfig;
import com.beautica.config.TestSecurityConfig;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Import({TestSecurityConfig.class, MutableTestClockConfig.class})
@DisplayName("AuthReplayGuard + SocialAuthCleanupJob — real Postgres (B671, D4)")
class AuthReplayGuardIT extends AbstractIntegrationTest {

    @Autowired
    private AuthReplayGuard guard;

    @Autowired
    private SocialAuthCleanupJob cleanupJob;

    @Autowired
    private MutableTestClock clock;

    @org.springframework.boot.test.mock.mockito.MockBean
    private ProviderRevocationQueue revocationHook; // the real hook bean (B674); a mock keeps the batches observable

    private Instant inOneHour() {
        return clock.instant().plus(Duration.ofHours(1));
    }

    @BeforeEach
    void resetClock() {
        clock.set(MutableTestClockConfig.START);
    }

    @Test
    @DisplayName("firstUse is true once, then false")
    void should_detectReplay() {
        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "tok-1", inOneHour())).isTrue();
        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "tok-1", inOneHour())).isFalse();
    }

    @Test
    @DisplayName("the same value under another kind is independent")
    void should_scopeByKind() {
        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "same", inOneHour())).isTrue();

        assertThat(guard.firstUse(ReplayGuardKind.APPLE_ID_TOKEN, "same", inOneHour())).isTrue();
        assertThat(guard.consume(ReplayGuardKind.APPLE_NONCE, "same")).isFalse();
    }

    @Test
    @DisplayName("consume is true once, then false")
    void should_consumeOnce() {
        guard.firstUse(ReplayGuardKind.APPLE_NONCE, "n-1", inOneHour());

        assertThat(guard.consume(ReplayGuardKind.APPLE_NONCE, "n-1")).isTrue();
        assertThat(guard.consume(ReplayGuardKind.APPLE_NONCE, "n-1")).isFalse();
    }

    @Test
    @DisplayName("consume is false once the entry has expired")
    void should_notConsume_when_expired() {
        guard.firstUse(ReplayGuardKind.APPLE_NONCE, "n-2", inOneHour());

        clock.advance(Duration.ofHours(1).plusSeconds(1));

        assertThat(guard.consume(ReplayGuardKind.APPLE_NONCE, "n-2")).isFalse();
    }

    @Test
    @DisplayName("an expired, not-yet-swept row never blocks a legitimate first use")
    void should_allowFirstUse_when_previousEntryExpired() {
        guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "tok-2", inOneHour());
        clock.advance(Duration.ofHours(2));

        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "tok-2", inOneHour())).isTrue();
        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "tok-2", inOneHour())).isFalse();
    }

    @Test
    @DisplayName("only the hash is stored")
    void should_storeHashOnly() {
        guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "raw-token-value", inOneHour());

        assertThat(jdbcTemplate.queryForObject("SELECT key_hash FROM auth_replay_guard", String.class))
                .hasSize(64).isNotEqualTo("raw-token-value");
    }

    @Test
    @DisplayName("the cleanup job deletes expired replay rows and expired tickets, keeps live ones")
    void should_sweepExpiredRows() {
        guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "old", clock.instant().plusSeconds(60));
        guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "live", clock.instant().plus(Duration.ofHours(5)));
        insertTicket("old", clock.instant().plusSeconds(60));
        insertTicket("live", clock.instant().plus(Duration.ofHours(5)));
        clock.advance(Duration.ofHours(1));

        int[] deleted = cleanupJob.sweep();

        assertThat(deleted).containsExactly(1, 1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM auth_replay_guard", Integer.class)).isOne();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM social_signup_ticket", Integer.class)).isOne();
    }

    @Test
    @DisplayName("a token's guard row lives until exp + skew: still a replay at exp + 30 s")
    void should_stayReplay_when_withinSkewWindowAfterExp() {
        Instant exp = clock.instant().plus(Duration.ofHours(1));
        VerifiedIdToken token = new VerifiedIdToken("sub", clock.instant(), exp, java.util.Map.of());
        assertThat(token.replayGuardExpiry()).isEqualTo(exp.plusSeconds(60));
        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "jwt-1", token.replayGuardExpiry())).isTrue();

        clock.set(exp.plusSeconds(30));

        assertThat(guard.firstUse(ReplayGuardKind.GOOGLE_ID_TOKEN, "jwt-1", token.replayGuardExpiry())).isFalse();
    }

    @Test
    @DisplayName("the cleanup job hands expired Apple tokens to the revocation hook in batches of 500")
    void should_batchExpiredAppleTokens() {
        for (int i = 0; i < 501; i++) {
            jdbcTemplate.update("INSERT INTO social_signup_ticket (id, token_hash, purpose, provider, subject, "
                    + "apple_refresh_token_enc, apple_client_id, expires_at, created_at) VALUES (?, ?, 'SIGNUP', "
                    + "'APPLE', ?, ?, 'com.beautica.app', ?, now())", UUID.randomUUID(),
                    String.format("%064x", i), "apple-" + i, new byte[]{1, 2, 3},
                    java.sql.Timestamp.from(clock.instant().minus(Duration.ofHours(1))));
        }

        cleanupJob.sweep();

        org.mockito.ArgumentCaptor<java.util.List<ExpiredAppleTokenRevocationHook.ExpiredToken>> batches = org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        org.mockito.Mockito.verify(revocationHook, org.mockito.Mockito.times(2)).enqueue(batches.capture());
        assertThat(batches.getAllValues()).extracting(java.util.List::size).containsExactly(500, 1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM social_signup_ticket", Integer.class)).isZero();
    }

    private void insertTicket(String suffix, Instant expiresAt) {
        jdbcTemplate.update("INSERT INTO social_signup_ticket (id, token_hash, purpose, provider, subject, expires_at, "
                        + "created_at) VALUES (?, ?, 'SIGNUP', 'GOOGLE', ?, ?, now())", UUID.randomUUID(),
                String.format("%064x", suffix.hashCode() & 0xffffffffL), "s-" + suffix, java.sql.Timestamp.from(expiresAt));
    }
}
