package com.beautica.auth.social.dto;

import com.beautica.auth.Role;

/**
 * B672 (D13, AUTH-01) — the roles a social sign-up may take: the self-registering ones. SALON_ADMIN and SALON_MASTER
 * come only through invite accept. An unknown value (SALON_ADMIN included) fails Jackson deserialisation, which
 * {@code GlobalExceptionHandler} answers with a generic 400 that does not list the constants.
 */
public enum SocialRegistrationRole {
    CLIENT,
    SALON_OWNER,
    INDEPENDENT_MASTER;

    public Role toRole() {
        return Role.valueOf(name());
    }
}
