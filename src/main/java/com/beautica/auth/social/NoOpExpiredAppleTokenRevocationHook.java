package com.beautica.auth.social;

import org.springframework.stereotype.Component;

import java.util.List;

/** B671 — placeholder until B674 wires the revocation queue; does nothing. */
@Component
public class NoOpExpiredAppleTokenRevocationHook implements ExpiredAppleTokenRevocationHook {

    @Override
    public void enqueue(List<byte[]> encryptedTokens) {
        // B674 deletes this bean and supplies the real hook.
    }
}
