package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

/**
 * Phase 611 — a master already holds {@code MasterTimeBlockService.MAX_FUTURE_NOTES} calendar notes that have not yet
 * ended. 409 with the fixed {@code data = {"code":"TIME_BLOCK_LIMIT_REACHED"}}; the message is a constant.
 */
public class TimeBlockLimitReachedException extends BusinessException {

    public static final String ERROR_CODE = "TIME_BLOCK_LIMIT_REACHED";
    public static final String MESSAGE = "Calendar note limit reached";

    public TimeBlockLimitReachedException() {
        super(HttpStatus.CONFLICT, MESSAGE);
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
