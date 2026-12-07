package com.beautica.media;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Tiny, structurally complete JPEG / PNG / WebP files built byte by byte (no encoder, no pixel data), so a
 * fixture may DECLARE any dimensions (a 30000x30000 PNG is under 100 bytes) and each defect is explicit.
 * Phase 615 fixtures; also the "real, complete image" replacement for the old magic-bytes-plus-junk uploads.
 */
public final class ImageFixtures {

    private static final byte[] SCAN_DATA = {0x12, 0x34, (byte) 0xFF, 0x00, 0x56, (byte) 0xFF, (byte) 0xD0, 0x78};
    public static final byte[] EXIF_GPS_SEGMENT_BODY =
            "Exif\0\0MM\0*GPSLatitudeRef N GPSLongitude 50.45,30.52".getBytes(StandardCharsets.ISO_8859_1);

    private ImageFixtures() {}

    // ------------------------------------------------------------------------------------------ JPEG

    public static byte[] jpeg() {
        return jpeg(64, 64);
    }

    /** SOI, JFIF APP0, SOF0 (1 component), SOS + entropy data, EOI. */
    public static byte[] jpeg(int width, int height) {
        return jpegWithSegments(width, height, 0xC0, new byte[0][]);
    }

    /** As {@link #jpeg(int, int)} with {@code sofMarker} (0xC2 progressive, 0xC3 lossless, 0xC9 arithmetic). */
    public static byte[] jpegWithSof(int width, int height, int sofMarker) {
        return jpegWithSegments(width, height, sofMarker, new byte[0][]);
    }

    /** {@code extra} segments are full {@code FF xx len payload} segments inserted after the JFIF APP0. */
    public static byte[] jpegWithSegments(int width, int height, int sofMarker, byte[]... extra) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8});
        out.writeBytes(jpegSegment(0xE0, "JFIF\0\1\1\0\0\1\0\1\0\0".getBytes(StandardCharsets.ISO_8859_1)));
        for (byte[] segment : extra) {
            out.writeBytes(segment);
        }
        out.writeBytes(jpegSegment(sofMarker, new byte[] {8, (byte) (height >> 8), (byte) height,
                (byte) (width >> 8), (byte) width, 1, 1, 0x11, 0}));
        out.writeBytes(jpegSegment(0xDA, new byte[] {1, 1, 0, 0, 63, 0}));
        out.writeBytes(SCAN_DATA);
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD9});
        return out.toByteArray();
    }

    public static byte[] jpegSegment(int marker, byte[] payload) {
        byte[] seg = new byte[payload.length + 4];
        seg[0] = (byte) 0xFF;
        seg[1] = (byte) marker;
        seg[2] = (byte) ((payload.length + 2) >> 8);
        seg[3] = (byte) (payload.length + 2);
        System.arraycopy(payload, 0, seg, 4, payload.length);
        return seg;
    }

    public static byte[] iccSegment() {
        return jpegSegment(0xE2, "ICC_PROFILE\0\1\1profile-bytes".getBytes(StandardCharsets.ISO_8859_1));
    }

    /** A JPEG carrying EXIF with GPS tags, an XMP APP1, a COM and an ICC APP2 (the GPS fixture of MED-42). */
    public static byte[] jpegWithGpsMetadata() {
        return jpegWithSegments(64, 64, 0xC0,
                jpegSegment(0xE1, EXIF_GPS_SEGMENT_BODY),
                jpegSegment(0xE1, "http://ns.adobe.com/xap/1.0/\0<x:xmpmeta/>".getBytes(StandardCharsets.ISO_8859_1)),
                jpegSegment(0xFE, "comment".getBytes(StandardCharsets.ISO_8859_1)),
                iccSegment());
    }

    /** A valid JPEG of exactly {@code size} bytes: padding sits inside the entropy-coded data, before EOI. */
    public static byte[] jpegOfSize(int size) {
        return jpegOfSize(size, 64, 64);
    }

    /** As {@link #jpegOfSize(int)} declaring {@code width x height} in the SOF. */
    public static byte[] jpegOfSize(int size, int width, int height) {
        byte[] base = jpeg(width, height);
        byte[] out = new byte[Math.max(size, base.length)];
        System.arraycopy(base, 0, out, 0, base.length - 2);
        java.util.Arrays.fill(out, base.length - 2, out.length - 2, (byte) 0x20);
        out[out.length - 2] = (byte) 0xFF;
        out[out.length - 1] = (byte) 0xD9;
        return out;
    }

    /** A progressive JPEG with {@code scans} empty scans (SOS header, no entropy data) before EOI. */
    public static byte[] jpegWithScans(int scans) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD8});
        out.writeBytes(jpegSegment(0xC2, new byte[] {8, 0, 64, 0, 64, 1, 1, 0x11, 0}));
        for (int i = 0; i < scans; i++) {
            out.writeBytes(jpegSegment(0xDA, new byte[] {1, 1, 0, 0, 63, 0}));
        }
        out.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xD9});
        return out.toByteArray();
    }

    /** A JPEG whose body is {@code count} empty COM segments ({@code FF FE 00 02}) before the SOF. */
    public static byte[] jpegWithEmptyComments(int count) {
        byte[] comments = new byte[count * 4];
        for (int i = 0; i < count; i++) {
            comments[4 * i] = (byte) 0xFF;
            comments[4 * i + 1] = (byte) 0xFE;
            comments[4 * i + 3] = 2;
        }
        return jpegWithSegments(64, 64, 0xC0, comments);
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------------------------------- PNG

    public static byte[] png() {
        return png(64, 64);
    }

    /** Signature, IHDR (8-bit RGBA), one IDAT of opaque bytes (never inflated), IEND; every CRC valid. */
    public static byte[] png(int width, int height) {
        return pngWithChunks(width, height, new byte[0][]);
    }

    /** {@code extraChunks} (from {@link #pngChunk}) are inserted between IHDR and the IDAT. */
    public static byte[] pngWithChunks(int width, int height, byte[]... extraChunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        out.writeBytes(pngChunk("IHDR", ihdr(width, height)));
        for (byte[] chunk : extraChunks) {
            out.writeBytes(chunk);
        }
        out.writeBytes(pngChunk("IDAT", new byte[] {0x78, (byte) 0x9C, 1, 2, 3, 4, 5}));
        out.writeBytes(pngChunk("IEND", new byte[0]));
        return out.toByteArray();
    }

    public static byte[] ihdr(long width, long height) {
        return new byte[] {(byte) (width >> 24), (byte) (width >> 16), (byte) (width >> 8), (byte) width,
                (byte) (height >> 24), (byte) (height >> 16), (byte) (height >> 8), (byte) height, 8, 6, 0, 0, 0};
    }

    public static byte[] pngChunk(String type, byte[] data) {
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(be32(data.length));
        out.writeBytes(typeBytes);
        out.writeBytes(data);
        out.writeBytes(be32(crc.getValue()));
        return out.toByteArray();
    }

    private static byte[] be32(long v) {
        return new byte[] {(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    // ------------------------------------------------------------------------------------------ WebP

    public static byte[] webpLossy(int width, int height) {
        byte[] data = {0x10, 0, 0, (byte) 0x9D, 0x01, 0x2A, (byte) width, (byte) (width >> 8),
                (byte) height, (byte) (height >> 8), 0, 0};
        return riff(webpChunk("VP8 ", data));
    }

    public static byte[] webpLossless(int width, int height) {
        long bits = (width - 1) | ((long) (height - 1) << 14);
        byte[] data = {0x2F, (byte) bits, (byte) (bits >> 8), (byte) (bits >> 16), (byte) (bits >> 24), 0, 0, 0};
        return riff(webpChunk("VP8L", data));
    }

    /** VP8X canvas {@code canvasW x canvasH} (flags as given) followed by {@code chunks}; no bitstream added. */
    public static byte[] webpVp8x(int flags, int canvasW, int canvasH, byte[]... chunks) {
        int w = canvasW - 1;
        int h = canvasH - 1;
        byte[] vp8x = {(byte) flags, 0, 0, 0, (byte) w, (byte) (w >> 8), (byte) (w >> 16),
                (byte) h, (byte) (h >> 8), (byte) (h >> 16)};
        byte[][] all = new byte[chunks.length + 1][];
        all[0] = webpChunk("VP8X", vp8x);
        System.arraycopy(chunks, 0, all, 1, chunks.length);
        return riff(concat(all));
    }

    /** Still VP8X + ALPH + lossless bitstream, no metadata. */
    public static byte[] webpVp8xAlpha(int width, int height) {
        return webpVp8x(0x10, width, height, webpChunk("ALPH", new byte[] {0, 1, 2, 3}), losslessChunk(width, height));
    }

    public static byte[] losslessChunk(int width, int height) {
        long bits = (width - 1) | ((long) (height - 1) << 14);
        return webpChunk("VP8L", new byte[] {0x2F, (byte) bits, (byte) (bits >> 8), (byte) (bits >> 16),
                (byte) (bits >> 24), 0, 0, 0});
    }

    public static byte[] webpChunk(String fourcc, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(fourcc.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(le32(data.length));
        out.writeBytes(data);
        if ((data.length & 1) == 1) {
            out.write(0);
        }
        return out.toByteArray();
    }

    /** RIFF/WEBP wrapper with a correct size field. */
    public static byte[] riff(byte[] chunks) {
        return concat("RIFF".getBytes(StandardCharsets.US_ASCII), le32(chunks.length + 4L),
                "WEBP".getBytes(StandardCharsets.US_ASCII), chunks);
    }

    private static byte[] le32(long v) {
        return new byte[] {(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }
}
