package com.beautica.notification.telegram.account;

import com.beautica.auth.TokenGenerator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Phase 772 (D3) — one {@code acc_} start token of an account ({@code telegram_account_link_tokens}, V289). Only the
 * SHA-256 of the raw token is stored. {@code bookingId} is the page the link came from, {@code null} for the app
 * settings (part 2). A row with {@code questionPhoneHash} is the bot question of D25, not a phone share. Waiting =
 * claimed and not finished; {@code finishedAt} is set only by a successful connect
 * (a wrong number deletes the row). No external storage.
 */
@Entity
// The partial indexes of V289 (booking_id, claimed_chat_id, the two unique question indexes) cannot be expressed
// by JPA; not mirrored here.
@Table(name = "telegram_account_link_tokens", indexes = {
        @Index(name = "idx_tg_account_tokens_user", columnList = "user_id"),
        @Index(name = "idx_tg_account_tokens_expiry", columnList = "expires_at")})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TelegramAccountLinkToken implements Persistable<byte[]> {

    @Id
    @Column(name = "token_hash", nullable = false, updatable = false)
    private byte[] tokenHash;

    @JsonIgnore
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "booking_id", updatable = false)
    private UUID bookingId;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @JsonIgnore
    @Column(name = "claimed_chat_id")
    private Long claimedChatId;

    @Column(name = "claimed_at")
    private Instant claimedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    /** D25 — set together, only on the bot question (claimed, never finished, raw value thrown away). */
    @JsonIgnore
    @Column(name = "question_phone_hash", updatable = false)
    private byte[] questionPhoneHash;

    @Column(name = "question_phone_proved_at", updatable = false)
    private Instant questionPhoneProvedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Transient
    private boolean fresh;

    public static TelegramAccountLinkToken issue(byte[] tokenHash, UUID userId, UUID bookingId,
                                                 Instant now, Instant expiresAt) {
        TelegramAccountLinkToken token = new TelegramAccountLinkToken();
        token.tokenHash = Objects.requireNonNull(tokenHash, "tokenHash").clone();
        token.userId = Objects.requireNonNull(userId, "userId");
        token.bookingId = bookingId;
        token.createdAt = Objects.requireNonNull(now, "now");
        token.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        token.fresh = true;
        return token;
    }

    /** D25 — the bot question: already claimed by the chat, carrying the phone it was asked about. */
    public static TelegramAccountLinkToken question(byte[] tokenHash, UUID userId, long chatId, byte[] phoneHash,
                                                    Instant phoneProvedAt, Instant now, Instant expiresAt) {
        TelegramAccountLinkToken token = issue(tokenHash, userId, null, now, expiresAt);
        token.claim(chatId, now);
        token.questionPhoneHash = Objects.requireNonNull(phoneHash, "phoneHash").clone();
        token.questionPhoneProvedAt = Objects.requireNonNull(phoneProvedAt, "phoneProvedAt");
        return token;
    }

    /** The stored form of a raw start token: its SHA-256, as every other token of the codebase. */
    static byte[] hash(TokenGenerator tokenGenerator, String rawToken) {
        return HexFormat.of().parseHex(tokenGenerator.hash(rawToken));
    }

    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }

    public boolean isClaimedBy(long chatId) {
        return claimedChatId != null && claimedChatId == chatId;
    }

    public boolean isFinished() {
        return finishedAt != null;
    }

    void claim(long chatId, Instant now) {
        requireState(!isFinished() && (claimedChatId == null || isClaimedBy(chatId)));
        if (claimedChatId == null) {
            claimedChatId = chatId;
            claimedAt = now;
        }
    }

    /** Back to unclaimed (still expiring): the chat claimed another token. */
    void release() {
        requireState(!isFinished());
        claimedChatId = null;
        claimedAt = null;
    }

    void finish(Instant now) {
        requireState(!isFinished() && claimedChatId != null);
        finishedAt = now;
    }

    private static void requireState(boolean ok) {
        if (!ok) {
            throw new IllegalStateException("Illegal telegram account token transition");
        }
    }

    @Override
    @JsonIgnore
    public byte[] getId() {
        return tokenHash.clone();
    }

    @JsonIgnore
    public byte[] getTokenHash() {
        return tokenHash.clone();
    }

    @JsonIgnore
    public byte[] getQuestionPhoneHash() {
        return questionPhoneHash == null ? null : questionPhoneHash.clone();
    }

    @PostPersist
    @PostLoad
    void markPersisted() {
        fresh = false;
    }

    @Override
    public boolean isNew() {
        return fresh;
    }
}
