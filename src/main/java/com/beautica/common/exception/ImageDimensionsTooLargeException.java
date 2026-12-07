package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

/**
 * Phase 615 (MED-41) — an uploaded image whose header declares more than 4096 px on a side or more than
 * 16 777 216 px. 400 with {@code data.code} = {@link #ERROR_CODE}; fixed message, no dimensions echoed.
 */
public class ImageDimensionsTooLargeException extends BusinessException {

    public static final String ERROR_CODE = "IMAGE_DIMENSIONS_TOO_LARGE";

    public ImageDimensionsTooLargeException() {
        super(HttpStatus.BAD_REQUEST, "Image dimensions exceed the allowed maximum");
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
