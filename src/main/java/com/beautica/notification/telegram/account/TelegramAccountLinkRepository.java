package com.beautica.notification.telegram.account;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 772 — {@code telegram_account_links}. Unscoped: {@link TelegramAccountLinkService} decides who may touch which
 * row, always after locking the user row (D22).
 */
public interface TelegramAccountLinkRepository extends JpaRepository<TelegramAccountLink, UUID> {

    /** The link and account columns a send is checked against (D2); {@code chatId} is {@code null} without a link. */
    interface LinkState {
        Long getChatId();

        String getLinkStatus();

        Instant getLinkedAt();

        byte[] getPhoneHash();

        String getRole();

        boolean getActive();

        String getVerifiedPhone();
    }

    /** {@link LinkState} plus the feed row and its booking (D17). */
    interface DeliveryFacts extends LinkState {
        UUID getNotificationId();

        UUID getUserId();

        String getType();

        boolean getAlreadyRead();

        Instant getCreatedAt();

        String getBookingStatus();

        Instant getStartsAt();
    }

    /** ONE statement for any number of feed rows; a row that is gone is simply missing from the result. */
    @Query(value = """
            SELECT n.id AS "notificationId", n.recipient_user_id AS "userId", n.type AS "type",
                   (n.read_at IS NOT NULL) AS "alreadyRead", n.created_at AS "createdAt",
                   l.chat_id AS "chatId", l.status AS "linkStatus", l.linked_at AS "linkedAt",
                   l.phone_hash AS "phoneHash", u.role AS "role", u.is_active AS "active",
                   CASE WHEN u.phone_verified_at IS NOT NULL THEN u.phone_number END AS "verifiedPhone",
                   b.status AS "bookingStatus", b.starts_at AS "startsAt"
              FROM in_app_notification n
              JOIN users u ON u.id = n.recipient_user_id
              LEFT JOIN telegram_account_links l ON l.user_id = u.id
              LEFT JOIN bookings b ON b.id = n.booking_id
             WHERE n.id IN (:notificationIds)
            """, nativeQuery = true)
    List<DeliveryFacts> findDeliveryFacts(@Param("notificationIds") Collection<UUID> notificationIds);

    /** The account's link state for a send that has no feed row (D9). */
    @Query(value = """
            SELECT l.chat_id AS "chatId", l.status AS "linkStatus", l.linked_at AS "linkedAt",
                   l.phone_hash AS "phoneHash", u.role AS "role", u.is_active AS "active",
                   CASE WHEN u.phone_verified_at IS NOT NULL THEN u.phone_number END AS "verifiedPhone"
              FROM telegram_account_links l
              JOIN users u ON u.id = l.user_id
             WHERE l.user_id = :userId
            """, nativeQuery = true)
    Optional<LinkState> findLinkState(@Param("userId") UUID userId);

    /** The account holding the chat; a scalar so no entity is cached before the locks. */
    @Query("SELECT l.userId FROM TelegramAccountLink l WHERE l.chatId = :chatId")
    Optional<UUID> findUserIdByChatId(@Param("chatId") long chatId);

    /** The account's link and the chat's link, locked in {@code user_id} order (D4). */
    @Query(value = """
            SELECT l.* FROM telegram_account_links l
             WHERE l.user_id = :userId OR l.chat_id = :chatId
             ORDER BY l.user_id
             FOR UPDATE
            """, nativeQuery = true)
    List<TelegramAccountLink> lockByUserOrChat(@Param("userId") UUID userId, @Param("chatId") long chatId);

    /** D18: {@code linked_at} is kept on a renewal with the same chat and phone, also from BLOCKED. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            INSERT INTO telegram_account_links (user_id, phone_hash, chat_id, status, linked_at, status_changed_at)
            VALUES (:userId, :phoneHash, :chatId, 'ACTIVE', :now, :now)
            ON CONFLICT (user_id) DO UPDATE
               SET phone_hash = EXCLUDED.phone_hash,
                   chat_id = EXCLUDED.chat_id,
                   status = 'ACTIVE',
                   linked_at = CASE WHEN telegram_account_links.chat_id = EXCLUDED.chat_id
                                     AND telegram_account_links.phone_hash = EXCLUDED.phone_hash
                                    THEN telegram_account_links.linked_at ELSE EXCLUDED.linked_at END,
                   status_changed_at = EXCLUDED.status_changed_at
            """, nativeQuery = true)
    int upsert(@Param("userId") UUID userId, @Param("phoneHash") byte[] phoneHash, @Param("chatId") long chatId,
               @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE FROM telegram_account_links WHERE user_id = :userId", nativeQuery = true)
    int deleteByUser(@Param("userId") UUID userId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE FROM telegram_account_links WHERE chat_id = :chatId", nativeQuery = true)
    int deleteByChat(@Param("chatId") long chatId);

    /** ACTIVE to BLOCKED, only while the account still points at {@code chatId} (a stale 403 blocks nothing). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE telegram_account_links SET status = 'BLOCKED', status_changed_at = :now
             WHERE user_id = :userId AND chat_id = :chatId AND status = 'ACTIVE'
            """, nativeQuery = true)
    int block(@Param("userId") UUID userId, @Param("chatId") long chatId, @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE telegram_account_links SET status = 'ACTIVE', status_changed_at = :now
             WHERE chat_id = :chatId AND status = 'BLOCKED'
            """, nativeQuery = true)
    int reactivate(@Param("chatId") long chatId, @Param("now") Instant now);

    /** One bounded batch of BLOCKED links older than {@code cutoff}; never waits. */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query(value = """
            WITH doomed AS MATERIALIZED (
                SELECT user_id FROM telegram_account_links
                 WHERE status = 'BLOCKED' AND status_changed_at < :cutoff
                 ORDER BY status_changed_at
                 LIMIT :limit
                 FOR UPDATE SKIP LOCKED
            )
            DELETE FROM telegram_account_links l USING doomed WHERE l.user_id = doomed.user_id
            """, nativeQuery = true)
    int deleteBlockedBatchBefore(@Param("cutoff") Instant cutoff, @Param("limit") int limit);
}
