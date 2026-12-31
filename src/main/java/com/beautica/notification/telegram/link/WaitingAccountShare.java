package com.beautica.notification.telegram.link;

/**
 * Phase 772 (D3) — a chat waits for one phone share at a time: a guest "Start" drops the chat's waiting account
 * token. Port implemented by the account package.
 */
public interface WaitingAccountShare {

    /** Runs in the guest claim's transaction, after its guest rows (D22: guest before account). */
    void releaseForChat(long chatId);
}
