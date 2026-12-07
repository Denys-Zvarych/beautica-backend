package com.beautica.media.validation;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ImageDimensionsTooLargeException;
import com.beautica.media.ImageFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Stream;

import static com.beautica.media.ImageFixtures.concat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ImageStructureValidator — structure, pixel cap, lossless metadata strip (phase 615)")
class ImageStructureValidatorTest {

    private static final String JPEG = "image/jpeg";
    private static final String PNG = "image/png";
    private static final String WEBP = "image/webp";

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static ValidatedImage ok(byte[] bytes, String mime) {
        return ImageStructureValidator.validate(bytes, mime);
    }

    private static void assertMalformed(byte[] bytes, String mime) {
        assertThatThrownBy(() -> ImageStructureValidator.validate(bytes, mime))
                .isExactlyInstanceOf(BusinessException.class)
                .hasMessage(ImageRejection.UNSUPPORTED_MESSAGE);
    }

    private static void assertTooLarge(byte[] bytes, String mime) {
        assertThatThrownBy(() -> ImageStructureValidator.validate(bytes, mime))
                .isInstanceOf(ImageDimensionsTooLargeException.class);
    }

    // ---------------------------------------------------------------------------------- accepted

    static Stream<Object[]> validImages() {
        return Stream.of(
                new Object[] {"jpeg baseline", ImageFixtures.jpeg(64, 48), JPEG, 64, 48},
                new Object[] {"jpeg progressive", ImageFixtures.jpegWithSof(64, 48, 0xC2), JPEG, 64, 48},
                new Object[] {"png rgba", ImageFixtures.png(64, 48), PNG, 64, 48},
                new Object[] {"webp lossy", ImageFixtures.webpLossy(64, 48), WEBP, 64, 48},
                new Object[] {"webp lossless", ImageFixtures.webpLossless(64, 48), WEBP, 64, 48},
                new Object[] {"webp vp8x+alph", ImageFixtures.webpVp8xAlpha(64, 48), WEBP, 64, 48});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("validImages")
    void should_acceptAndReturnSameArray_when_validImageHasNoMetadata(
            String name, byte[] bytes, String mime, int width, int height) {
        ValidatedImage result = ok(bytes, mime);

        assertThat(result.bytes()).isSameAs(bytes);
        assertThat(result.width()).isEqualTo(width);
        assertThat(result.height()).isEqualTo(height);
        assertThat(result.mime()).isEqualTo(mime);
    }

    @Test
    void should_keepIccAndJfifAndAdobe_when_jpegHasThem() {
        byte[] adobe = ImageFixtures.jpegSegment(0xEE, ascii("Adobe\0\1\0\0\0\0\1"));
        byte[] bytes = ImageFixtures.jpegWithSegments(64, 64, 0xC0, ImageFixtures.iccSegment(), adobe);

        assertThat(ok(bytes, JPEG).bytes()).isSameAs(bytes);
    }

    // ---------------------------------------------------------------------------------- polyglot

    @Test
    void should_reject_when_jpegHasHtmlAppended() {
        assertMalformed(concat(ImageFixtures.jpeg(), ascii("<html><script>alert(1)</script>")), JPEG);
    }

    @Test
    void should_reject_when_jpegHasSingleByteAfterEoi() {
        assertMalformed(concat(ImageFixtures.jpeg(), new byte[] {0}), JPEG);
    }

    @Test
    void should_reject_when_pngHasZipAppended() {
        assertMalformed(concat(ImageFixtures.png(), ascii("PK\u0003\u0004zipbody")), PNG);
    }

    @Test
    void should_reject_when_webpHasBytesAfterRiffEnd() {
        assertMalformed(concat(ImageFixtures.webpLossless(64, 64), ascii("<script>")), WEBP);
    }

    // ---------------------------------------------------------------------------------- truncated

    @Test
    void should_reject_when_jpegHasNoEoi() {
        byte[] full = ImageFixtures.jpeg();

        assertMalformed(Arrays.copyOf(full, full.length - 2), JPEG);
    }

    @Test
    void should_reject_when_jpegCutMidSegment() {
        assertMalformed(Arrays.copyOf(ImageFixtures.jpeg(), 12), JPEG);
    }

    @Test
    void should_reject_when_pngHasNoIend() {
        byte[] full = ImageFixtures.png();

        assertMalformed(Arrays.copyOf(full, full.length - 12), PNG);
    }

    @Test
    void should_reject_when_pngIdatCrcIsWrong() {
        byte[] bytes = ImageFixtures.png().clone();
        int idatCrcByte = bytes.length - 12 - 1;
        bytes[idatCrcByte] ^= 0x55;

        assertMalformed(bytes, PNG);
    }

    @Test
    void should_reject_when_webpRiffSizeLargerThanFile() {
        byte[] bytes = ImageFixtures.webpLossless(64, 64).clone();
        bytes[4] += 8;

        assertMalformed(bytes, WEBP);
    }

    @Test
    void should_reject_when_fileIsEmptyOrElevenBytes() {
        assertMalformed(new byte[0], JPEG);
        assertMalformed(Arrays.copyOf(ImageFixtures.png(), 11), PNG);
        assertMalformed(Arrays.copyOf(ImageFixtures.webpLossy(8, 8), 11), WEBP);
    }

    // ---------------------------------------------------------------------------------- pixel bomb

    @Test
    void should_rejectWithDimensionsCode_when_pngDeclares30000By30000_withoutInflating() {
        byte[] bomb = ImageFixtures.png(30000, 30000);

        long start = System.nanoTime();
        assertTooLarge(bomb, PNG);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(bomb.length).isLessThan(1024);
        assertThat(elapsedMs).isLessThan(50);
    }

    @Test
    void should_rejectWithDimensionsCode_when_webpVp8xDeclares16384By16384() {
        assertTooLarge(ImageFixtures.webpVp8x(0, 16384, 16384), WEBP);
    }

    @Test
    void should_rejectWithDimensionsCode_when_jpegSofDeclares4097By10() {
        assertTooLarge(ImageFixtures.jpeg(4097, 10), JPEG);
    }

    @Test
    void should_acceptExactCap_and_rejectOneOver() {
        assertThat(ok(ImageFixtures.png(4096, 4096), PNG).width()).isEqualTo(4096);
        assertThat(ok(ImageFixtures.jpeg(4096, 4096), JPEG).height()).isEqualTo(4096);
        assertTooLarge(ImageFixtures.png(4096, 4097), PNG);
        assertTooLarge(ImageFixtures.jpeg(4097, 4096), JPEG);
    }

    // ---------------------------------------------------------------------------------- html as jpeg

    @Test
    void should_reject_when_htmlBodyHasJpegMagic() {
        byte[] html = concat(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0},
                ascii("<html><body>not an image</body></html>"));

        assertMalformed(html, JPEG);
    }

    // ---------------------------------------------------------------------------------- format policy

    @Test
    void should_reject_when_pngIsApng() {
        byte[] actl = ImageFixtures.pngChunk("acTL", new byte[] {0, 0, 0, 2, 0, 0, 0, 0});

        assertMalformed(ImageFixtures.pngWithChunks(64, 64, actl), PNG);
    }

    @Test
    void should_reject_when_pngHasUnknownCriticalChunk() {
        assertMalformed(ImageFixtures.pngWithChunks(64, 64, ImageFixtures.pngChunk("ZZZZ", new byte[] {1})), PNG);
    }

    @Test
    void should_reject_when_webpIsAnimated() {
        byte[] anim = ImageFixtures.webpChunk("ANIM", new byte[6]);
        byte[] anmf = ImageFixtures.webpChunk("ANMF", new byte[16]);
        byte[] flagged = ImageFixtures.webpVp8x(0x02, 64, 64, ImageFixtures.losslessChunk(64, 64));

        assertMalformed(ImageFixtures.webpVp8x(0, 64, 64, anim, anmf, ImageFixtures.losslessChunk(64, 64)), WEBP);
        assertMalformed(flagged, WEBP);
    }

    @Test
    void should_reject_when_jpegIsLosslessOrArithmetic() {
        assertMalformed(ImageFixtures.jpegWithSof(64, 64, 0xC3), JPEG);
        assertMalformed(ImageFixtures.jpegWithSof(64, 64, 0xC9), JPEG);
    }

    @Test
    void should_reject_when_jpegHasTwoSofs() {
        byte[] secondSof = ImageFixtures.jpegSegment(0xC0, new byte[] {8, 0, 8, 0, 8, 1, 1, 0x11, 0});

        assertMalformed(ImageFixtures.jpegWithSegments(64, 64, 0xC0, secondSof), JPEG);
    }

    @Test
    void should_reject_when_webpVp8xCanvasDiffersFromBitstream() {
        assertMalformed(ImageFixtures.webpVp8x(0, 64, 64, ImageFixtures.losslessChunk(32, 32)), WEBP);
    }

    // ---------------------------------------------------------------------------------- metadata strip

    @Test
    void should_stripExifXmpAndComment_when_jpegHasGpsMetadata_keepingIccAndScanBytes() {
        byte[] input = ImageFixtures.jpegWithGpsMetadata();

        ValidatedImage result = ok(input, JPEG);

        byte[] expected = ImageFixtures.jpegWithSegments(64, 64, 0xC0, ImageFixtures.iccSegment());
        assertThat(result.bytes()).isEqualTo(expected);
        assertThat(new String(result.bytes(), StandardCharsets.ISO_8859_1))
                .doesNotContain("Exif").doesNotContain("GPS").doesNotContain("xmpmeta").doesNotContain("comment")
                .contains("JFIF").contains("ICC_PROFILE");
    }

    @Test
    void should_dropMpfApp2_when_app2IsNotIcc() {
        byte[] mpf = ImageFixtures.jpegSegment(0xE2, ascii("MPF\0multi-picture"));
        byte[] input = ImageFixtures.jpegWithSegments(64, 64, 0xC0, mpf);

        assertThat(ok(input, JPEG).bytes()).isEqualTo(ImageFixtures.jpeg(64, 64));
    }

    @Test
    void should_dropTextExifTime_and_keepIccpAndIdat_when_pngHasMetadata() {
        byte[] iccp = ImageFixtures.pngChunk("iCCP", ascii("sRGB\0\0profile"));
        byte[] input = ImageFixtures.pngWithChunks(64, 64,
                ImageFixtures.pngChunk("tEXt", ascii("GPS\0lat")),
                ImageFixtures.pngChunk("iTXt", ascii("XML:com.adobe.xmp\0\0\0\0\0<x/>")),
                ImageFixtures.pngChunk("eXIf", ascii("Exif")),
                iccp);

        ValidatedImage result = ok(input, PNG);

        assertThat(result.bytes()).isEqualTo(ImageFixtures.pngWithChunks(64, 64, iccp));
    }

    @Test
    void should_dropExifXmpAndClearFlags_when_webpHasMetadata() {
        byte[] input = ImageFixtures.webpVp8x(0x10 | 0x08 | 0x04, 64, 64,
                ImageFixtures.webpChunk("EXIF", ascii("Exif\0\0GPS")),
                ImageFixtures.webpChunk("XMP ", ascii("<x:xmpmeta/>")),
                ImageFixtures.webpChunk("ALPH", new byte[] {0, 1, 2, 3}),
                ImageFixtures.losslessChunk(64, 64));

        ValidatedImage result = ok(input, WEBP);

        byte[] out = result.bytes();
        assertThat(out).isEqualTo(ImageFixtures.webpVp8xAlpha(64, 64));
        assertThat(ByteSpansProbe.riffSize(out)).isEqualTo(out.length - 8L);
        assertThat(out[20] & 0x0C).isZero();
    }

    // ---------------------------------------------------------------------------------- audit cycle 1

    @Test
    void should_acceptHundredScans_and_rejectHundredAndOne() {
        assertThat(ok(ImageFixtures.jpegWithScans(100), JPEG).width()).isEqualTo(64);
        assertMalformed(ImageFixtures.jpegWithScans(101), JPEG);
    }

    @Test
    void should_reject_when_fiveMegabytesOfEmptyCommentSegments() {
        byte[] bomb = ImageFixtures.jpegWithEmptyComments(5 * 1024 * 1024 / 4);

        assertMalformed(bomb, JPEG);
    }

    @Test
    void should_stripAdjacentComments_when_underSegmentCap() {
        byte[] input = ImageFixtures.jpegWithEmptyComments(100);

        assertThat(ok(input, JPEG).bytes()).isEqualTo(ImageFixtures.jpeg(64, 64));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0xDC, 0xDE, 0xDF})
    void should_reject_when_jpegHasDnlDhpOrExpMarker(int marker) {
        byte[] seg = ImageFixtures.jpegSegment(marker, new byte[] {0, 8});

        assertMalformed(ImageFixtures.jpegWithSegments(64, 64, 0xC0, seg), JPEG);
    }

    @Test
    void should_dropApp0_when_jfifCarriesThumbnailOrIsJfxx() {
        byte[] jfifThumb = ImageFixtures.jpegSegment(0xE0, ascii("JFIF\0\1\1\0\0\1\0\1\2\2abcdef"));
        byte[] jfxx = ImageFixtures.jpegSegment(0xE0, ascii("JFXX\0\u0010thumbnail-bytes"));
        byte[] withThumb = ImageFixtures.jpegWithSegments(64, 64, 0xC0, jfifThumb, jfxx);

        byte[] out = ok(withThumb, JPEG).bytes();

        assertThat(new String(out, StandardCharsets.ISO_8859_1)).doesNotContain("thumbnail").doesNotContain("abcdef")
                .doesNotContain("JFXX");
    }

    @Test
    void should_keepAdobeApp14_onlyAtLengthFourteen() {
        byte[] adobe14 = ImageFixtures.jpegSegment(0xEE, ascii("Adobe\0\1\0\0\0\0\1"));
        byte[] adobe20 = ImageFixtures.jpegSegment(0xEE, ascii("Adobe\0\1\0\0\0\0\1xxxxxxx"));

        byte[] kept = ImageFixtures.jpegWithSegments(64, 64, 0xC0, adobe14);
        byte[] dropped = ImageFixtures.jpegWithSegments(64, 64, 0xC0, adobe20);

        assertThat(ok(kept, JPEG).bytes()).isSameAs(kept);
        assertThat(ok(dropped, JPEG).bytes()).isEqualTo(ImageFixtures.jpeg(64, 64));
    }

    @Test
    void should_reject_when_iccExceedsOneMegabyte() {
        byte[] bigIcc = new byte[60_000];
        System.arraycopy(ascii("ICC_PROFILE\0\1\1"), 0, bigIcc, 0, 14);
        byte[] segment = ImageFixtures.jpegSegment(0xE2, bigIcc);
        byte[][] many = new byte[18][];
        Arrays.fill(many, segment);

        assertMalformed(ImageFixtures.jpegWithSegments(64, 64, 0xC0, many), JPEG);
        assertThat(ok(ImageFixtures.jpegWithSegments(64, 64, 0xC0, segment), JPEG).bytes()).isNotNull();
    }

    @Test
    void should_reject_when_pngIccpExceedsOneMegabyte() {
        byte[] big = ImageFixtures.pngChunk("iCCP", new byte[(1 << 20) + 1]);

        assertMalformed(ImageFixtures.pngWithChunks(64, 64, big), PNG);
    }

    static Stream<Object[]> badFixedPngChunks() {
        return Stream.of(
                new Object[] {"gAMA", 5}, new Object[] {"gAMA", 3}, new Object[] {"sRGB", 2}, new Object[] {"pHYs", 8},
                new Object[] {"cHRM", 31}, new Object[] {"bKGD", 7}, new Object[] {"sBIT", 5},
                new Object[] {"tRNS", 257}, new Object[] {"PLTE", 769}, new Object[] {"PLTE", 4});
    }

    @ParameterizedTest(name = "{0} len {1}")
    @MethodSource("badFixedPngChunks")
    void should_reject_when_fixedSizePngChunkHasNonStandardLength(String type, int length) {
        byte[] chunk = ImageFixtures.pngChunk(type, new byte[length]);

        assertMalformed(ImageFixtures.pngWithChunks(64, 64, chunk), PNG);
    }

    @Test
    void should_acceptStandardLengthPngChunks() {
        byte[] input = ImageFixtures.pngWithChunks(64, 64,
                ImageFixtures.pngChunk("gAMA", new byte[4]), ImageFixtures.pngChunk("sRGB", new byte[1]),
                ImageFixtures.pngChunk("pHYs", new byte[9]), ImageFixtures.pngChunk("cHRM", new byte[32]),
                ImageFixtures.pngChunk("PLTE", new byte[768]), ImageFixtures.pngChunk("tRNS", new byte[256]));

        assertThat(ok(input, PNG).bytes()).isSameAs(input);
    }

    // ---------------------------------------------------------------------------------- audit cycle 2

    @Test
    void should_reject_when_webpIccpChunksTotalOverOneMegabyte() {
        byte[] iccp = ImageFixtures.webpChunk("ICCP", new byte[600 * 1024]);
        byte[] input = ImageFixtures.webpVp8x(0x20, 64, 64, iccp, iccp, ImageFixtures.losslessChunk(64, 64));

        assertMalformed(input, WEBP);
    }

    @Test
    void should_keepIccp_when_webpIccpUnderCap() {
        byte[] input = ImageFixtures.webpVp8x(0x20, 64, 64,
                ImageFixtures.webpChunk("ICCP", new byte[600 * 1024]), ImageFixtures.losslessChunk(64, 64));

        assertThat(ok(input, WEBP).bytes()).isSameAs(input);
    }

    @Test
    void should_dropJpgnSegment_when_markerIsF0() {
        byte[] jpgn = ImageFixtures.jpegSegment(0xF0, ascii("vendor-extension"));

        ValidatedImage result = ok(ImageFixtures.jpegWithSegments(64, 64, 0xC0, jpgn), JPEG);

        assertThat(result.bytes()).isEqualTo(ImageFixtures.jpeg(64, 64));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0x02, 0x7F, 0xBF, 0xC8, 0xCC})
    void should_reject_when_jpegHasReservedOrUnlistedMarker(int marker) {
        byte[] seg = ImageFixtures.jpegSegment(marker, new byte[] {1, 2, 3});

        assertMalformed(ImageFixtures.jpegWithSegments(64, 64, 0xC0, seg), JPEG);
    }

    @Test
    void should_keepDqtDhtDri_when_jpegHasThem() {
        byte[] dqt = ImageFixtures.jpegSegment(0xDB, new byte[65]);
        byte[] dht = ImageFixtures.jpegSegment(0xC4, new byte[20]);
        byte[] dri = ImageFixtures.jpegSegment(0xDD, new byte[] {0, 4});
        byte[] input = ImageFixtures.jpegWithSegments(64, 64, 0xC0, dqt, dht, dri);

        assertThat(ok(input, JPEG).bytes()).isSameAs(input);
    }

    /** Test-local little-endian read so the assertion does not reuse production helpers. */
    private static final class ByteSpansProbe {
        static long riffSize(byte[] b) {
            return (b[4] & 0xFFL) | ((b[5] & 0xFFL) << 8) | ((b[6] & 0xFFL) << 16) | ((b[7] & 0xFFL) << 24);
        }
    }
}
