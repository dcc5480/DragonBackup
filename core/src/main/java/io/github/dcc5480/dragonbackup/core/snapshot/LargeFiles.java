package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Files of {@link #THRESHOLD} bytes or more (store format 6) are never held in memory
 * whole: they are read and stored as parts of {@link #PART_SIZE} bytes (the last one
 * shorter) in the store's file_parts table, each under a 16-byte key (its XXH3-64 then its
 * XXH64, big-endian), so a part that is already stored is not stored again. The file's row
 * holds the parts' keys in order, and its content hash is the XXH3-64 of those keys. NBT
 * diffs are not made for them.
 *
 * <p>From store format 8, parts are kept compressed unless the file's first bytes show an
 * already compressed format, until a part does not compress by 10% ({@link PartWriter}). A
 * large file that only grew since its previous version, itself a large file's, by at most
 * {@link #PART_SIZE} bytes (a log) is stored as an append diff instead (FileEncoding); its
 * content hash is still that of its parts' keys. The base's recorded hash is checked against
 * the keys of the file's first base-size bytes ({@link #scan}), so the base is not read.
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
        firstByte(file);
        try (InputStream in = Files.newInputStream(file)) {
            return read(in, consumer);
        }
    }

    /**
     * Reads a file's first byte, again while that times out (FileOps.readWithRetries): an
     * online-only file is downloaded then, before what is read from it goes anywhere.
     */
    private static void firstByte(Path file) throws IOException {
        io.github.dcc5480.dragonbackup.core.util.FileOps.readWithRetries(() -> {
            try (InputStream in = Files.newInputStream(file)) {
                return in.read();
            }
        });
    }

    /** Reads a stream part by part (to consumer, if given) and returns the parts' keys. */
    public static byte[] read(InputStream in, PartConsumer consumer) throws IOException {
        ByteArrayOutputStream keys = new ByteArrayOutputStream();
        byte[] buf = new byte[PART_SIZE];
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
        return keys.toByteArray();
    }

    /**
     * Stores a large file's parts, given in order, unless already stored: compressed unless
     * its first part shows an already compressed format, until a part does not compress.
     */
    public static final class PartWriter implements PartConsumer {
        private final BackupStore store;
        private Boolean compress;
        /** Bytes given so far. */
        public long size;

        public PartWriter(BackupStore store) {
            this.store = store;
        }

        @Override
        public void accept(byte[] key, byte[] data, int length) {
            if (compress == null) {
                compress = !FileEncoding.alreadyCompressed(data);
            }
            if (Boolean.FALSE.equals(store.putPart(key, data, length, compress))) {
                compress = false;
            }
            size += length;
        }
    }

    /**
     * Stores what is written to it as a large file's parts, cut as LargeFiles.read cuts a
     * file (or only hashes them, given no store); after close, keys() gives the parts' keys
     * and size() the length.
     */
    public static final class PartOutputStream extends java.io.OutputStream {
        private final PartWriter parts;
        private final byte[] part = new byte[PART_SIZE];
        private int filled;
        private final ByteArrayOutputStream keys = new ByteArrayOutputStream();
        private boolean closed;
        private long size;

        public PartOutputStream(BackupStore store) {
            this.parts = store == null ? null : new PartWriter(store);
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int n = Math.min(len, part.length - filled);
                System.arraycopy(b, off, part, filled, n);
                filled += n;
                off += n;
                len -= n;
                if (filled == part.length) {
                    emit();
                }
            }
        }

        private void emit() throws IOException {
            byte[] key = partKey(part, filled);
            keys.write(key, 0, key.length);
            if (parts != null) {
                parts.accept(key, part, filled);
            }
            size += filled;
            filled = 0;
        }

        @Override
        public void close() throws IOException {
            if (!closed && filled > 0) {
                emit();
            }
            closed = true;
        }

        public byte[] keys() {
            return keys.toByteArray();
        }

        public long size() {
            return size;
        }
    }

    /** A large file read for a backup: its parts' keys, and for a possible append diff the
     * content hash of its first base-size bytes and the bytes after them. */
    public static final class Scan {
        public byte[] keys;
        /** Null unless an append diff is possible. */
        public byte[] prefixHash;
        public byte[] appended;
    }

    /**
     * Reads a large file part by part. With baseSize, an append diff against a version of
     * that length is possible (the file is at most {@link #PART_SIZE} bytes longer): the
     * content hash of its first baseSize bytes and the bytes after them are kept. A file in
     * an already compressed format gets no append diff.
     */
    public static Scan scan(Path file, Long baseSize) throws IOException {
        Scan scan = new Scan();
        ByteArrayOutputStream keys = new ByteArrayOutputStream();
        ByteArrayOutputStream appended = null;
        long holdFrom = baseSize == null ? -1 : baseSize / PART_SIZE;
        byte[] buf = new byte[PART_SIZE];
        firstByte(file);
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            long index = 0;
            while ((n = fill(in, buf)) > 0) {
                byte[] key = partKey(buf, n);
                if (index == 0 && FileEncoding.alreadyCompressed(buf)) {
                    holdFrom = -1;
                }
                if (holdFrom >= 0 && index == holdFrom) {
                    int cut = (int) (baseSize - index * PART_SIZE);
                    ByteArrayOutputStream prefix = new ByteArrayOutputStream();
                    prefix.write(keys.toByteArray());
                    if (cut > 0) {
                        prefix.write(partKey(buf, cut));
                    }
                    scan.prefixHash = contentHash(prefix.toByteArray());
                    appended = new ByteArrayOutputStream();
                    appended.write(buf, cut, n - cut);
                } else if (holdFrom >= 0 && index > holdFrom) {
                    appended.write(buf, 0, n);
                }
                keys.write(key, 0, key.length);
                index++;
                if (n < buf.length) {
                    break;
                }
            }
        }
        scan.keys = keys.toByteArray();
        scan.appended = appended == null ? null : appended.toByteArray();
        return scan;
    }

    /** The parts' keys of bytes given piece by piece ({@link #contentHash} of them is a large
     * file's recorded hash), holding at most one part. */
    public static final class PartHasher {
        private final ByteArrayOutputStream keys = new ByteArrayOutputStream();
        private byte[] part;
        private int length;

        public void update(byte[] b, int off, int len) {
            if (part == null) {
                part = new byte[PART_SIZE];
            }
            while (len > 0) {
                int take = Math.min(len, PART_SIZE - length);
                System.arraycopy(b, off, part, length, take);
                length += take;
                off += take;
                len -= take;
                if (length == PART_SIZE) {
                    flush();
                }
            }
        }

        private void flush() {
            byte[] key = partKey(part, length);
            keys.write(key, 0, key.length);
            length = 0;
        }

        public byte[] finish() {
            if (length > 0) {
                flush();
            }
            return keys.toByteArray();
        }
    }

    /** Whether a stored file version is a large file's: stored in parts, or an append diff of
     * such a version (read it with {@link #openVersion}). */
    public static boolean isLargeVersion(BackupStore reader, String key, int version, BackupStore.Row row) {
        if (row != null && row.parts) {
            return true;
        }
        Long size = reader.getFileSize(key, version);
        return size != null && isLarge(size);
    }

    /**
     * A large file's version (see {@link #isLargeVersion}), read piece by piece: the parts of
     * the version its append diffs are based on, then the bytes each added. At its end it
     * throws an IOException if the bytes do not match the recorded hash (unless expected is
     * null); {@link VersionStream#keys} then gives the parts' keys of what was read.
     */
    public static VersionStream openVersion(BackupStore reader, String key, int version, boolean check) throws IOException {
        List<byte[]> diffs = new ArrayList<>();  // newest first, as stored
        Set<Integer> visited = new HashSet<>();
        int current = version;
        BackupStore.Row row;
        while (true) {
            if (!visited.add(current) || (row = reader.getFile(key, current)) == null) {
                throw new IOException(key + " v" + version + ": missing from the store or its diff chain is broken");
            }
            if (!row.isDiff) {
                break;
            }
            if (!FileEncoding.isAppend(row.data) || !FileEncoding.appendBasePath(row.data, key).equals(key)) {
                throw new IOException(key + " v" + version + ": its diff chain is broken");
            }
            diffs.add(row.data);
            current = FileEncoding.appendBase(row.data);
        }
        if (!row.parts) {
            throw new IOException(key + " v" + version + ": its diff chain is broken");
        }
        InputStream first = row.jar ? reader.jarReader().open(row.data, reader.getFileSize(key, current)) : open(reader, key, row.data);
        return new VersionStream(first, diffs, check ? reader.getFileHash(key, version) : null, key + " v" + version);
    }

    /** See {@link #openVersion}. */
    public static final class VersionStream extends InputStream {
        private InputStream current;
        private final List<byte[]> diffs;
        private int next;
        private final byte[] expected;
        private final String name;
        private final PartHasher hasher = new PartHasher();
        private byte[] keys;

        VersionStream(InputStream parts, List<byte[]> diffs, byte[] expected, String name) {
            this.current = parts;
            this.diffs = diffs;
            this.next = diffs.size() - 1;
            this.expected = expected;
            this.name = name;
        }

        /** The parts' keys of the bytes read, once the stream is read to its end. */
        public byte[] keys() {
            return keys;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (current != null) {
                int n = current.read(b, off, len);
                if (n > 0) {
                    hasher.update(b, off, n);
                    return n;
                }
                current.close();
                if (next < 0) {
                    current = null;
                    keys = hasher.finish();
                    if (expected != null && !Arrays.equals(contentHash(keys), expected)) {
                        throw new IOException(name + ": rebuilt bytes do not match the recorded hash (damaged)");
                    }
                } else {
                    byte[] diff = diffs.get(next--);
                    try {
                        current = new java.io.ByteArrayInputStream(FileEncoding.appended(diff));
                    } catch (IOException | RuntimeException e) {
                        throw new IOException(name + ": a stored diff cannot be read (damaged): " + e.getMessage(), e);
                    }
                }
            }
            return -1;
        }

        @Override
        public void close() throws IOException {
            if (current != null) {
                current.close();
                current = null;
            }
        }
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
                    byte[] data;
                    try {
                        data = reader.getPart(k);
                    } catch (RuntimeException e) {
                        throw new IOException(key + ": part " + next + " cannot be read (damaged): " + e.getMessage(), e);
                    }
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
