package com.beautica.auth.social;

/**
 * B671 (D8) — a social ticket cannot be redeemed: unknown, malformed, used, expired, burned, wrong purpose or wrong
 * provider all look the same (AUTH-14 shape). B672 maps it to a 400.
 */
public class SocialTicketInvalidException extends RuntimeException {

    public SocialTicketInvalidException() {
        super("social ticket invalid", null, false, false);
    }
}
