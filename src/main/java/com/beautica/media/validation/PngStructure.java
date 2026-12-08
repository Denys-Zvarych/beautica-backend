package com.beautica.media.validation;

import static com.beautica.media.validation.ByteSpans.fourcc;
import static com.beautica.media.validation.ByteSpans.u32be;
import static com.beautica.media.validation.ByteSpans.u8;

import java.util.zip.CRC32;

/** PNG walker (MED-40/41/42): signature, IHDR, CRC-checked chunks, consecutive IDAT, IEND last; no APNG. */
final class PngStructure {

    private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int IHDR_LENGTH = 13;
    private static final long MAX_DIMENSION = 0x7FFFFFFFL;
    private static final int CHUNK_OVERHEAD = 12;
    private static final int ASCII_CASE_BIT = 0x20;

    private static final int IHDR = fourcc("IHDR");
    private static final int PLTE = fourcc("PLTE");
    private static final int IDAT = fourcc("IDAT");
    private static final int IEND = fourcc("IEND");
    private static final int TRNS = fourcc("tRNS");
    private static final int GAMA = fourcc("gAMA");
    private static final int CHRM = fourcc("cHRM");
    private static final int SRGB = fourcc("sRGB");
    private static final int ICCP = fourcc("iCCP");
    private static final int SBIT = fourcc("sBIT");
    private static final int PHYS = fourcc("pHYs");
    private static final int BKGD = fourcc("bKGD");
    private static final int[] KEPT = {IHDR, PLTE, IDAT, IEND, TRNS, GAMA, CHRM, SRGB, ICCP, SBIT, PHYS, BKGD};
    private static final int[] ANIMATION = {fourcc("acTL"), fourcc("fcTL"), fourcc("fdAT")};

    private static final int MAX_PLTE = 768;
    private static final int MAX_TRNS = 256;
    private static final int MAX_BKGD = 6;
    private static final int MAX_SBIT = 4;

    private PngStructure() {}

    static ValidatedImage validate(byte[] b) {
        if (!ByteSpans.matches(b, 0, SIGNATURE)) {
            throw ImageRejection.malformed();
        }
        int pos = SIGNATURE.length;
        long width = 0;
        long height = 0;
        long iccBytes = 0;
        boolean idatSeen = false;
        boolean idatEnded = false;
        boolean first = true;
        ByteSpans spans = new ByteSpans(b);
        while (true) {
            spans.countSegment();
            if (pos + CHUNK_OVERHEAD > b.length) {
                throw ImageRejection.malformed();
            }
            long length = u32be(b, pos);
            long end = pos + CHUNK_OVERHEAD + length;
            if (length > MAX_DIMENSION || end > b.length) {
                throw ImageRejection.malformed();
            }
            int type = chunkType(b, pos + 4);
            if (first != (type == IHDR)) {
                throw ImageRejection.malformed();
            }
            requireCrc(b, pos, (int) length);
            if (type == IHDR) {
                requireIhdrFields(b, pos, length);
                width = u32be(b, pos + 8);
                height = u32be(b, pos + 12);
                ImageRejection.requireWithinPixelCap(width, height);
                first = false;
            } else if (type == IDAT) {
                if (idatEnded) {
                    throw ImageRejection.malformed();
                }
                idatSeen = true;
            } else if (type == IEND) {
                if (!idatSeen || length != 0 || end != b.length) {
                    throw ImageRejection.malformed();
                }
                return new ValidatedImage(b, spans.compact(), (int) width, (int) height, "image/png");
            } else {
                requireAllowedAncillary(type, length);
                idatEnded = idatSeen;
                if (type == ICCP) {
                    iccBytes += length;
                    if (iccBytes > ByteSpans.MAX_ICC_BYTES) {
                        throw ImageRejection.malformed();
                    }
                }
            }
            if (!isKept(type)) {
                spans.drop(pos, (int) end);
            }
            pos = (int) end;
        }
    }

    private static boolean isKept(int type) {
        for (int kept : KEPT) {
            if (kept == type) {
                return true;
            }
        }
        return false;
    }

    private static int chunkType(byte[] b, int offset) {
        for (int i = 0; i < 4; i++) {
            int c = u8(b, offset + i) | ASCII_CASE_BIT;
            if (c < 'a' || c > 'z') {
                throw ImageRejection.malformed();
            }
        }
        return fourcc(b, offset);
    }

    private static void requireCrc(byte[] b, int pos, int length) {
        CRC32 crc = new CRC32();
        crc.update(b, pos + 4, length + 4);
        if (crc.getValue() != u32be(b, pos + 8 + length)) {
            throw ImageRejection.malformed();
        }
    }

    private static void requireIhdrFields(byte[] b, int pos, long length) {
        if (length != IHDR_LENGTH) {
            throw ImageRejection.malformed();
        }
        long width = u32be(b, pos + 8);
        long height = u32be(b, pos + 12);
        int depth = u8(b, pos + 16);
        int colour = u8(b, pos + 17);
        boolean legal = width >= 1 && width <= MAX_DIMENSION && height >= 1 && height <= MAX_DIMENSION
                && legalDepth(colour, depth)
                && u8(b, pos + 18) == 0 && u8(b, pos + 19) == 0 && u8(b, pos + 20) <= 1;
        if (!legal) {
            throw ImageRejection.malformed();
        }
    }

    private static boolean legalDepth(int colourType, int depth) {
        return switch (colourType) {
            case 0 -> depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            case 2, 4, 6 -> depth == 8 || depth == 16;
            default -> false;
        };
    }

    /** Rejects APNG, unknown critical chunks and fixed-size chunks of a non-standard length. */
    private static void requireAllowedAncillary(int type, long length) {
        boolean critical = (type >>> 24 & ASCII_CASE_BIT) == 0;
        boolean animated = type == ANIMATION[0] || type == ANIMATION[1] || type == ANIMATION[2];
        if (animated || (critical && !isKept(type)) || !standardLength(type, length)) {
            throw ImageRejection.malformed();
        }
    }

    private static boolean standardLength(int type, long length) {
        if (type == GAMA) {
            return length == 4;
        }
        if (type == SRGB) {
            return length == 1;
        }
        if (type == PHYS) {
            return length == 9;
        }
        if (type == CHRM) {
            return length == 32;
        }
        if (type == BKGD) {
            return length >= 1 && length <= MAX_BKGD;
        }
        if (type == SBIT) {
            return length >= 1 && length <= MAX_SBIT;
        }
        if (type == TRNS) {
            return length >= 1 && length <= MAX_TRNS;
        }
        if (type == PLTE) {
            return length >= 3 && length <= MAX_PLTE && length % 3 == 0;
        }
        return true;
    }
}
