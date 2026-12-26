package com.beautica.auth.social;

/**
 * B671 (D8) — what a social ticket may be redeemed for. {@code SIGNUP}: register (B672) or accept an invite.
 * {@code ACCOUNT_EXISTS}: link-login into the ticket's {@code matched_user_id} only.
 */
public enum SocialTicketPurpose {
    SIGNUP,
    ACCOUNT_EXISTS
}
