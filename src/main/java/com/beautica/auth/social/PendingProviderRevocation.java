package com.beautica.auth.social;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * B674 (D7) — one provider refresh token waiting to be revoked at the provider. Enqueued in the transaction that
 * unlinks / deletes / expires whatever held the token; removed when the provider answers 200 or after the last allowed
 * attempt. No user reference: the row outlives the user and holds no PII beyond the AES-GCM sealed token
 * (AAD {@code provider|client_id}) and the sealed Apple sub (AAD {@code provider|client_id|subject}, ruling M1).
 */
@Entity
@Table(name = "pending_provider_revocation",
        indexes = @Index(name = "ix_pending_provider_revocation_next", columnList = "next_attempt_at"))
public class PendingProviderRevocation {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(name = "provider", nullable = false, length = 16, updatable = false)
    private SocialProvider provider;

    @Column(name = "client_id", nullable = false, length = 255, updatable = false)
    private String clientId;

    @Column(name = "token_enc", nullable = false, updatable = false)
    private byte[] tokenEnc;

    @Column(name = "subject_enc", nullable = false, updatable = false)
    private byte[] subjectEnc;

    @Column(name = "token_type_hint", nullable = false, length = 16, updatable = false)
    private String tokenTypeHint;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Required by JPA. */
    protected PendingProviderRevocation() {
    }

    private PendingProviderRevocation(SocialProvider provider, String clientId, byte[] tokenEnc, byte[] subjectEnc,
                                      Instant now) {
        this.provider = provider;
        this.clientId = clientId;
        this.tokenEnc = tokenEnc;
        this.subjectEnc = subjectEnc;
        this.tokenTypeHint = "refresh_token";
        this.nextAttemptAt = now;
        this.createdAt = now;
    }

    /** Due immediately. */
    public static PendingProviderRevocation of(SocialProvider provider, String clientId, byte[] tokenEnc,
                                               byte[] subjectEnc, Instant now) {
        return new PendingProviderRevocation(provider, clientId, tokenEnc, subjectEnc, now);
    }

    /** The job claimed this row for an attempt: counts it and pushes the next one out (also the lease against a twin). */
    public void recordAttempt(Instant nextAttemptAt) {
        this.attempts++;
        this.nextAttemptAt = nextAttemptAt;
    }

    public UUID getId() {
        return id;
    }

    public SocialProvider getProvider() {
        return provider;
    }

    public String getClientId() {
        return clientId;
    }

    public byte[] getTokenEnc() {
        return tokenEnc;
    }

    public byte[] getSubjectEnc() {
        return subjectEnc;
    }

    public String getTokenTypeHint() {
        return tokenTypeHint;
    }

    public int getAttempts() {
        return attempts;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }
}
