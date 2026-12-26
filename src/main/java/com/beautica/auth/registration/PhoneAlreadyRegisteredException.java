package com.beautica.auth.registration;

import com.beautica.common.exception.IdentityException;

import java.util.UUID;

/**
 * B687 (D5) — the unchanged {@code 409 PHONE_ALREADY_REGISTERED}, plus the account that owns the phone so the social
 * ticket can be promoted AFTER the verify transaction has rolled back. The id is server-side only: the response is
 * built from {@link Code} alone.
 */
class PhoneAlreadyRegisteredException extends IdentityException {

    private final transient UUID matchedUserId;

    PhoneAlreadyRegisteredException(UUID matchedUserId) {
        super(Code.PHONE_ALREADY_REGISTERED);
        this.matchedUserId = matchedUserId;
    }

    /** @return the owner of the proven phone, or null when no social ticket asked for it */
    UUID matchedUserId() {
        return matchedUserId;
    }
}
