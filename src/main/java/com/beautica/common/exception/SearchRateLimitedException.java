package com.beautica.common.exception;

/** 429 of the per-account dated-search budget (phase 757 D5, {@code DatedSearchLimiter}). */
public class SearchRateLimitedException extends RuntimeException {

    private final long retryAfterSeconds;

    public SearchRateLimitedException(long retryAfterSeconds) {
        super("Dated search rate limit exceeded");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
