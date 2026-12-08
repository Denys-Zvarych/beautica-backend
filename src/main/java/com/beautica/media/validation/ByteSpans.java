package com.beautica.media.validation;

/** Byte reads plus the in-place "remove these spans" compaction (returns the new length) shared by the three format walkers. */
final class ByteSpans {

    /** Walkers count every segment/chunk; a file with more is rejected (bounds work and memory per upload). */
    static final int MAX_SEGMENTS = 4096;
    /** Total ICC profile bytes kept per file (JPEG APP2 ICC_PROFILE, PNG iCCP, WebP ICCP). */
    static final long MAX_ICC_BYTES = 1L << 20;

    private final byte[] source;
    /** Flat {@code start, end} pairs, ascending; an adjacent drop extends the previous pair. */
    private int[] dropped = new int[8];
    private int used;
    private int segments;

    ByteSpans(byte[] source) {
        this.source = source;
    }

    /** Counts one segment/chunk; throws once {@link #MAX_SEGMENTS} is exceeded. */
    void countSegment() {
        if (++segments > MAX_SEGMENTS) {
            throw ImageRejection.malformed();
        }
    }

    void drop(int startInclusive, int endExclusive) {
        if (used > 0 && dropped[used - 1] == startInclusive) {
            dropped[used - 1] = endExclusive;
            return;
        }
        if (used == dropped.length) {
            dropped = java.util.Arrays.copyOf(dropped, used * 2);
        }
        dropped[used++] = startInclusive;
        dropped[used++] = endExclusive;
    }

    boolean anyDropped() {
        return used > 0;
    }

    /**
     * Removes the dropped spans IN PLACE (kept bytes shift left; ascending, non-overlapping spans make the overlapping
     * {@link System#arraycopy} safe) and returns the new length — no second array. With nothing dropped the source is
     * untouched and its length is returned (byte-identical normal path). Call only once validation is complete.
     */
    int compact() {
        int out = 0;
        int in = 0;
        for (int i = 0; i < used; i += 2) {
            int keep = dropped[i] - in;
            System.arraycopy(source, in, source, out, keep);
            out += keep;
            in = dropped[i + 1];
        }
        if (used == 0) {
            return source.length;
        }
        System.arraycopy(source, in, source, out, source.length - in);
        return out + (source.length - in);
    }

    /** A chunk-type constant computed once at class init (no per-chunk String). */
    static int fourcc(String tag) {
        return (tag.charAt(0) << 24) | (tag.charAt(1) << 16) | (tag.charAt(2) << 8) | tag.charAt(3);
    }

    /** The 4 bytes at {@code i} as a big-endian int, comparable with {@link #fourcc(String)}. */
    static int fourcc(byte[] b, int i) {
        return (u8(b, i) << 24) | (u8(b, i + 1) << 16) | (u8(b, i + 2) << 8) | u8(b, i + 3);
    }

    static int u8(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    static int u16be(byte[] b, int i) {
        return (u8(b, i) << 8) | u8(b, i + 1);
    }

    static long u32be(byte[] b, int i) {
        return ((long) u16be(b, i) << 16) | u16be(b, i + 2);
    }

    static int u16le(byte[] b, int i) {
        return u8(b, i) | (u8(b, i + 1) << 8);
    }

    static long u32le(byte[] b, int i) {
        return u16le(b, i) | ((long) u16le(b, i + 2) << 16);
    }

    static boolean matches(byte[] b, int offset, byte[] expected) {
        if (offset < 0 || offset + expected.length > b.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (b[offset + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    static boolean ascii(byte[] b, int offset, String tag) {
        return matches(b, offset, tag.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
}
