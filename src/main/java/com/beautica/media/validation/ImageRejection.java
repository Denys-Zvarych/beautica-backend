package com.beautica.media.validation;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ImageDimensionsTooLargeException;
import org.springframework.http.HttpStatus;

/** Single source of the rejections the media validation path throws (phase 615, MED-40/MED-41). */
public final class ImageRejection {

    /** Same fixed 400 message as the magic-byte sniff's unsupported-type rejection. */
    public static final String UNSUPPORTED_MESSAGE = "Unsupported image format — JPEG, PNG, and WebP are accepted";

    /** MED-41: header dimension caps, next to {@code MediaService.MAX_FILE_BYTES}'s 5 MB cap. */
    public static final int MAX_IMAGE_SIDE_PX = 4096;
    public static final long MAX_IMAGE_PIXELS = 16_777_216L;

    private ImageRejection() {}

    /** A structural failure: truncated, trailing bytes, bad CRC, animated, unsupported SOF, size mismatch. */
    static BusinessException malformed() {
        return new BusinessException(HttpStatus.BAD_REQUEST, UNSUPPORTED_MESSAGE);
    }

    /** Reads dimensions from the header only; throws {@link ImageDimensionsTooLargeException} over the cap. */
    static void requireWithinPixelCap(long width, long height) {
        if (width > MAX_IMAGE_SIDE_PX || height > MAX_IMAGE_SIDE_PX || width * height > MAX_IMAGE_PIXELS) {
            throw new ImageDimensionsTooLargeException();
        }
    }
}
