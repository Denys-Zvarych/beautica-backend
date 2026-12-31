package com.beautica.notification.telegram.account;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Phase 772 — {@code telegram_account_link_tokens}. Unscoped: the services decide who may touch which row. */
public interface TelegramAccountLinkTokenRepository extends JpaRepository<TelegramAccountLinkToken, byte[]> {

    /** The token's account, without a lock and without caching the entity (D22: users are locked first). */
    @Query("SELECT t.userId FROM TelegramAccountLinkToken t WHERE t.tokenHash = :tokenHash")
    Optional<UUID> findUserIdByTokenHash(@Param("tokenHash") byte[] tokenHash);

    /** The accounts of the chat's waiting (claimed, unfinished) tokens, newest claim first. */
    @Query("""
            SELECT t.userId FROM TelegramAccountLinkToken t
             WHERE t.claimedChatId = :chatId AND t.finishedAt IS NULL
             ORDER BY t.claimedAt DESC
            """)
    List<UUID> findWaitingUserIds(@Param("chatId") long chatId);

    /** The accounts of every token the chat claimed, finished ones included. */
    @Query("SELECT DISTINCT t.userId FROM TelegramAccountLinkToken t WHERE t.claimedChatId = :chatId")
    List<UUID> findUserIdsByClaimedChat(@Param("chatId") long chatId);

    /** The target token and the chat's waiting tokens, locked in {@code token_hash} order. */
    @Query(value = """
            SELECT t.* FROM telegram_account_link_tokens t
             WHERE t.token_hash = :tokenHash OR (t.claimed_chat_id = :chatId AND t.finished_at IS NULL)
             ORDER BY t.token_hash
             FOR UPDATE
            """, nativeQuery = true)
    List<TelegramAccountLinkToken> lockClaimRows(@Param("tokenHash") byte[] tokenHash, @Param("chatId") long chatId);

    /** The chat's newest waiting token, locked (expired ones too: the answer is then "bad link"). */
    @Query(value = """
            SELECT t.* FROM telegram_account_link_tokens t
             WHERE t.claimed_chat_id = :chatId AND t.finished_at IS NULL
             ORDER BY t.claimed_at DESC
             LIMIT 1
             FOR UPDATE
            """, nativeQuery = true)
    Optional<TelegramAccountLinkToken> lockWaiting(@Param("chatId") long chatId);

    /**
     * D3 — deletes the live tokens of one account and place ({@code appSettings}: no booking id) beyond the newest
     * {@code keep}, claimed ones kept longest. Called with {@code cap - 1} before an insert, under the user row lock.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens
             WHERE token_hash IN (
                   SELECT token_hash FROM telegram_account_link_tokens
                    WHERE user_id = :userId AND (booking_id IS NULL) = :appSettings
                      AND finished_at IS NULL AND expires_at > :now
                    ORDER BY (claimed_chat_id IS NOT NULL) DESC, created_at DESC, token_hash
                   OFFSET :keep)
               AND finished_at IS NULL
            """, nativeQuery = true)
    int deleteLiveBeyondNewest(@Param("userId") UUID userId, @Param("appSettings") boolean appSettings,
                               @Param("now") Instant now, @Param("keep") int keep);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE FROM telegram_account_link_tokens WHERE user_id = :userId", nativeQuery = true)
    int deleteByUser(@Param("userId") UUID userId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE FROM telegram_account_link_tokens WHERE claimed_chat_id = :chatId", nativeQuery = true)
    int deleteByClaimedChat(@Param("chatId") long chatId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens WHERE claimed_chat_id = :chatId AND finished_at IS NULL
            """, nativeQuery = true)
    int deleteWaitingByChat(@Param("chatId") long chatId);

    /** One bounded batch of tokens (any state) expired before {@code cutoff}; never waits. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = """
            WITH doomed AS MATERIALIZED (
                SELECT token_hash FROM telegram_account_link_tokens
                 WHERE expires_at < :cutoff
                 ORDER BY expires_at
                 LIMIT :limit
                 FOR UPDATE SKIP LOCKED
            )
            DELETE FROM telegram_account_link_tokens t USING doomed WHERE t.token_hash = doomed.token_hash
            """, nativeQuery = true)
    int deleteExpiredBatchBefore(@Param("cutoff") Instant cutoff, @Param("limit") int limit);
}
