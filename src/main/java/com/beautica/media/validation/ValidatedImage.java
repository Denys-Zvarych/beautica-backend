package com.beautica.media.validation;

/**
 * Result of {@link ImageStructureValidator#validate}: the validated image occupies {@code array[0, length)} (the input
 * array itself, compacted in place when metadata was stripped, so it may carry trailing slack), the header
 * dimensions and the detected MIME.
 */
public record ValidatedImage(byte[] array, int length, int width, int height, String mime) {

    /** {@code 0 < length <= array.length}: a length outside the array would store stripped leftovers or nothing. */
    public ValidatedImage {
        if (length <= 0) {
            throw new IllegalArgumentException("length must be positive");
        }
        java.util.Objects.checkFromIndexSize(0, length, array.length);
    }

    /** Exact-length copy of the stored bytes — the array itself when there is no slack. For tests/diagnostics only. */
    public byte[] bytes() {
        return array.length == length ? array : java.util.Arrays.copyOf(array, length);
    }
}
