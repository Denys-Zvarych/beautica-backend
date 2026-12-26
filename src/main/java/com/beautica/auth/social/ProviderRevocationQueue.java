package com.beautica.auth.social;

import com.beautica.auth.social.crypto.SocialTokenCipher;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.SocialAuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.List;

/**
 * B674 (D7, R-BS15) — puts a provider refresh token on the revocation queue, in the CALLER'S transaction (unlink,
 * account deletion, expired-ticket sweep), so the token is either queued or the whole change rolls back together.
 * The client ID is the one stored with the token (DV1; null falls back to the first configured one, WARN-level log). The sealed value changes owner here: it was sealed for {@code provider|subject}; the queue row is re-sealed for
 * {@code provider|client_id}, and the {@code sub} is sealed next to it ({@code provider|client_id|subject}, ruling M1) so
 * the job can check, just before the POST, that no account holds the same authorization. A token that cannot be opened (no key, corrupt value) or a missing client ID is logged at
 * ERROR and skipped: a revocation never blocks the delete (D7).
 */
@Service
public class ProviderRevocationQueue implements ExpiredAppleTokenRevocationHook {

    /** AAD suffix of the sealed {@code sub} (ruling M1): {@code provider|client_id|subject}. */
    static final String SUBJECT_AAD_SUFFIX = "|subject";
    private static final Logger log = LoggerFactory.getLogger(ProviderRevocationQueue.class);

    private final PendingProviderRevocationRepository repository;
    private final SocialTokenCipher cipher;
    private final SocialAuthProperties properties;
    private final Clock clock;

    public ProviderRevocationQueue(PendingProviderRevocationRepository repository, SocialTokenCipher cipher,
                                   SocialAuthProperties properties, Clock clock) {
        this.repository = repository;
        this.cipher = cipher;
        this.properties = properties;
        this.clock = clock;
    }

    /** Queues the Apple token of {@code identity}, if it has one; other providers hold none. */
    @Transactional
    public void enqueueForIdentity(UserIdentity identity) {
        if (identity.getProvider() == SocialProvider.APPLE && identity.getAppleRefreshTokenEnc() != null) {
            enqueue(identity.getSubject(), identity.getAppleRefreshTokenEnc(), identity.getAppleClientId());
        }
    }

    /** The expired-ticket sweep (R-BS15). */
    @Override
    @Transactional
    public void enqueue(List<ExpiredToken> tokens) {
        tokens.forEach(token -> enqueue(token.subject(), token.encryptedToken(), token.clientId()));
    }

    /**
     * A code exchange succeeded but the sign-in / link that wanted its token failed afterwards (replay, 409, ticket
     * write): the token is unused and must still be revoked. Own transaction, so a caller transaction that rolls back
     * does not drop the row.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void enqueueDiscarded(String subject, SocialSignInExtras extras) {
        if (extras.refreshTokenEnc() != null) {
            enqueue(subject, extras.refreshTokenEnc(), extras.appleClientId());
        }
    }

    private void enqueue(String subject, byte[] sealedForSubject, String storedClientId) {
        String clientId = storedClientId;
        if (clientId == null || clientId.isBlank()) {
            clientId = properties.apple().primaryClientId();
            log.warn("Apple revoke enqueue: stored client ID missing, falling back to the primary client ID");
        }
        if (clientId.isEmpty()) {
            skipped("no_client_id");
            return;
        }
        try {
            String token = cipher.open(sealedForSubject, SocialTokenCipher.aad(SocialProvider.APPLE, subject));
            String aad = SocialTokenCipher.aad(SocialProvider.APPLE, clientId);
            byte[] sealedForQueue = cipher.seal(token, aad);
            byte[] sealedSubject = cipher.seal(subject, aad + SUBJECT_AAD_SUFFIX);
            repository.save(PendingProviderRevocation.of(SocialProvider.APPLE, clientId, sealedForQueue,
                    sealedSubject, clock.instant()));
        } catch (IllegalStateException e) {
            skipped("token_unreadable");
        }
    }

    private static void skipped(String reason) {
        ExternalCallFailure.of("apple", "revoke").reason("enqueue_" + reason).log(log);
    }
}
