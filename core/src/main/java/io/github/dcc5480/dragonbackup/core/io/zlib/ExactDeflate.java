package io.github.dcc5480.dragonbackup.core.io.zlib;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Raw deflate that writes the bytes standard zlib writes (windowBits 15, memLevel 8, the
 * default strategy), on any machine: unlike java.util.zip.Deflater, whose output depends on
 * the zlib the JVM was built with or links (zlib-ng writes other, valid bytes). Deflate, Tree
 * and StaticTree are JZlib's (see their headers and THIRD-PARTY-NOTICES.txt), less its wrappers
 * and the block-truncation heuristic that zlib itself compiles out.
 */
public final class ExactDeflate {
    private static final int Z_FINISH = 4;
    private static final int Z_STREAM_END = 1;

    private static final class State {
        final ZStream stream = new ZStream();
        final Deflate deflate = new Deflate(stream);
        final byte[] out = new byte[1 << 16];

        State() {
            stream.dstate = deflate;
            deflate.init(6);
        }

        void start(byte[] data, int off, int len, int level) {
            deflate.reset(level);
            stream.next_in = data;
            stream.next_in_index = off;
            stream.avail_in = len;
        }

        void clear() {
            stream.next_in = null;
            stream.next_out = null;
        }
    }

    private static final ThreadLocal<State> STATE = ThreadLocal.withInitial(State::new);

    private ExactDeflate() {
    }

    /** data[off, off + len) as a raw deflate stream at level (1 to 9). */
    public static byte[] deflate(byte[] data, int off, int len, int level) {
        checkLevel(level);
        State s = STATE.get();
        s.start(data, off, len, level);
        try {
            ByteArrayOutputStream result = new ByteArrayOutputStream(Math.max(64, len / 2));
            int status;
            do {
                s.stream.next_out = s.out;
                s.stream.next_out_index = 0;
                s.stream.avail_out = s.out.length;
                status = s.deflate.deflate(Z_FINISH);
                result.write(s.out, 0, s.out.length - s.stream.avail_out);
            } while (status != Z_STREAM_END);
            return result.toByteArray();
        } finally {
            s.clear();
        }
    }

    public static byte[] deflate(byte[] data, int level) {
        return deflate(data, 0, data.length, level);
    }

    /**
     * Whether raw is what expected[off, off + len) inflates from at this level, stopping at the
     * first byte that differs: a wrong level costs one block, not the whole entry.
     */
    public static boolean matches(byte[] raw, byte[] expected, int off, int len, int level) {
        checkLevel(level);
        State s = STATE.get();
        s.start(raw, 0, raw.length, level);
        try {
            int at = 0;
            int status;
            do {
                s.stream.next_out = s.out;
                s.stream.next_out_index = 0;
                s.stream.avail_out = s.out.length;
                status = s.deflate.deflate(Z_FINISH);
                int n = s.out.length - s.stream.avail_out;
                if (at + n > len || !same(s.out, expected, off + at, n)) {
                    return false;
                }
                at += n;
            } while (status != Z_STREAM_END);
            return at == len;
        } finally {
            s.clear();
        }
    }

    private static boolean same(byte[] a, byte[] b, int off, int n) {
        for (int i = 0; i < n; i++) {
            if (a[i] != b[off + i]) {
                return false;
            }
        }
        return true;
    }

    private static void checkLevel(int level) {
        if (level < 1 || level > 9) {
            throw new IllegalArgumentException("Deflate level " + level);
        }
    }

    /** The bytes java.util.zip.Deflater writes here, for comparing with this class. */
    static byte[] jvm(byte[] data, int level) {
        java.util.zip.Deflater d = new java.util.zip.Deflater(level, true);
        try {
            d.setInput(data);
            d.finish();
            byte[] buf = new byte[Math.max(1024, data.length / 2 + 64)];
            int n = 0;
            while (!d.finished()) {
                if (n == buf.length) {
                    buf = Arrays.copyOf(buf, buf.length * 2);
                }
                n += d.deflate(buf, n, buf.length - n);
            }
            return Arrays.copyOf(buf, n);
        } finally {
            d.end();
        }
    }

    /** Whether this JVM's Deflater writes what standard zlib writes, on varied inputs at every level. */
    public static boolean jvmIsStandard() {
        byte[][] samples = samples();
        for (byte[] sample : samples) {
            for (int level = 1; level <= 9; level++) {
                if (!Arrays.equals(jvm(sample, level), deflate(sample, level))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Short and long inputs of the kinds deflate treats differently, from a fixed seed. */
    private static byte[][] samples() {
        java.util.Random random = new java.util.Random(0x5A4C49424CL);
        byte[] noise = new byte[70000];
        random.nextBytes(noise);
        byte[] repeats = new byte[260000];
        for (int i = 0; i < repeats.length; ) {
            int run = 3 + random.nextInt(300);
            int from = i > 0 && random.nextBoolean() ? random.nextInt(i) : -1;
            for (int j = 0; j < run && i < repeats.length; j++, i++) {
                repeats[i] = from >= 0 ? repeats[from + j] : (byte) ('a' + random.nextInt(6));
            }
        }
        byte[] text = new byte[120000];
        String[] words = {"minecraft:", "stone", "block_states", "palette", "Name", "Properties", "\"waterlogged\"", "facing", "north", "0L", "sections"};
        for (int i = 0; i < text.length; ) {
            byte[] w = words[random.nextInt(words.length)].getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            for (int j = 0; j < w.length && i < text.length; j++, i++) {
                text[i] = w[j];
            }
        }
        return new byte[][]{new byte[0], {42}, Arrays.copyOf(text, 300), noise, repeats, text};
    }
}
