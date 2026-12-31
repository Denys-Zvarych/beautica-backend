package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.TelegramLinkStatus;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Phase 772 (D1) — the one Telegram chat of one account ({@code telegram_account_links}, V288). Read model only: rows
 * are written by {@link TelegramAccountLinkRepository}. {@code chatId} and {@code userId} are never logged together.
 * No external storage; the row cascades with its user.
 */
@Entity
// idx_tg_account_links_blocked (status_changed_at) WHERE status = 'BLOCKED' is PARTIAL (V288); not mirrored here.
@Table(name = "telegram_account_links",
        uniqueConstraints = @UniqueConstraint(name = "ux_tg_account_links_chat", columnNames = "chat_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TelegramAccountLink {

    @Id
    @JsonIgnore
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "phone_hash", nullable = false)
    private byte[] phoneHash;

    @JsonIgnore
    @Column(name = "chat_id", nullable = false)
    private long chatId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private TelegramLinkStatus status;

    @Column(name = "linked_at", nullable = false)
    private Instant linkedAt;

    @Column(name = "status_changed_at", nullable = false)
    private Instant statusChangedAt;

    @JsonIgnore
    public byte[] getPhoneHash() {
        return phoneHash.clone();
    }
}
