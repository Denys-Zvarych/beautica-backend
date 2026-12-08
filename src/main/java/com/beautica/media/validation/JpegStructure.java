package com.beautica.media.validation;

import static com.beautica.media.validation.ByteSpans.u16be;
import static com.beautica.media.validation.ByteSpans.u8;

/** JPEG walker (MED-40/41/42): SOI, marker segments, one SOF0/1/2, entropy-coded scans, EOI as the last bytes. */
final class JpegStructure {

    private static final int FF = 0xFF;
    private static final int SOI = 0xD8;
    private static final int EOI = 0xD9;
    private static final int SOS = 0xDA;
    private static final int DNL = 0xDC;
    private static final int DHP = 0xDE;
    private static final int EXP = 0xDF;
    private static final int SOF0 = 0xC0;
    private static final int SOF2 = 0xC2;
    private static final int APP0 = 0xE0;
    private static final int APP1 = 0xE1;
    private static final int APP2 = 0xE2;
    private static final int APP14 = 0xEE;
    private static final int APP15 = 0xEF;
    private static final int COM = 0xFE;
    private static final int RST0 = 0xD0;
    private static final int RST7 = 0xD7;
    /** A progressive JPEG has a handful of scans; more is a decoder-CPU amplifier. */
    static final int MAX_SCANS = 100;
    /** JFIF APP0 without a thumbnail: marker + 16-byte length-prefixed body. */
    private static final int JFIF_SEGMENT_BYTES = 18;
    /** Adobe APP14: marker + 14-byte length-prefixed body. */
    private static final int ADOBE_SEGMENT_BYTES = 16;
    private static final byte[] JFIF_SIGNATURE = "JFIF\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] ICC_SIGNATURE = "ICC_PROFILE\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private JpegStructure() {}

    static ValidatedImage validate(byte[] b) {
        if (b.length < 4 || u8(b, 0) != FF || u8(b, 1) != SOI) {
            throw ImageRejection.malformed();
        }
        ByteSpans spans = new ByteSpans(b);
        int width = 0;
        int height = 0;
        int scans = 0;
        long iccBytes = 0;
        boolean sof = false;
        int pos = 2;
        while (true) {
            pos = skipFill(b, pos);
            int marker = u8(b, pos + 1);
            if (marker == EOI) {
                if (scans == 0 || pos + 2 != b.length) {
                    throw ImageRejection.malformed();
                }
                return new ValidatedImage(b, spans.compact(), width, height, "image/jpeg");
            }
            spans.countSegment();
            int end = segmentEnd(b, pos, marker);
            if (isSof(marker)) {
                if (sof || marker > SOF2) {
                    throw ImageRejection.malformed();
                }
                requireFrameLength(b, pos, end);
                height = u16be(b, pos + 5);
                width = u16be(b, pos + 7);
                if (width == 0 || height == 0) {
                    throw ImageRejection.malformed();
                }
                ImageRejection.requireWithinPixelCap(width, height);
                sof = true;
            } else if (marker == SOS) {
                if (!sof || ++scans > MAX_SCANS) {
                    throw ImageRejection.malformed();
                }
                pos = skipEntropyData(b, end);
                continue;
            } else if (isIccSegment(b, pos, marker)) {
                iccBytes += end - pos;
                if (iccBytes > ByteSpans.MAX_ICC_BYTES) {
                    throw ImageRejection.malformed();
                }
            } else if (isDroppedSegment(b, pos, end, marker)) {
                spans.drop(pos, end);
            }
            pos = end;
        }
    }

    /** Positions on an {@code FF xx} marker; fill {@code FF} bytes are skipped, anything else is truncation/garbage. */
    private static int skipFill(byte[] b, int pos) {
        int p = pos;
        while (p + 1 < b.length && u8(b, p) == FF && u8(b, p + 1) == FF) {
            p++;
        }
        if (p + 1 >= b.length || u8(b, p) != FF) {
            throw ImageRejection.malformed();
        }
        return p;
    }

    /** End (exclusive) of the length-prefixed segment at {@code pos}; standalone and deferred-size markers are not valid. */
    private static int segmentEnd(byte[] b, int pos, int marker) {
        boolean invalid = !isAllowedMarker(marker);
        if (invalid || pos + 4 > b.length) {
            throw ImageRejection.malformed();
        }
        int length = u16be(b, pos + 2);
        long end = (long) pos + 2 + length;
        if (length < 2 || end > b.length) {
            throw ImageRejection.malformed();
        }
        return (int) end;
    }

    /**
     * The allow-list of length-prefixed markers (EOI is handled before this): SOF0..2, DHT, SOS, DQT, DRI, APPn
     * (E0..EF), JPGn (F0..FD) and COM. Everything else (reserved 02..BF, JPG C8, DAC CC, other SOFn, DNL/DHP/EXP,
     * RSTn, SOI, TEM) is rejected.
     */
    private static boolean isAllowedMarker(int marker) {
        return (marker >= SOF0 && marker <= SOF2) || marker == 0xC4 || marker == SOS || marker == 0xDB
                || marker == 0xDD || (marker >= APP0 && marker <= COM);
    }

    /** SOF0..SOF15 except DHT (C4), JPG (C8) and DAC (CC). */
    private static boolean isSof(int marker) {
        return marker >= SOF0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }

    /** SOF segment: precision, height, width, component count and 3 bytes per component, all inside the segment. */
    private static void requireFrameLength(byte[] b, int pos, int end) {
        if (end - pos < 10) {
            throw ImageRejection.malformed();
        }
        int components = u8(b, pos + 9);
        if (components < 1 || components > 4 || end - pos < 10 + 3 * components) {
            throw ImageRejection.malformed();
        }
    }

    /** Scans entropy-coded data after an SOS header; returns the position of the next real marker. */
    private static int skipEntropyData(byte[] b, int from) {
        int i = from;
        while (i + 1 < b.length) {
            if (u8(b, i) != FF) {
                i++;
                continue;
            }
            int next = u8(b, i + 1);
            if (next == 0x00 || (next >= RST0 && next <= RST7)) {
                i += 2;
            } else if (next == FF) {
                i++;
            } else {
                return i;
            }
        }
        throw ImageRejection.malformed();
    }

    private static boolean isIccSegment(byte[] b, int pos, int marker) {
        return marker == APP2 && ByteSpans.matches(b, pos + 4, ICC_SIGNATURE);
    }

    /**
     * Kept: a JFIF APP0 with no thumbnail (exactly 16 bytes), an Adobe APP14 of exactly 14 bytes, ICC APP2.
     * Dropped (lossless): every other APP0 (JFXX, thumbnail-bearing JFIF), odd-sized APP14, APP1 (EXIF/XMP),
     * non-ICC APP2 (MPF), APP3..APP13, APP15, JPGn (F0..FD) and COM.
     */
    private static boolean isDroppedSegment(byte[] b, int pos, int end, int marker) {
        if (marker == APP0) {
            return !(end - pos == JFIF_SEGMENT_BYTES && ByteSpans.matches(b, pos + 4, JFIF_SIGNATURE));
        }
        if (marker == APP14) {
            return end - pos != ADOBE_SEGMENT_BYTES;
        }
        // DHT/DQT/DRI (< APP0) are kept; APP1, non-ICC APP2, APP3..APP13, APP15, JPGn (F0..FD) and COM are dropped.
        return marker >= APP0;
    }
}
