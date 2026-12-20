package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

/**
 * AUTH-08 — the 401 "Invalid email or password" of password login (and of link-login, B672 D5): wrong password,
 * unknown identifier, locked pair, inactive account. A dedicated subtype of {@link BusinessException} (same status and
 * body through {@code handleBusiness}) so a caller can name exactly this rejection in {@code noRollbackFor}.
 */
public class InvalidCredentialsException extends BusinessException {

    public static final String MESSAGE = "Invalid email or password";

    public InvalidCredentialsException() {
        super(HttpStatus.UNAUTHORIZED, MESSAGE);
    }
}
