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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=40")
@Import({TestSecurityConfig.class, MutableTestClockConfig.class})
@DisplayName("SocialSignupTicketService — real Postgres: single use, expiry, binding, burn (B671, D8)")
class SocialSignupTicketServiceIT extends AbstractIntegrationTest {

    @Autowired
    private SocialSignupTicketService service;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private MutableTestClock clock;

    private static SocialTicketIdentity identity(SocialProvider provider) {
        return new SocialTicketIdentity(provider, "sub-" + UUID.randomUUID(), "ann@example.com", true, false,
                "Ann", "Koval", null);
    }

    private UUID insertUser() {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, 'x', 'CLIENT', true, false)", id, id + "@example.com");
        return id;
    }

    private SocialSignupTicket consume(String raw, SocialTicketPurpose purpose, SocialProvider provider) {
        return tx.execute(s -> service.consume(raw, purpose, provider));
    }

    @BeforeEach
    void resetClock() {
        clock.set(MutableTestClockConfig.START);
    }

    @Test
    @DisplayName("an issued SIGNUP ticket is consumed once; the second redeem fails")
    void should_consumeOnce_when_issued() {
        String raw = service.issueSignup(identity(SocialProvider.GOOGLE));

        SocialSignupTicket first = consume(raw, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE);

        assertThat(first.getSubject()).startsWith("sub-");
        assertThatThrownBy(() -> consume(raw, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE))
                .isInstanceOf(SocialTicketInvalidException.class);
    }

    @Test
    @DisplayName("only the hash is stored, never the raw ticket")
    void should_storeHashOnly() {
        String raw = service.issueSignup(identity(SocialProvider.GOOGLE));

        Integer rawHits = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM social_signup_ticket WHERE token_hash = ?", Integer.class, raw);

        assertThat(rawHits).isZero();
    }

    @Test
    @DisplayName("expiry boundary: redeemable at 14:59, not at 15:01")
    void should_expireAfterFifteenMinutes() {
        String early = service.issueSignup(identity(SocialProvider.GOOGLE));
        String late = service.issueSignup(identity(SocialProvider.GOOGLE));

        clock.advance(Duration.ofMinutes(14).plusSeconds(59));
        assertThat(consume(early, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE)).isNotNull();

        clock.advance(Duration.ofSeconds(2));
        assertThatThrownBy(() -> consume(late, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE))
                .isInstanceOf(SocialTicketInvalidException.class);
    }

    @Test
    @DisplayName("unknown, blank, malformed, wrong-purpose and wrong-provider all give the same failure")
    void should_giveOneGenericFailure() {
        String raw = service.issueSignup(identity(SocialProvider.GOOGLE));
        List<Runnable> attempts = List.of(
                () -> consume("no-such-ticket", SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE),
                () -> consume("", SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE),
                () -> consume(null, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE),
                () -> consume("%%%\u0000", SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE),
                () -> consume(raw, SocialTicketPurpose.ACCOUNT_EXISTS, SocialProvider.GOOGLE),
                () -> consume(raw, SocialTicketPurpose.SIGNUP, SocialProvider.APPLE));

        List<String> messages = new ArrayList<>();
        for (Runnable attempt : attempts) {
            assertThatThrownBy(attempt::run).isInstanceOf(SocialTicketInvalidException.class)
                    .satisfies(e -> messages.add(e.getMessage()));
        }

        assertThat(messages).hasSize(6).containsOnly(messages.get(0));
        assertThat(consume(raw, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE)).as("failed attempts burned nothing")
                .isNotNull();
    }

    @Test
    @DisplayName("an ACCOUNT_EXISTS ticket cannot be redeemed as SIGNUP")
    void should_rejectAccountExistsTicket_when_redeemedAsSignup() {
        UUID userId = insertUser();
        String raw = service.issueAccountExists(identity(SocialProvider.GOOGLE), userId);

        assertThatThrownBy(() -> consume(raw, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE))
                .isInstanceOf(SocialTicketInvalidException.class);
        SocialSignupTicket ticket = consume(raw, SocialTicketPurpose.ACCOUNT_EXISTS, null);
        assertThat(ticket.getMatchedUserId()).isEqualTo(userId);
    }

    @Test
    @DisplayName("promoteToAccountExists turns a SIGNUP ticket into link-login for that user")
    void should_promote() {
        UUID userId = insertUser();
        String raw = service.issueSignup(identity(SocialProvider.GOOGLE));

        tx.executeWithoutResult(s -> {
            SocialSignupTicket ticket = service.lock(raw, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE);
            service.promoteToAccountExists(ticket, userId);
        });

        assertThatThrownBy(() -> consume(raw, SocialTicketPurpose.SIGNUP, null))
                .isInstanceOf(SocialTicketInvalidException.class);
        assertThat(consume(raw, SocialTicketPurpose.ACCOUNT_EXISTS, null).getMatchedUserId()).isEqualTo(userId);
    }

    @Test
    @DisplayName("promote is refused for an ACCOUNT_EXISTS ticket and for a null user")
    void should_refusePromote_when_notSignupOrNoUser() {
        UUID userId = insertUser();
        String signup = service.issueSignup(identity(SocialProvider.GOOGLE));
        String existing = service.issueAccountExists(identity(SocialProvider.GOOGLE), userId);

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> service.promoteToAccountExists(
                service.lock(existing, SocialTicketPurpose.ACCOUNT_EXISTS, null), insertUser())))
                .isInstanceOf(SocialTicketInvalidException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> service.promoteToAccountExists(
                service.lock(signup, SocialTicketPurpose.SIGNUP, null), null)))
                .isInstanceOf(SocialTicketInvalidException.class);
        assertThat(consume(signup, SocialTicketPurpose.SIGNUP, null)).as("a refused promote changed nothing").isNotNull();
    }

    @Test
    @DisplayName("8 threads redeeming one ticket: exactly one wins")
    void should_haveExactlyOneWinner_when_eightThreadsRace() throws Exception {
        String raw = service.issueSignup(identity(SocialProvider.GOOGLE));
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger losses = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        consume(raw, SocialTicketPurpose.SIGNUP, SocialProvider.GOOGLE);
                        wins.incrementAndGet();
                    } catch (SocialTicketInvalidException e) {
                        losses.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(wins.get()).isEqualTo(1);
        assertThat(losses.get()).isEqualTo(threads - 1);
    }

    @Test
    @DisplayName("five wrong passwords burn the ticket; four do not")
    void should_burnTicket_when_fiveFailedAttempts() {
        UUID userId = insertUser();
        String raw = service.issueAccountExists(identity(SocialProvider.GOOGLE), userId);

        for (int i = 1; i <= 4; i++) {
            tx.executeWithoutResult(s -> service.recordFailedAttempt(
                    service.lock(raw, SocialTicketPurpose.ACCOUNT_EXISTS, SocialProvider.GOOGLE)));
        }
        assertThat(jdbcTemplate.queryForObject("SELECT failed_attempts FROM social_signup_ticket", Integer.class))
                .isEqualTo(4);

        tx.executeWithoutResult(s -> service.recordFailedAttempt(
                service.lock(raw, SocialTicketPurpose.ACCOUNT_EXISTS, SocialProvider.GOOGLE)));

        assertThatThrownBy(() -> consume(raw, SocialTicketPurpose.ACCOUNT_EXISTS, SocialProvider.GOOGLE))
                .isInstanceOf(SocialTicketInvalidException.class);
        assertThat(jdbcTemplate.queryForObject("SELECT consumed_at IS NOT NULL FROM social_signup_ticket",
                Boolean.class)).isTrue();
    }

    @Test
    @DisplayName("ck_social_ticket_match rejects ACCOUNT_EXISTS without a user and SIGNUP with one")
    void should_enforceMatchCheck() {
        UUID userId = insertUser();
        String insert = "INSERT INTO social_signup_ticket (id, token_hash, purpose, matched_user_id, provider, subject,"
                + " expires_at, created_at) VALUES (?, ?, ?, ?, 'GOOGLE', 's', now(), now())";

        assertThatThrownBy(() -> jdbcTemplate.update(insert, UUID.randomUUID(), "a".repeat(64), "ACCOUNT_EXISTS", null))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_social_ticket_match");
        assertThatThrownBy(() -> jdbcTemplate.update(insert, UUID.randomUUID(), "b".repeat(64), "SIGNUP", userId))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_social_ticket_match");
    }
}
