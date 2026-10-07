package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Files of {@link #THRESHOLD} bytes or more (store format 6) are never held in memory
 * whole: they are read and stored as parts of {@link #PART_SIZE} bytes (the last one
 * shorter) in the store's file_parts table, each under a 16-byte key (its XXH3-64 then its
 * XXH64, big-endian), so a part that is already stored is not stored again. The file's row
 * holds the parts' keys in order, and its content hash is the XXH3-64 of those keys. NBT
 * diffs are not made for them. Same layout as the Python engine (store_v2.py).
 */
public final class LargeFiles {
    public static final long THRESHOLD = 64L << 20;
    public static final int PART_SIZE = 8 << 20;
    public static final int KEY_SIZE = 16;

    private LargeFiles() {
    }

    /** Receives each part of a file as it is read; data is reused for the next part. */
    public interface PartConsumer {
        void accept(byte[] key, byte[] data, int length) throws IOException;
    }

    public static boolean isLarge(long size) {
        return size >= THRESHOLD;
    }

    public static byte[] partKey(byte[] data, int length) {
        byte[] key = new byte[KEY_SIZE];
        putLong(key, 0, XXHash.xxh3(data, 0, length));
        putLong(key, 8, XXHash.xxh64(data, 0, length, 0));
        return key;
    }

    /** The content hash of a file stored in parts: the XXH3-64 of the parts' keys. */
    public static byte[] contentHash(byte[] keys) {
        return XXHash.xxh3Digest(keys);
    }

    /** Reads a file part by part (to consumer, if given) and returns the parts' keys. */
    public static byte[] read(Path file, PartConsumer consumer) throws IOException {
        ByteArrayOutputStream keys = new ByteArrayOutputStream();
        byte[] buf = new byte[PART_SIZE];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = fill(in, buf)) > 0) {
                byte[] key = partKey(buf, n);
                keys.write(key, 0, key.length);
                if (consumer != null) {
                    consumer.accept(key, buf, n);
                }
                if (n < buf.length) {
                    break;
                }
            }
        }
        return keys.toByteArray();
    }

    /** The content hash recorded for a file on disk: by its parts if large, else of its bytes. */
    public static byte[] fileHash(Path file) throws IOException {
        return isLarge(Files.size(file)) ? contentHash(read(file, null)) : XXHash.xxh3Digest(Files.readAllBytes(file));
    }

    /** The stored bytes of a file kept in parts, read part by part. */
    public static InputStream open(BackupStore reader, String key, byte[] keys) {
        return new InputStream() {
            private int next;
            private byte[] part = new byte[0];
            private int pos;

            private boolean load() throws IOException {
                while (pos >= part.length) {
                    if (next * KEY_SIZE >= keys.length) {
                        return false;
                    }
                    byte[] k = Arrays.copyOfRange(keys, next * KEY_SIZE, (next + 1) * KEY_SIZE);
                    byte[] data = reader.getPart(k);
                    if (data == null) {
                        throw new IOException(key + ": part " + next + " is missing from the store");
                    }
                    if (!Arrays.equals(partKey(data, data.length), k)) {
                        throw new IOException(key + ": part " + next + " does not match its key (damaged)");
                    }
                    next++;
                    part = data;
                    pos = 0;
                }
                return true;
            }

            @Override
            public int read() throws IOException {
                return load() ? part[pos++] & 0xff : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) {
                    return 0;
                }
                if (!load()) {
                    return -1;
                }
                int n = Math.min(len, part.length - pos);
                System.arraycopy(part, pos, b, off, n);
                pos += n;
                return n;
            }
        };
    }

    /** Whether two streams hold the same bytes (both are read to the end or the first difference). */
    public static boolean sameBytes(InputStream a, InputStream b) throws IOException {
        byte[] x = new byte[1 << 16];
        byte[] y = new byte[1 << 16];
        while (true) {
            int n = fill(a, x);
            int m = fill(b, y);
            if (n != m) {
                return false;
            }
            for (int i = 0; i < n; i++) {
                if (x[i] != y[i]) {
                    return false;
                }
            }
            if (n < x.length) {
                return true;
            }
        }
    }

    private static int fill(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        int r;
        while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) {
            n += r;
        }
        return n;
    }

    private static void putLong(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) {
            b[off + i] = (byte) (v >>> (56 - 8 * i));
        }
    }
}
