package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.io.Compression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Built-in preset dictionaries for stored diffs (store format 3).
 *
 * <p>Diffs are small (often under 200 bytes of msgpack) and repeat the same keys, NBT
 * paths, tag names and block names from chunk to chunk, which plain zlib cannot exploit
 * within one diff. A 32 KiB dictionary trained on diffs from Minecraft Alpha to 1.21
 * (by tools/build_diff_dictionary.py, removed with the Python engine) ships with the engine as
 * {@code dragonbackup/diff-dictionary-<id>.bin}. A stored diff is either a zlib stream (no
 * dictionary, as in format 2) or {@code 0x01, dictionary id (LEB128), raw deflate stream};
 * a zlib stream never starts with 0x01.
 *
 * <p>Store format 4 diffs use the compact layout ({@link DiffCodec}) and start with
 * {@code 0x02, dictionary id (LEB128)}; dictionary 2 was trained on that layout.
 *
 * <p>Shipped dictionaries never change. A better one is added under the next id and made
 * current; older diffs keep naming the dictionary they were compressed with.
 */
public final class DiffDictionaries {
    /** First byte of a diff compressed with a dictionary. */
    public static final int TAG = 0x01;
    /** The dictionary format 3 diffs were compressed with. */
    public static final int CURRENT = 1;
    /** First byte of a diff in the compact layout (store format 4). */
    public static final int COMPACT_TAG = 0x02;
    /**
     * First byte of a compact diff made with block palettes in one form (store format 12,
     * Diff.namedPalettes): an engine before it cannot read it, rather than replay it wrong.
     */
    public static final int NAMED_TAG = 0x03;
    /** The dictionary new (compact) diffs are compressed with. */
    public static final int CURRENT_COMPACT = 2;
    private static final int LEVEL = 6;
    private static final Map<Integer, byte[]> LOADED = new ConcurrentHashMap<>();

    private DiffDictionaries() {
    }

    /** A built-in dictionary by id. */
    public static byte[] dictionary(int id) throws IOException {
        byte[] d = LOADED.get(id);
        if (d != null) {
            return d;
        }
        String name = "/dragonbackup/diff-dictionary-" + id + ".bin";
        try (InputStream in = DiffDictionaries.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IOException("Diff needs dictionary " + id + ", which this version of Dragon Backup does not have");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
            d = out.toByteArray();
        }
        LOADED.put(id, d);
        return d;
    }

    /** Compresses diff msgpack for storage with the current dictionary. */
    public static byte[] encode(byte[] msgpack) {
        byte[] body;
        try {
            body = Compression.deflate(msgpack, LEVEL, true, dictionary(CURRENT));
        } catch (IOException e) {
            throw new IllegalStateException("The built-in diff dictionary is missing from the engine", e);
        }
        byte[] out = new byte[2 + body.length];
        out[0] = (byte) TAG;
        out[1] = (byte) CURRENT;  // ids below 128 take one byte
        System.arraycopy(body, 0, out, 2, body.length);
        return out;
    }

    /** Compresses compact diff msgpack for storage with the current compact dictionary. */
    public static byte[] encodeCompact(byte[] msgpack) {
        return encodeCompact(msgpack, COMPACT_TAG);
    }

    /** As above, with the given first byte (COMPACT_TAG or NAMED_TAG). */
    public static byte[] encodeCompact(byte[] msgpack, int tag) {
        byte[] body;
        try {
            body = Compression.deflate(msgpack, LEVEL, true, dictionary(CURRENT_COMPACT));
        } catch (IOException e) {
            throw new IllegalStateException("The built-in diff dictionary is missing from the engine", e);
        }
        byte[] out = new byte[2 + body.length];
        out[0] = (byte) tag;
        out[1] = (byte) CURRENT_COMPACT;  // ids below 128 take one byte
        System.arraycopy(body, 0, out, 2, body.length);
        return out;
    }

    /** Whether a stored diff is in the compact layout (store format 4; 12's 0x03 too). */
    public static boolean isCompact(byte[] stored) {
        return stored.length > 0 && ((stored[0] & 0xFF) == COMPACT_TAG || (stored[0] & 0xFF) == NAMED_TAG);
    }

    /** Whether a stored diff was made with block palettes in one form (Diff.namedPalettes). */
    public static boolean isNamed(byte[] stored) {
        return stored.length > 0 && (stored[0] & 0xFF) == NAMED_TAG;
    }

    /** The msgpack of a stored diff in any format (the compact layout for 0x02 diffs). */
    public static byte[] decode(byte[] stored) throws IOException {
        return decode(stored, Integer.MAX_VALUE);
    }

    /** As decode, but only the first limit bytes of a diff that uses a dictionary (all of others). */
    public static byte[] decode(byte[] stored, int limit) throws IOException {
        if (!usesDictionary(stored)) {
            return Compression.zlibDecompress(stored, 0, stored.length);
        }
        int id = 0;
        int shift = 0;
        int p = 1;
        while (true) {
            if (p >= stored.length || shift > 28) {
                throw new IOException("Truncated diff header");
            }
            int b = stored[p++] & 0xFF;
            id |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        return limit == Integer.MAX_VALUE ? Compression.inflateRaw(stored, p, stored.length - p, dictionary(id))
                : Compression.inflateRawHead(stored, p, stored.length - p, dictionary(id), limit);
    }

    /** Whether a stored diff uses a dictionary. */
    public static boolean usesDictionary(byte[] stored) {
        return stored.length > 0 && ((stored[0] & 0xFF) == TAG || isCompact(stored));
    }
}
