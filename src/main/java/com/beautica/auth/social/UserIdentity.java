package com.beautica.auth.social;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * B671 (D2, D5) — a social identity linked to a user. The account key is {@code (provider, subject)}; {@link #email}
 * is the provider's display snapshot and is never a lookup key (AUTH-99 / AUTH-D30). The Apple-only columns exist now
 * so B674 needs no ALTER. Rows are removed with the user ({@code ON DELETE CASCADE}); an Apple refresh token must be
 * revoked before that happens (B674) — this table holds no other external storage.
 */
@Entity
@Table(name = "user_identity", uniqueConstraints = {
        @UniqueConstraint(name = "ux_user_identity_provider_subject", columnNames = {"provider", "subject"}),
        @UniqueConstraint(name = "ux_user_identity_user_provider", columnNames = {"user_id", "provider"})
})
public class UserIdentity {

    /** A sign-in whose snapshot is unchanged writes the identity row at most this often. */
    private static final Duration LOGIN_RECORD_INTERVAL = Duration.ofHours(1);

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider", nullable = false, length = 16, updatable = false)
    private SocialProvider provider;

    @Column(name = "subject", nullable = false, length = 255, updatable = false)
    private String subject;

    @Column(name = "email", length = 320)
    private String email;

    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified;

    @Column(name = "is_private_email", nullable = false)
    private boolean privateEmail;

    @Column(name = "email_relay_disabled", nullable = false)
    private boolean emailRelayDisabled;

    @Column(name = "apple_refresh_token_enc")
    private byte[] appleRefreshTokenEnc;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    /** Required by JPA. */
    protected UserIdentity() {
    }

    private UserIdentity(UUID userId, SocialProvider provider, String subject, String email, boolean emailVerified,
                         boolean privateEmail, Instant now) {
        this.userId = userId;
        this.provider = provider;
        this.subject = subject;
        this.email = email;
        this.emailVerified = emailVerified;
        this.privateEmail = privateEmail;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static UserIdentity link(UUID userId, SocialProvider provider, String subject, String email,
                                    boolean emailVerified, boolean privateEmail, Instant now) {
        return new UserIdentity(userId, provider, subject, email, emailVerified, privateEmail, now);
    }

    /** Snapshot changed, or the last login stamp is an hour old or more — otherwise a sign-in writes no identity row. */
    public boolean needsLoginRecord(String newEmail, boolean newEmailVerified, Instant now) {
        return lastLoginAt == null
                || !Objects.equals(email, newEmail)
                || emailVerified != newEmailVerified
                || !lastLoginAt.isAfter(now.minus(LOGIN_RECORD_INTERVAL));
    }

    /** Refreshes the display snapshot and stamps the login. */
    public void recordLogin(String email, boolean emailVerified, Instant now) {
        this.email = email;
        this.emailVerified = emailVerified;
        this.lastLoginAt = now;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public SocialProvider getProvider() {
        return provider;
    }

    public String getSubject() {
        return subject;
    }

    public String getEmail() {
        return email;
    }

    public boolean isEmailVerified() {
        return emailVerified;
    }

    public boolean isPrivateEmail() {
        return privateEmail;
    }

    public boolean isEmailRelayDisabled() {
        return emailRelayDisabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getLastLoginAt() {
        return lastLoginAt;
    }
}
