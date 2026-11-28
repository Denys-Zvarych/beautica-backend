package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

/**
 * B561 (SCH-43) — extra hours whose mode disagrees with the day: a working base fixes the extras' mode (windows
 * on an INTERVAL day, times on an EXPLICIT_TIMES day), and a date's stored extras are all of one mode. Rejected
 * before any write; the mobile editor branches on {@code data.code} = {@link #ERROR_CODE}, which
 * {@code GlobalExceptionHandler#handleBusiness}'s genericised BAD_REQUEST branch would otherwise drop. Fixed
 * message — no enum constants, no request values.
 */
public class ExtraModeMismatchException extends BusinessException {

    public static final String ERROR_CODE = "EXTRA_MODE_MISMATCH";

    public ExtraModeMismatchException() {
        super(HttpStatus.BAD_REQUEST, "Extra hours mode does not match the day");
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
