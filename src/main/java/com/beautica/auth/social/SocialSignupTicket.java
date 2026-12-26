package com.beautica.auth.social;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * B671 (D8) — a verified social identity parked for up to 15 minutes while the caller finishes sign-up or
 * link-login. Only the SHA-256 hex of the opaque ticket is stored. {@code SIGNUP} tickets register or accept an
 * invite; {@code ACCOUNT_EXISTS} tickets link-login into {@link #matchedUserId} only (DB CHECK: matched user set iff
 * ACCOUNT_EXISTS). Rows are hard-deleted by {@code SocialAuthCleanupJob}; {@link #appleRefreshTokenEnc} is the one
 * external-storage hook (B674 revokes it before deletion, R-BS15).
 */
@Entity
@Table(name = "social_signup_ticket",
        indexes = @Index(name = "ix_social_signup_ticket_expires", columnList = "expires_at"))
public class SocialSignupTicket {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "token_hash", nullable = false, unique = true, length = 64, updatable = false)
    private String tokenHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "purpose", nullable = false, length = 16)
    private SocialTicketPurpose purpose;

    @Column(name = "matched_user_id")
    private UUID matchedUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider", nullable = false, length = 16, updatable = false)
    private SocialProvider provider;

    @Column(name = "subject", nullable = false, length = 255, updatable = false)
    private String subject;

    @Column(name = "email", length = 320, updatable = false)
    private String email;

    @Column(name = "email_verified", nullable = false, updatable = false)
    private boolean emailVerified;

    @Column(name = "is_private_email", nullable = false, updatable = false)
    private boolean privateEmail;

    @Column(name = "given_name", length = 100, updatable = false)
    private String givenName;

    @Column(name = "family_name", length = 100, updatable = false)
    private String familyName;

    @Column(name = "apple_refresh_token_enc", updatable = false)
    private byte[] appleRefreshTokenEnc;

    @Column(name = "apple_client_id", length = 255, updatable = false)
    private String appleClientId;

    @Column(name = "failed_attempts", nullable = false)
    private int failedAttempts;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Required by JPA. */
    protected SocialSignupTicket() {
    }

    private SocialSignupTicket(String tokenHash, SocialTicketPurpose purpose, UUID matchedUserId,
                               SocialTicketIdentity identity, Instant now, Instant expiresAt) {
        this.tokenHash = tokenHash;
        this.purpose = purpose;
        this.matchedUserId = matchedUserId;
        this.provider = identity.provider();
        this.subject = identity.subject();
        this.email = identity.email();
        this.emailVerified = identity.emailVerified();
        this.privateEmail = identity.privateEmail();
        this.givenName = identity.givenName();
        this.familyName = identity.familyName();
        this.appleRefreshTokenEnc = identity.appleRefreshTokenEnc();
        this.appleClientId = identity.appleClientId();
        this.createdAt = now;
        this.expiresAt = expiresAt;
    }

    public static SocialSignupTicket signup(String tokenHash, SocialTicketIdentity identity, Instant now,
                                            Instant expiresAt) {
        return new SocialSignupTicket(tokenHash, SocialTicketPurpose.SIGNUP, null, identity, now, expiresAt);
    }

    public static SocialSignupTicket accountExists(String tokenHash, SocialTicketIdentity identity,
                                                   UUID matchedUserId, Instant now, Instant expiresAt) {
        return new SocialSignupTicket(tokenHash, SocialTicketPurpose.ACCOUNT_EXISTS, matchedUserId, identity, now,
                expiresAt);
    }

    /** {@code true} when the ticket can still be redeemed at {@code now}. */
    public boolean isRedeemableAt(Instant now) {
        return consumedAt == null && expiresAt.isAfter(now);
    }

    public void markConsumed(Instant now) {
        this.consumedAt = now;
    }

    /** D8 / B672 D4b: a SIGNUP ticket whose phone matched an existing account becomes link-login into that user. */
    public void promoteToAccountExists(UUID userId) {
        if (purpose != SocialTicketPurpose.SIGNUP || userId == null) {
            throw new SocialTicketInvalidException();
        }
        this.purpose = SocialTicketPurpose.ACCOUNT_EXISTS;
        this.matchedUserId = userId;
    }

    /**
     * Reserves one password attempt up front (BCrypt runs later, outside any transaction): refuses when the cap is
     * already reached, otherwise counts it. Never burns the ticket (the cap itself refuses the next attempt; the TTL expires it).
     *
     * @return false when the cap was already reached (nothing counted)
     */
    public boolean reserveAttempt(int maxAttempts) {
        if (failedAttempts >= maxAttempts) {
            return false;
        }
        this.failedAttempts++;
        return true;
    }

    public UUID getId() {
        return id;
    }

    public SocialTicketPurpose getPurpose() {
        return purpose;
    }

    public UUID getMatchedUserId() {
        return matchedUserId;
    }

    public SocialProvider getProvider() {
        return provider;
    }

    @JsonIgnore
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

    public String getGivenName() {
        return givenName;
    }

    public String getFamilyName() {
        return familyName;
    }

    public String getAppleClientId() {
        return appleClientId;
    }

    @JsonIgnore
    public byte[] getAppleRefreshTokenEnc() {
        return appleRefreshTokenEnc;
    }

    public int getFailedAttempts() {
        return failedAttempts;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getConsumedAt() {
        return consumedAt;
    }
}
