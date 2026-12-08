package com.beautica.media.validation;

import static com.beautica.media.validation.ByteSpans.fourcc;
import static com.beautica.media.validation.ByteSpans.u16le;
import static com.beautica.media.validation.ByteSpans.u32le;
import static com.beautica.media.validation.ByteSpans.u8;

/** WebP walker (MED-40/41/42): RIFF size == file length, still VP8/VP8L/VP8X only, EXIF/XMP/unknown dropped. */
final class WebpStructure {

    private static final int RIFF_HEADER = 12;
    private static final int CHUNK_HEADER = 8;
    private static final int VP8X_FLAGS_OFFSET = RIFF_HEADER + CHUNK_HEADER;
    private static final int VP8X_ANIMATION = 0x02;
    private static final int VP8X_XMP_AND_EXIF = 0x0C;
    private static final int DIMENSION_14_BIT = 0x3FFF;
    private static final int VP8 = fourcc("VP8 ");
    private static final int VP8L = fourcc("VP8L");
    private static final int VP8X = fourcc("VP8X");
    private static final int ALPH = fourcc("ALPH");
    private static final int ICCP = fourcc("ICCP");
    private static final int ANIM = fourcc("ANIM");
    private static final int ANMF = fourcc("ANMF");

    private WebpStructure() {}

    static ValidatedImage validate(byte[] b) {
        if (b.length < RIFF_HEADER + CHUNK_HEADER || !ByteSpans.ascii(b, 0, "RIFF")
                || !ByteSpans.ascii(b, 8, "WEBP") || u32le(b, 4) + 8 != b.length) {
            throw ImageRejection.malformed();
        }
        ByteSpans spans = new ByteSpans(b);
        int[] canvas = null;
        int[] bitstream = null;
        boolean vp8x = false;
        long iccBytes = 0;
        int pos = RIFF_HEADER;
        while (pos < b.length) {
            spans.countSegment();
            if (pos + CHUNK_HEADER > b.length) {
                throw ImageRejection.malformed();
            }
            int type = fourcc(b, pos);
            long size = u32le(b, pos + 4);
            long end = pos + CHUNK_HEADER + size + (size & 1);
            if (end > b.length || !chunkAllowedAt(pos, type)) {
                throw ImageRejection.malformed();
            }
            int data = pos + CHUNK_HEADER;
            if (type == VP8X) {
                canvas = readCanvas(b, data, size);
                vp8x = true;
            } else if (type == VP8 || type == VP8L) {
                if (bitstream != null) {
                    throw ImageRejection.malformed();
                }
                bitstream = type == VP8L ? readLossless(b, data, size) : readLossy(b, data, size);
                ImageRejection.requireWithinPixelCap(bitstream[0], bitstream[1]);
            } else if (type == ANIM || type == ANMF) {
                throw ImageRejection.malformed();
            } else if (type == ICCP) {
                iccBytes += size;
                if (iccBytes > ByteSpans.MAX_ICC_BYTES) {
                    throw ImageRejection.malformed();
                }
            }
            if (!isKept(type)) {
                spans.drop(pos, (int) end);
            }
            pos = (int) end;
        }
        return finish(spans, b, vp8x, canvas, bitstream);
    }

    private static boolean isKept(int type) {
        return type == VP8 || type == VP8L || type == VP8X || type == ALPH || type == ICCP;
    }

    /** The file opens with VP8, VP8L or VP8X; VP8X may not appear later. */
    private static boolean chunkAllowedAt(int pos, int type) {
        if (pos == RIFF_HEADER) {
            return type == VP8 || type == VP8L || type == VP8X;
        }
        return type != VP8X;
    }

    private static ValidatedImage finish(ByteSpans spans, byte[] b, boolean vp8x, int[] canvas, int[] bitstream) {
        if (bitstream == null || (vp8x && (canvas[0] != bitstream[0] || canvas[1] != bitstream[1]))) {
            throw ImageRejection.malformed();
        }
        int length = spans.compact();
        if (spans.anyDropped()) {
            rewriteHeader(b, length, vp8x);
        }
        return new ValidatedImage(b, length, bitstream[0], bitstream[1], "image/webp");
    }

    private static void rewriteHeader(byte[] out, int length, boolean vp8x) {
        long riffSize = length - 8L;
        for (int i = 0; i < 4; i++) {
            out[4 + i] = (byte) (riffSize >>> (8 * i));
        }
        if (vp8x) {
            out[VP8X_FLAGS_OFFSET] &= (byte) ~VP8X_XMP_AND_EXIF;
        }
    }

    private static int[] readCanvas(byte[] b, int data, long size) {
        if (size < 10 || (u8(b, data) & VP8X_ANIMATION) != 0) {
            throw ImageRejection.malformed();
        }
        int width = 1 + u24le(b, data + 4);
        int height = 1 + u24le(b, data + 7);
        ImageRejection.requireWithinPixelCap(width, height);
        return new int[] {width, height};
    }

    private static int[] readLossy(byte[] b, int data, long size) {
        boolean keyFrame = size >= 10 && (u8(b, data) & 1) == 0;
        if (!keyFrame || u8(b, data + 3) != 0x9D || u8(b, data + 4) != 0x01 || u8(b, data + 5) != 0x2A) {
            throw ImageRejection.malformed();
        }
        int width = u16le(b, data + 6) & DIMENSION_14_BIT;
        int height = u16le(b, data + 8) & DIMENSION_14_BIT;
        if (width == 0 || height == 0) {
            throw ImageRejection.malformed();
        }
        return new int[] {width, height};
    }

    private static int[] readLossless(byte[] b, int data, long size) {
        if (size < 5 || u8(b, data) != 0x2F) {
            throw ImageRejection.malformed();
        }
        long bits = u32le(b, data + 1);
        return new int[] {(int) (bits & DIMENSION_14_BIT) + 1, (int) ((bits >> 14) & DIMENSION_14_BIT) + 1};
    }

    private static int u24le(byte[] b, int i) {
        return u8(b, i) | (u8(b, i + 1) << 8) | (u8(b, i + 2) << 16);
    }
}
