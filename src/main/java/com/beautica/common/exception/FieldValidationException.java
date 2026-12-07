package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * A service-level (not Bean Validation) 400 that still carries the per-field {@code errors} map
 * ({@code field → message}), so the client renders inline field errors exactly as for a {@code @Valid} failure.
 * Messages are fixed developer-authored constants, never bound values. Phase 611 (SCH-72).
 */
public class FieldValidationException extends BusinessException {

    private final transient Map<String, String> errors;

    public FieldValidationException(Map<String, String> errors) {
        super(HttpStatus.BAD_REQUEST, "Validation failed");
        this.errors = Map.copyOf(errors);
    }

    public Map<String, String> getErrors() {
        return errors;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
