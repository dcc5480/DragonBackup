package io.github.dcc5480.dragonbackup.core.store;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * A byte-level diff of a jar entry against an older version of it (store format 13): runs of
 * new bytes and copies from the older version. Repeated: LEB128 count and that many new
 * bytes, then, unless the diff ends there, LEB128 length and zigzag LEB128 distance of a copy
 * from the end of the copy before it. It is not compressed here: the group holding it is.
 */
public final class ByteDiff {
    /** Shorter matches cost more to record than they save once the group is deflated. */
    static final int MIN_MATCH = 16;
    /** Neither version may be larger: both are in memory, with a table of up to 16 MiB. */
    public static final int MAX_INPUT = 16 << 20;
    private static final int MAX_HASH_BITS = 22;

    private ByteDiff() {
    }

    /** The diff turning base into target, or null if either is too small or too large for one. */
    public static byte[] encode(byte[] base, byte[] target) {
        if (base.length < MIN_MATCH || target.length < MIN_MATCH || base.length > MAX_INPUT || target.length > MAX_INPUT) {
            return null;
        }
        int bits = Math.max(8, Math.min(MAX_HASH_BITS, 33 - Integer.numberOfLeadingZeros(base.length)));
        int[] table = new int[1 << bits];
        Arrays.fill(table, -1);
        ByteBuffer b = ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer t = ByteBuffer.wrap(target).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i + 8 <= base.length; i++) {
            table[hash(b.getLong(i), bits)] = i;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(target.length / 4 + 32);
        int literal = 0;
        int i = 0;
        int last = 0;
        while (i + 8 <= target.length) {
            int candidate = table[hash(t.getLong(i), bits)];
            int length = 0;
            if (candidate >= 0) {
                while (candidate + length < base.length && i + length < target.length && base[candidate + length] == target[i + length]) {
                    length++;
                }
            }
            if (length < MIN_MATCH) {
                i++;
                continue;
            }
            int back = 0;
            while (i - back > literal && candidate - back > 0 && target[i - back - 1] == base[candidate - back - 1]) {
                back++;
            }
            int start = i - back;
            int from = candidate - back;
            int run = length + back;
            write(out, start - literal);
            out.write(target, literal, start - literal);
            write(out, run);
            int distance = from - last;
            write(out, (distance << 1 ^ distance >> 31) & 0xFFFFFFFFL);
            last = from + run;
            i = start + run;
            literal = i;
        }
        write(out, target.length - literal);
        out.write(target, literal, target.length - literal);
        return out.toByteArray();
    }

    private static int hash(long v, int bits) {
        return (int) (v * 0x9E3779B97F4A7C15L >>> 64 - bits);
    }

    /** The version a diff makes of base, of exactly size bytes; a damaged diff fails. */
    public static byte[] apply(byte[] base, byte[] diff, int size) throws IOException {
        return apply(base, diff, 0, diff.length, size);
    }

    /** As above, the diff being diff[off, off + len). */
    public static byte[] apply(byte[] base, byte[] diff, int off, int len, int size) throws IOException {
        if (size < 0 || len < 1 || off < 0 || off > diff.length - len) {
            throw damaged();
        }
        byte[] out = new byte[size];
        int end = off + len;
        int p = off;
        int q = 0;
        long last = 0;
        int[] at = {p};
        while (true) {
            at[0] = p;
            long literal = read(diff, at, end);
            p = at[0];
            if (literal > end - p || literal > size - q) {
                throw damaged();
            }
            System.arraycopy(diff, p, out, q, (int) literal);
            p += (int) literal;
            q += (int) literal;
            if (p == end) {
                break;
            }
            at[0] = p;
            long run = read(diff, at, end);
            long zigzag = read(diff, at, end);
            p = at[0];
            long distance = (int) (zigzag >>> 1) ^ -(int) (zigzag & 1);
            long from = last + distance;
            if (run < 1 || run > size - q || from < 0 || from > base.length - run) {
                throw damaged();
            }
            System.arraycopy(base, (int) from, out, q, (int) run);
            q += (int) run;
            last = from + run;
        }
        if (q != size) {
            throw damaged();
        }
        return out;
    }

    private static IOException damaged() {
        return new IOException("A stored jar entry's diff is damaged");
    }

    private static void write(ByteArrayOutputStream out, long value) {
        while (value >= 0x80) {
            out.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static long read(byte[] data, int[] at, int end) throws IOException {
        long value = 0;
        int shift = 0;
        int p = at[0];
        while (true) {
            if (p >= end || shift > 35) {
                throw damaged();
            }
            int b = data[p++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                at[0] = p;
                return value;
            }
            shift += 7;
        }
    }
}
