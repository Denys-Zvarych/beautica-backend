package com.beautica.auth.social;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serializable;
import java.time.Instant;

/**
 * B671 (D4) — one remembered single-use value. Maps {@code auth_replay_guard}; written and deleted only through
 * {@link AuthReplayGuardRepository}'s native statements, never through entity persistence.
 */
@Entity
@Table(name = "auth_replay_guard",
        indexes = @Index(name = "ix_auth_replay_guard_expires", columnList = "expires_at"))
@IdClass(AuthReplayGuardEntry.Key.class)
public class AuthReplayGuardEntry {

    @Id
    @Column(name = "kind", nullable = false, length = 24, updatable = false)
    private String kind;

    @Id
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "key_hash", nullable = false, length = 64, updatable = false)
    private String keyHash;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** Required by JPA. */
    protected AuthReplayGuardEntry() {
    }

    /** Composite id. */
    public record Key(String kind, String keyHash) implements Serializable {
    }
}
