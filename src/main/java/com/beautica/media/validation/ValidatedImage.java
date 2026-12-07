package com.beautica.media.validation;

/**
 * Result of {@link ImageStructureValidator#validate}: the bytes to store (the input array itself when nothing
 * was stripped), the header dimensions and the detected MIME.
 */
public record ValidatedImage(byte[] bytes, int width, int height, String mime) {}
