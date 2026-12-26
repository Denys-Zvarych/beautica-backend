package com.beautica.auth.social;

import java.util.List;

/**
 * B671 (R-BS15) — receives the Apple refresh tokens held by tickets about to be deleted unredeemed, so their
 * revocation is queued (B674: {@code ProviderRevocationQueue}). Called inside the cleanup transaction.
 */
public interface ExpiredAppleTokenRevocationHook {

    /**
     * @param subject        the ticket's Apple {@code sub} (the AAD of its sealed token)
     * @param encryptedToken the {@code apple_refresh_token_enc} value, still sealed
     * @param clientId       the {@code apple_client_id} the token was issued to (DV1)
     */
    record ExpiredToken(String subject, byte[] encryptedToken, String clientId) {
        /** Never the subject or the token. */
        @Override
        public String toString() {
            return "ExpiredToken[]";
        }
    }

    void enqueue(List<ExpiredToken> tokens);
}
