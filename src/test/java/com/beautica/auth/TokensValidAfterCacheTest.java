package com.beautica.auth;

import com.beautica.user.TokensValidAfterRow;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Dedicated unit tests for {@link TokensValidAfterCache} — the read-through cache
 * backing the pre-reset-token-rejected guarantee. Previously only exercised indirectly
 * via a mock in {@code JwtAuthenticationFilterTest} and end-to-end via
 * {@code PasswordResetControllerIT}; neither proves this class's own read-through /
 * caching / invalidation contract in isolation.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TokensValidAfterCache — unit")
class TokensValidAfterCacheTest {

    private static final Logger log = LoggerFactory.getLogger(TokensValidAfterCacheTest.class);

    @Mock
    private UserRepository userRepository;

    private TokensValidAfterCache cache;

    @BeforeEach
    void setUp() {
        cache = new TokensValidAfterCache(userRepository);
    }

    @Test
    @DisplayName("get delegates to the repository on a cache miss and returns its result")
    void should_delegateToRepository_when_cacheMiss() {
        var userId = UUID.randomUUID();
        Instant resetInstant = Instant.parse("2025-06-01T12:00:00Z");
        log.debug("Arrange: repository has a stamped tokensValidAfter for userId={}", userId);
        when(userRepository.findTokensValidAfterRowById(userId))
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, resetInstant)));

        TokenValidityState result = cache.get(userId);

        assertThat(result)
                .as("get() must return exactly what the repository returned on a miss")
                .isEqualTo(new TokenValidityState.PresentAt(resetInstant));
    }

    @Test
    @DisplayName("get caches PRESENT_NO_RESET (never-reset user) so the repository is hit only once")
    void should_cachePresentNoReset_when_userNeverReset() {
        var userId = UUID.randomUUID();
        log.debug("Arrange: repository reports the row exists but has never been reset, userId={}", userId);
        when(userRepository.findTokensValidAfterRowById(userId))
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, null)));

        TokenValidityState first = cache.get(userId);
        TokenValidityState second = cache.get(userId);

        assertThat(first).isEqualTo(TokenValidityState.PRESENT_NO_RESET);
        assertThat(second).isEqualTo(TokenValidityState.PRESENT_NO_RESET);
        // This is the whole point of caching a value object rather than a bare nullable:
        // Caffeine's Cache#get(key, mappingFunction) does not cache a null return, which
        // would otherwise defeat the cache for every user who has never reset a password.
        verify(userRepository, times(1))
                .findTokensValidAfterRowById(userId);
    }

    /**
     * The phase 295 audit's HIGH-1 case at the cache boundary: a HARD-DELETED account must be
     * reported as {@link TokenValidityState#ABSENT}, distinct from the never-reset state above,
     * and that answer must itself be CACHED — a {@code null} mapping-function return would not be,
     * turning every replayed token from a deleted account into an uncached DB round trip.
     */
    @Test
    @DisplayName("get returns a CACHED ABSENT — never null — when the users row does not exist")
    void should_cacheAbsent_when_userRowDoesNotExist() {
        var userId = UUID.randomUUID();
        when(userRepository.findTokensValidAfterRowById(userId)).thenReturn(Optional.empty());

        TokenValidityState first = cache.get(userId);
        TokenValidityState second = cache.get(userId);

        assertThat(first).isEqualTo(TokenValidityState.ABSENT);
        assertThat(second).isEqualTo(TokenValidityState.ABSENT);
        assertThat(first)
                .as("ABSENT must be distinguishable from the never-reset state — collapsing the "
                        + "two is what let a deleted account keep authenticating")
                .isNotEqualTo(TokenValidityState.PRESENT_NO_RESET);
        verify(userRepository, times(1))
                .findTokensValidAfterRowById(userId);
    }

    @Test
    @DisplayName("get hits the repository only once across repeated calls for the same user (read-through cache)")
    void should_hitRepositoryOnlyOnce_when_getCalledRepeatedlyForSameUser() {
        var userId = UUID.randomUUID();
        Instant resetInstant = Instant.parse("2025-06-01T12:00:00Z");
        when(userRepository.findTokensValidAfterRowById(userId))
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, resetInstant)));

        cache.get(userId);
        cache.get(userId);
        cache.get(userId);

        verify(userRepository, times(1))
                .findTokensValidAfterRowById(userId);
    }

    @Test
    @DisplayName("get propagates a repository failure and caches nothing, so the next call reads again")
    void should_propagateAndNotCache_when_repositoryFails() {
        var userId = UUID.randomUUID();
        when(userRepository.findTokensValidAfterRowById(userId))
                .thenThrow(new DataAccessResourceFailureException("database is down"))
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, null)));

        assertThatThrownBy(() -> cache.get(userId)).isInstanceOf(DataAccessResourceFailureException.class);
        TokenValidityState next = cache.get(userId);

        assertThat(next).isEqualTo(TokenValidityState.PRESENT_NO_RESET);
        verify(userRepository, times(2)).findTokensValidAfterRowById(userId);
    }

    @Test
    @DisplayName("invalidate evicts the cached entry so the next get re-reads the repository")
    void should_reReadRepository_when_invalidateCalledAfterCachedGet() {
        var userId = UUID.randomUUID();
        Instant firstValue = Instant.parse("2025-06-01T12:00:00Z");
        Instant secondValue = Instant.parse("2025-06-02T08:30:00Z");
        log.debug("Arrange: repository returns firstValue, then secondValue after invalidate, for userId={}", userId);
        when(userRepository.findTokensValidAfterRowById(userId))
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, firstValue)))
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, secondValue)));

        TokenValidityState beforeInvalidate = cache.get(userId);
        cache.invalidate(userId);
        TokenValidityState afterInvalidate = cache.get(userId);

        assertThat(beforeInvalidate).isEqualTo(new TokenValidityState.PresentAt(firstValue));
        assertThat(afterInvalidate)
                .as("after invalidate(), the very next get() must re-read the fresh DB value "
                        + "rather than serve the stale cached one — this is the mechanism "
                        + "PasswordResetService relies on to make a reset take effect immediately")
                .isEqualTo(new TokenValidityState.PresentAt(secondValue));
        verify(userRepository, times(2))
                .findTokensValidAfterRowById(userId);
    }

    @Test
    @DisplayName("invalidate called while a load of the old value is still running — the next get reads the new value")
    void should_readNewValue_when_invalidateRacesARunningLoad() throws Exception {
        var userId = UUID.randomUUID();
        Instant oldValue = Instant.parse("2025-06-01T12:00:00Z");
        Instant newValue = Instant.parse("2025-06-02T08:30:00Z");
        var oldRead = new CountDownLatch(1);
        var finishLoad = new CountDownLatch(1);
        when(userRepository.findTokensValidAfterRowById(userId))
                .thenAnswer(invocation -> {
                    oldRead.countDown();
                    finishLoad.await(5, TimeUnit.SECONDS);
                    return Optional.of(new TokensValidAfterRow(userId, oldValue));
                })
                .thenReturn(Optional.of(new TokensValidAfterRow(userId, newValue)));
        var loader = new Thread(() -> cache.get(userId));
        var invalidator = new Thread(() -> cache.invalidate(userId));
        loader.start();
        assertThat(oldRead.await(5, TimeUnit.SECONDS)).isTrue();

        invalidator.start();
        awaitBlockedOrDone(invalidator);
        finishLoad.countDown();
        loader.join(5_000);
        invalidator.join(5_000);
        TokenValidityState next = cache.get(userId);

        assertThat(next).isEqualTo(new TokenValidityState.PresentAt(newValue));
    }

    /** Waits until {@code thread} is waiting on the running load's lock, or has already returned. */
    private static void awaitBlockedOrDone(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.TERMINATED) {
            assertThat(System.nanoTime()).as("invalidate neither blocked nor returned").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    @Test
    @DisplayName("invalidate does not affect the cached entry of a different user")
    void should_notAffectOtherUsers_when_invalidatingOneUser() {
        var userA = UUID.randomUUID();
        var userB = UUID.randomUUID();
        Instant valueA = Instant.parse("2025-06-01T12:00:00Z");
        Instant valueB = Instant.parse("2025-06-03T00:00:00Z");
        when(userRepository.findTokensValidAfterRowById(userA))
                .thenReturn(Optional.of(new TokensValidAfterRow(userA, valueA)));
        when(userRepository.findTokensValidAfterRowById(userB))
                .thenReturn(Optional.of(new TokensValidAfterRow(userB, valueB)));

        cache.get(userA);
        cache.get(userB);
        cache.invalidate(userA);
        cache.get(userA);
        cache.get(userB);

        // userA was re-read after invalidation (2 calls); userB's cached entry was
        // untouched (still just 1 call).
        verify(userRepository, times(2)).findTokensValidAfterRowById(userA);
        verify(userRepository, times(1)).findTokensValidAfterRowById(userB);
    }
}
