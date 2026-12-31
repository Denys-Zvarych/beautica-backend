package com.beautica.notification.telegram.link;

/**
 * Phase 772 — what the guest channel changes on the account side; implemented by the account package. A chat waits for
 * one phone share at a time (D3), and a chat that refuses guest messages loses its open question (ruling 28).
 */
public interface WaitingAccountShare {

    /** Runs in the guest claim's transaction, after its guest rows (D22: guest before account). */
    void releaseForChat(long chatId);

    /**
     * Deletes the chat's open question, skipping a row somebody else holds (a tap, {@code /stop} or a block, which
     * deletes it itself): never waits. Runs after the guest link write, in its transaction (D22).
     */
    void dropQuestion(long chatId);
}
