package com.beautica.media.validation;

/**
 * Phase 615 (MED-13/40/41/42): one linear pass over an uploaded image, no pixel decode, no {@code ImageIO}, no
 * {@code Inflater}. Per detected format it proves structural completeness (nothing after the end marker, still
 * images only), reads the header dimensions and rejects over the pixel cap before anything else, then rebuilds
 * the file without metadata by copying the kept segments verbatim. A file with nothing to strip is returned as the
 * very same array, so a normal app upload is stored byte-identical.
 *
 * <p>Structural failures throw the same 400 as the unsupported-type sniff; over the cap throws
 * {@link com.beautica.common.exception.ImageDimensionsTooLargeException}.
 */
public final class ImageStructureValidator {

    private ImageStructureValidator() {}

    public static ValidatedImage validate(byte[] bytes, String detectedMime) {
        try {
            return switch (detectedMime) {
                case "image/jpeg" -> JpegStructure.validate(bytes);
                case "image/png" -> PngStructure.validate(bytes);
                case "image/webp" -> WebpStructure.validate(bytes);
                default -> throw ImageRejection.malformed();
            };
        } catch (ArrayIndexOutOfBoundsException ex) {
            // A bounds slip in a walker must still be a clean 400, never a 500 on a public upload path.
            throw ImageRejection.malformed();
        }
    }
}
