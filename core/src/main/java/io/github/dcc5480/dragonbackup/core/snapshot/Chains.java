package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Rebuilding stored chunk and file versions from their diff chains. */
public final class Chains {
    private Chains() {
    }

    /** A full base version and the diffs (oldest first) that lead to a version. */
    public static final class Chain {
        public final byte[] baseBlob;
        /** The full base's row. */
        final BackupStore.Row base;
        public final List<Diff> diffs;
        /** Recorded hash of the version's uncompressed NBT, if it is a diff (else null). */
        public final byte[] contentHash;
        /** Stored versions read: the full base first, then each diff in order. */
        public final List<Integer> versions;
        /** The compression type the version is restored with: its diff's, or the full base's. */
        public final int compression;

        Chain(BackupStore.Row base, List<Diff> diffs, byte[] contentHash, List<Integer> versions, Integer compression) {
            this.base = base;
            this.baseBlob = base.data;
            this.diffs = diffs;
            this.contentHash = contentHash;
            this.versions = versions;
            this.compression = compression != null ? compression : baseBlob[4] & 0x7F;
        }

        /** "full v3 + diffs v5, v7": which stored versions a rebuild used (for error messages). */
        public String describe() {
            StringBuilder sb = new StringBuilder("full v").append(versions.get(0));
            for (int i = 1; i < versions.size(); i++) {
                sb.append(i == 1 ? (versions.size() > 2 ? " + diffs v" : " + diff v") : ", v").append(versions.get(i));
            }
            return sb.toString();
        }
    }

    /**
     * Where chains read their rows: the store, or (store editing) the store with some rows as
     * they were before they were stored again.
     */
    public interface Rows {
        BackupStore.Row chunk(String region, int x, int z, int version);

        BackupStore.Row file(String path, int version);
    }

    public static Rows rows(BackupStore store) {
        return new Rows() {
            @Override
            public BackupStore.Row chunk(String region, int x, int z, int version) {
                return store.getChunk(region, x, z, version);
            }

            @Override
            public BackupStore.Row file(String path, int version) {
                return store.getFile(path, version);
            }
        };
    }

    /** The chain for a chunk version, or null if it is broken. */
    public static Chain chunkChain(BackupStore store, String region, int x, int z, int version) throws IOException {
        return chunkChain(store, rows(store), region, x, z, version);
    }

    /** As above, reading rows from rows (the store answers which versions there are). */
    public static Chain chunkChain(BackupStore store, Rows rows, String region, int x, int z, int version) throws IOException {
        List<Diff> diffs = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        int current = version;
        byte[] contentHash = null;
        Integer compression = null;
        List<Integer> versions = new ArrayList<>();
        while (true) {
            if (!visited.add(current)) {
                return null;
            }
            BackupStore.Row row = rows.chunk(region, x, z, current);
            if (row == null) {
                return null;
            }
            versions.add(current);
            if (current == version && row.isDiff) {
                contentHash = row.contentHash;
                compression = row.compression;
            }
            if (!row.isDiff) {
                Collections.reverse(diffs);
                Collections.reverse(versions);
                return new Chain(row, diffs, contentHash, versions, compression);
            }
            Diff diff;
            try {
                diff = DiffCodec.deserialize(row.data);
            } catch (IOException | RuntimeException e) {
                throw new IOException("stored diff v" + current + " cannot be read (damaged): " + e.getMessage(), e);
            }
            diffs.add(diff);
            Integer prev = diff.baseVersion();
            if (prev == null) {
                prev = store.previousChunkVersion(region, x, z, current);
            }
            if (prev == null) {
                return null;
            }
            current = prev;
        }
    }

    /**
     * A chunk blob at a stored version, rebuilt through its diff chain; null if broken.
     * Its bytes, if it is stored whole, or its rebuilt NBT must match the hash recorded for
     * it, else an IOException is thrown: neither SQLite nor the region file checks them.
     */
    public static byte[] chunkBlob(BackupStore store, String region, int x, int z, int version) throws IOException {
        Chain chain = chunkChain(store, region, x, z, version);
        if (chain == null) {
            return null;
        }
        if (chain.diffs.isEmpty()) {
            checkWhole(chain.base, version);
            return chain.baseBlob;
        }
        byte[] raw;
        try {
            raw = ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            throw new IOException("cannot be rebuilt from " + chain.describe() + " (one of these stored versions is damaged): " + e, e);
        }
        if (chain.contentHash != null && !Arrays.equals(XXHash.xxh3Digest(raw), chain.contentHash)) {
            throw new IOException("rebuilt from " + chain.describe() + " does not match the hash recorded for v" + version
                    + " (one of these stored versions is damaged)");
        }
        int type = chain.compression;
        byte[] blob = Compression.compressChunk(raw, type);
        if (blob == null) {
            throw new IOException("Unsupported chunk compression type " + type);
        }
        return blob;
    }

    /** Throws if a chunk stored whole is not as it was stored (by the hash of its bytes; before store format 3, of its NBT). */
    private static void checkWhole(BackupStore.Row row, int version) throws IOException {
        boolean sound;
        if (row.blobHash != null) {
            sound = Arrays.equals(XXHash.xxh3Digest(row.data), row.blobHash);
        } else if (row.contentHash != null) {
            byte[] raw = Compression.decompressChunk(row.data);
            sound = raw != null && Arrays.equals(XXHash.xxh3Digest(raw), row.contentHash);
        } else {
            return;  // none recorded
        }
        if (!sound) {
            throw new IOException("does not match the hash recorded for v" + version + " (damaged in the store)");
        }
    }

    /**
     * Uncompressed NBT of a chunk version, rebuilt through its diff chain without
     * recompressing it; null if the chain is broken.
     */
    public static byte[] chunkRaw(BackupStore store, String region, int x, int z, int version) throws IOException {
        return chunkRaw(store, rows(store), region, x, z, version);
    }

    public static byte[] chunkRaw(BackupStore store, Rows rows, String region, int x, int z, int version) throws IOException {
        Chain chain = chunkChain(store, rows, region, x, z, version);
        if (chain == null) {
            return null;
        }
        return chain.diffs.isEmpty() ? Compression.decompressChunk(chain.baseBlob) : ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
    }

    /** The bytes of a file version stored whole; throws if they do not match their recorded hash. */
    static byte[] wholeFile(BackupStore.Row row, int version) throws IOException {
        if (row.contentHash != null && !Arrays.equals(XXHash.xxh3Digest(row.data), row.contentHash)) {
            throw new IOException("does not match the hash recorded for v" + version + " (damaged in the store)");
        }
        return row.data;
    }

    /** A file version, rebuilt through its diff chain; null if broken. */
    public static byte[] fileData(BackupStore store, String path, int version) throws IOException {
        return fileData(rows(store), path, version);
    }

    /** As above, reading rows from rows. */
    public static byte[] fileData(Rows rows, String path, int version) throws IOException {
        BackupStore.Row row = rows.file(path, version);
        if (row == null) {
            return null;
        }
        if (row.parts) {
            throw new IOException(path + " v" + version + " is stored in parts (a large file): read it with LargeFiles.open");
        }
        if (!row.isDiff) {
            return wholeFile(row, version);
        }
        // NBT diffs (Diff) and the bytes of append diffs (byte[]), newest first. An append
        // diff may be based on another file's version.
        List<Object> diffs = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String currentPath = path;
        int current = version;
        while (true) {
            if (!visited.add(currentPath + "\0" + current)) {
                return null;
            }
            BackupStore.Row r = current == version && currentPath.equals(path) ? row : rows.file(currentPath, current);
            if (r == null) {
                return null;
            }
            if (!r.isDiff) {
                if (r.parts) {
                    throw new IOException(path + " v" + version + " is a large file's: read it with LargeFiles.openVersion");
                }
                // Appended bytes are joined once per run of append diffs, into an array of
                // the run's exact size, not copied again for every step.
                byte[] data = r.data;
                for (int i = diffs.size() - 1; i >= 0; i--) {
                    Object step = diffs.get(i);
                    if (step instanceof byte[]) {
                        int end = i;
                        long size = data.length;
                        while (end >= 0 && diffs.get(end) instanceof byte[]) {
                            size += ((byte[]) diffs.get(end)).length;
                            end--;
                        }
                        if (size > Integer.MAX_VALUE - 8) {
                            throw new IOException(path + " v" + version + " is too large to read whole");
                        }
                        byte[] joined = Arrays.copyOf(data, (int) size);
                        int at = data.length;
                        for (int j = i; j > end; j--) {
                            byte[] appended = (byte[]) diffs.get(j);
                            System.arraycopy(appended, 0, joined, at, appended.length);
                            at += appended.length;
                        }
                        data = joined;
                        i = end + 1;
                    } else {
                        data = ChunkDiffs.applyFileDiff(data, (Diff) step);
                    }
                }
                if (row.contentHash != null && !Arrays.equals(XXHash.xxh3Digest(data), row.contentHash)) {
                    throw new IOException("rebuilt from full v" + current + " + " + diffs.size() + " diff(s) does not match the hash recorded for v"
                            + version + " (one of these stored versions is damaged)");
                }
                return data;
            }
            if (FileEncoding.isAppend(r.data)) {
                try {
                    diffs.add(FileEncoding.appended(r.data));
                    String basePath = FileEncoding.appendBasePath(r.data, currentPath);
                    current = FileEncoding.appendBase(r.data);
                    currentPath = basePath;
                } catch (IOException | RuntimeException e) {
                    throw new IOException("stored diff v" + current + " cannot be read (damaged): " + e.getMessage(), e);
                }
                continue;
            }
            Diff diff;
            try {
                diff = DiffCodec.deserialize(r.data);
            } catch (IOException | RuntimeException e) {
                throw new IOException("stored diff v" + current + " cannot be read (damaged): " + e.getMessage(), e);
            }
            diffs.add(diff);
            Integer prev = diff.baseVersion();
            if (prev == null) {
                return null;
            }
            current = prev;
        }
    }

    /** An append diff is not based on a version with a chain this long or longer. */
    public static final int MAX_FILE_CHAIN = 1024;

    /**
     * The number of stored versions a restore of a file version reads ({@link
     * #MAX_FILE_CHAIN} + 1 if more, or if the chain is broken).
     */
    public static int fileChainLength(BackupStore store, String path, int version) {
        for (int length = 1; length <= MAX_FILE_CHAIN; length++) {
            BackupStore.Row r;
            try {
                Boolean isDiff = store.isFileDiff(path, version);
                if (isDiff == null) {
                    break;
                }
                if (!isDiff) {
                    return length;
                }
                r = store.getFile(path, version);
            } catch (RuntimeException e) {
                break;
            }
            if (r == null) {
                break;
            }
            try {
                if (FileEncoding.isAppend(r.data)) {
                    path = FileEncoding.appendBasePath(r.data, path);
                    version = FileEncoding.appendBase(r.data);
                } else {
                    Integer prev = DiffCodec.deserialize(r.data).baseVersion();
                    if (prev == null) {
                        break;
                    }
                    version = prev;
                }
            } catch (IOException | RuntimeException e) {
                break;
            }
        }
        return MAX_FILE_CHAIN + 1;
    }

    /**
     * Base version for a new diff: the parent of diff number n (counted
     * from the last full version) is diff number n - lowbit(n), so restores apply
     * O(log n) diffs.
     */
    public static int jumpBase(List<BackupStore.VersionInfo> versionsUpToPrev, int prevVersion) {
        List<BackupStore.VersionInfo> chain = versionsUpToPrev;
        if (chain.isEmpty()) {
            return prevVersion;
        }
        int lastFull = -1;
        for (int i = chain.size() - 1; i >= 0; i--) {
            if (!chain.get(i).isDiff) {
                lastFull = i;
                break;
            }
        }
        if (lastFull < 0) {
            return prevVersion;
        }
        List<BackupStore.VersionInfo> segment = chain.subList(lastFull, chain.size());
        if (segment.get(segment.size() - 1).version != prevVersion) {
            return prevVersion;
        }
        int existingDiffs = segment.size() - 1;
        int newIndex = existingDiffs + 1;
        int parentIndex = newIndex - (newIndex & -newIndex);
        return segment.get(parentIndex).version;
    }
}
