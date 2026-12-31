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

    /** The accounts of the chat's waiting (claimed, unfinished) share tokens, newest claim first; no questions. */
    @Query("""
            SELECT t.userId FROM TelegramAccountLinkToken t
             WHERE t.claimedChatId = :chatId AND t.finishedAt IS NULL AND t.questionPhoneHash IS NULL
             ORDER BY t.claimedAt DESC
            """)
    List<UUID> findWaitingUserIds(@Param("chatId") long chatId);

    /** The accounts of every token the chat claimed, finished ones and questions included. */
    @Query("SELECT DISTINCT t.userId FROM TelegramAccountLinkToken t WHERE t.claimedChatId = :chatId")
    List<UUID> findUserIdsByClaimedChat(@Param("chatId") long chatId);

    /** D25 — the account of the chat's open question, without a lock and without caching the entity. */
    @Query("""
            SELECT t.userId FROM TelegramAccountLinkToken t
             WHERE t.claimedChatId = :chatId AND t.questionPhoneHash IS NOT NULL
            """)
    Optional<UUID> findQuestionUserId(@Param("chatId") long chatId);

    /** The chat's open question, locked; at most one ({@code ux_tg_account_question_chat}). */
    @Query(value = """
            SELECT t.* FROM telegram_account_link_tokens t
             WHERE t.claimed_chat_id = :chatId AND t.question_phone_hash IS NOT NULL
             FOR UPDATE
            """, nativeQuery = true)
    Optional<TelegramAccountLinkToken> lockQuestion(@Param("chatId") long chatId);

    /** Ruling 28 — the chat's open question, unless its row is held ({@code SKIP LOCKED}: never waits). */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens
             WHERE token_hash IN (SELECT token_hash FROM telegram_account_link_tokens
                                   WHERE claimed_chat_id = :chatId AND question_phone_hash IS NOT NULL
                                   FOR UPDATE SKIP LOCKED)
            """, nativeQuery = true)
    int dropQuestion(@Param("chatId") long chatId);

    /** D25 — before a new question or a new account link: the chat's one and the account's one. */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens
             WHERE question_phone_hash IS NOT NULL AND (claimed_chat_id = :chatId OR user_id = :userId)
            """, nativeQuery = true)
    int deleteQuestions(@Param("chatId") long chatId, @Param("userId") UUID userId);

    @Modifying(flushAutomatically = true)
    @Query(value = "DELETE FROM telegram_account_link_tokens WHERE token_hash = :tokenHash", nativeQuery = true)
    int deleteByTokenHash(@Param("tokenHash") byte[] tokenHash);

    /** The target token and the chat's waiting share tokens, locked in {@code token_hash} order. */
    @Query(value = """
            SELECT t.* FROM telegram_account_link_tokens t
             WHERE t.token_hash = :tokenHash
                OR (t.claimed_chat_id = :chatId AND t.finished_at IS NULL AND t.question_phone_hash IS NULL)
             ORDER BY t.token_hash
             FOR UPDATE
            """, nativeQuery = true)
    List<TelegramAccountLinkToken> lockClaimRows(@Param("tokenHash") byte[] tokenHash, @Param("chatId") long chatId);

    /** The chat's newest waiting share token, locked (expired ones too: the answer is then "bad link"). */
    @Query(value = """
            SELECT t.* FROM telegram_account_link_tokens t
             WHERE t.claimed_chat_id = :chatId AND t.finished_at IS NULL AND t.question_phone_hash IS NULL
             ORDER BY t.claimed_at DESC
             LIMIT 1
             FOR UPDATE
            """, nativeQuery = true)
    Optional<TelegramAccountLinkToken> lockWaiting(@Param("chatId") long chatId);

    /**
     * D3 — deletes the live tokens of one account and place ({@code appSettings}: no booking id) beyond the newest
     * {@code keep}, claimed ones kept longest. A question is not counted. Called with {@code cap - 1} before an
     * insert, under the user row lock.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens
             WHERE token_hash IN (
                   SELECT token_hash FROM telegram_account_link_tokens
                    WHERE user_id = :userId AND (booking_id IS NULL) = :appSettings
                      AND finished_at IS NULL AND expires_at > :now AND question_phone_hash IS NULL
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

    /** The chat's waiting share tokens AND its open question (a block). */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens WHERE claimed_chat_id = :chatId AND finished_at IS NULL
            """, nativeQuery = true)
    int deleteWaitingByChat(@Param("chatId") long chatId);

    /** The chat's waiting share tokens only: a "Start" releases them, an open question stays (D3). */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            DELETE FROM telegram_account_link_tokens
             WHERE claimed_chat_id = :chatId AND finished_at IS NULL AND question_phone_hash IS NULL
            """, nativeQuery = true)
    int deleteWaitingSharesByChat(@Param("chatId") long chatId);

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
