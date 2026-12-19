package com.beautica.auth.social;

import java.util.List;

/**
 * B671 (R-BS15) — receives the Apple refresh tokens held by tickets about to be deleted unredeemed, so B674 can queue
 * their revocation. B674 supplies the real bean; until then {@link NoOpExpiredAppleTokenRevocationHook} applies.
 */
public interface ExpiredAppleTokenRevocationHook {

    /** @param encryptedTokens the {@code apple_refresh_token_enc} values (still encrypted) */
    void enqueue(List<byte[]> encryptedTokens);
}
