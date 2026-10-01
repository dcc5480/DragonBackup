package com.example.mcbackup.core.diff;

import com.example.mcbackup.core.io.Compression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Preset dictionaries for stored diffs (store format 3).
 *
 * <p>Diffs are small (often a few hundred bytes of msgpack) and repeat the same keys,
 * NBT paths and values from chunk to chunk, which plain zlib cannot exploit within one
 * diff. Each store builds a 32 KiB dictionary from its own diffs once it has enough of
 * them, and later diffs are compressed with it: 35-78% smaller on real and generated
 * worlds. A stored diff is either a zlib stream (no dictionary, as in format 2) or
 * {@code 0x01, dictionary id (LEB128), raw deflate stream}; a zlib stream never starts
 * with 0x01. The Python engine reads, writes and builds the same dictionaries.
 */
public final class DiffDictionaries {
    /** First byte of a diff compressed with a dictionary. */
    public static final int TAG = 0x01;
    /** Dictionary size: zlib's whole window. */
    public static final int SIZE = 32768;
    /** Bytes taken from the start of each sample diff (keys and paths come first). */
    public static final int SAMPLE_PREFIX = 2048;
    /** A dictionary is built only from at least this many diffs... */
    public static final int MIN_SAMPLES = 16;
    /** ...holding at least this many bytes of msgpack. */
    public static final int MIN_SAMPLE_BYTES = 4096;
    private static final int LEVEL = 6;

    private final Map<Integer, byte[]> byId = new ConcurrentHashMap<>();
    private volatile int currentId = -1;
    private volatile Long currentDataVersion;

    /** Registers a stored dictionary; the highest id is used for new diffs. */
    public synchronized void add(int id, byte[] dictionary, Long dataVersion) {
        byId.put(id, dictionary);
        if (id > currentId) {
            currentId = id;
            currentDataVersion = dataVersion;
        }
    }

    /** Whether new diffs are compressed with a dictionary. */
    public boolean hasCurrent() {
        return currentId >= 0;
    }

    /** Data version of the world the current dictionary was built from (may be null). */
    public Long currentDataVersion() {
        return currentDataVersion;
    }

    public int nextId() {
        return Math.max(1, currentId + 1);
    }

    /** Compresses diff msgpack for storage with the current dictionary (zlib if none). */
    public byte[] encode(byte[] msgpack) {
        int id = currentId;
        if (id < 0) {
            return Compression.zlibCompress(msgpack, LEVEL);
        }
        byte[] body = Compression.deflate(msgpack, LEVEL, true, byId.get(id));
        byte[] header = new byte[6];
        header[0] = (byte) TAG;
        int n = 1;
        for (int v = id; ; ) {
            if ((v & ~0x7F) == 0) {
                header[n++] = (byte) v;
                break;
            }
            header[n++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        byte[] out = new byte[n + body.length];
        System.arraycopy(header, 0, out, 0, n);
        System.arraycopy(body, 0, out, n, body.length);
        return out;
    }

    /** The msgpack of a stored diff in either format. */
    public byte[] decode(byte[] stored) throws IOException {
        if (stored.length == 0 || (stored[0] & 0xFF) != TAG) {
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
        byte[] dictionary = byId.get(id);
        if (dictionary == null) {
            throw new IOException("Diff needs dictionary " + id + ", which this store does not have");
        }
        return Compression.inflateRaw(stored, p, stored.length - p, dictionary);
    }

    /** Whether a stored diff uses a dictionary. */
    public static boolean usesDictionary(byte[] stored) {
        return stored.length > 0 && (stored[0] & 0xFF) == TAG;
    }

    /**
     * Builds a dictionary from sample diffs (msgpack, in a fixed order), or returns null if
     * there are too few. The start of each sample is taken, spread evenly over all of them,
     * keeping the last {@link #SIZE} bytes.
     */
    public static byte[] build(List<byte[]> samples) {
        List<byte[]> items = new ArrayList<>(samples.size());
        long total = 0;
        for (byte[] s : samples) {
            byte[] item = s.length > SAMPLE_PREFIX ? Arrays.copyOf(s, SAMPLE_PREFIX) : s;
            items.add(item);
            total += item.length;
        }
        if (items.size() < MIN_SAMPLES || total < MIN_SAMPLE_BYTES) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long selected = 0;
        long pos = 0;
        for (byte[] item : items) {
            if (selected * total <= pos * SIZE) {
                out.write(item, 0, item.length);
                selected += item.length;
            }
            pos += item.length;
        }
        byte[] all = out.toByteArray();
        return all.length <= SIZE ? all : Arrays.copyOfRange(all, all.length - SIZE, all.length);
    }
}
