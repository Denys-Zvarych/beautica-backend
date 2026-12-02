package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * B582 (SCH-54) — a weekly-template write (POST/PUT {@code /weekly-schedules}) rejected for a reason the app
 * must tell apart. Thrown ONLY on that write path; the override/extra-hours paths keep their plain
 * {@link BusinessException}. {@code GlobalExceptionHandler#handleScheduleValidation} renders it as a 400 whose
 * {@code data.code} is {@link #getCode()}. Fixed message — no bound values (D1).
 */
public class ScheduleValidationException extends BusinessException {

    private final ScheduleErrorCode code;

    public ScheduleValidationException(ScheduleErrorCode code) {
        super(HttpStatus.BAD_REQUEST, "Invalid weekly schedule");
        this.code = Objects.requireNonNull(code);
    }

    public ScheduleErrorCode getCode() {
        return code;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
