package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

/**
 * A dated search that cannot be computed now (phase 757 D6, SRCH-E13): the gate is full or the wait ran out, no
 * database connection is free, or a timeout stopped it. {@code 503} + {@code Retry-After}, never a partial list.
 */
public class SearchBusyException extends BusinessException {

    public static final long RETRY_AFTER_SECONDS = 2;

    public SearchBusyException() {
        super(HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.SEARCH_BUSY);
    }

    public long getRetryAfterSeconds() {
        return RETRY_AFTER_SECONDS;
    }

    /** Flow control under load — the stack trace is never inspected. */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
