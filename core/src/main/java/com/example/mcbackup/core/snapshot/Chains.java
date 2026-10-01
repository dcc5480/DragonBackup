package com.example.mcbackup.core.snapshot;

import com.example.mcbackup.core.diff.ChunkDiffs;
import com.example.mcbackup.core.diff.Diff;
import com.example.mcbackup.core.diff.DiffCodec;
import com.example.mcbackup.core.hash.XXHash;
import com.example.mcbackup.core.io.Compression;
import com.example.mcbackup.core.store.BackupStore;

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
        public final List<Diff> diffs;
        /** Recorded hash of the version's uncompressed NBT, if it is a diff (else null). */
        public final byte[] contentHash;

        Chain(byte[] baseBlob, List<Diff> diffs, byte[] contentHash) {
            this.baseBlob = baseBlob;
            this.diffs = diffs;
            this.contentHash = contentHash;
        }
    }

    /** The chain for a chunk version, or null if it is broken. */
    public static Chain chunkChain(BackupStore store, String region, int x, int z, int version) throws IOException {
        List<Diff> diffs = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        int current = version;
        byte[] contentHash = null;
        while (true) {
            if (!visited.add(current)) {
                return null;
            }
            BackupStore.Row row = store.getChunk(region, x, z, current);
            if (row == null) {
                return null;
            }
            if (current == version && row.isDiff) {
                contentHash = row.contentHash;
            }
            if (!row.isDiff) {
                Collections.reverse(diffs);
                return new Chain(row.data, diffs, contentHash);
            }
            Diff diff = DiffCodec.deserialize(row.data, store.diffDictionaries());
            diffs.add(diff);
            Integer prev = diff.baseVersion();
            if (prev == null) {
                prev = previousChunkVersion(store, region, x, z, current);
            }
            if (prev == null) {
                return null;
            }
            current = prev;
        }
    }

    private static Integer previousChunkVersion(BackupStore store, String region, int x, int z, int version) {
        Integer best = null;
        for (BackupStore.VersionInfo info : store.regionIndex(region).getOrDefault(BackupStore.chunkKey(x, z), Collections.emptyList())) {
            if (info.version < version && (best == null || info.version > best)) {
                best = info.version;
            }
        }
        return best;
    }

    /**
     * A chunk blob at a stored version, rebuilt through its diff chain; null if broken.
     * A rebuilt diff must match its recorded content hash (stored diffs may carry no
     * checksum of their own), else an IOException is thrown.
     */
    public static byte[] chunkBlob(BackupStore store, String region, int x, int z, int version) throws IOException {
        Chain chain = chunkChain(store, region, x, z, version);
        if (chain == null) {
            return null;
        }
        if (chain.diffs.isEmpty()) {
            return chain.baseBlob;
        }
        byte[] raw = ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
        if (chain.contentHash != null && !Arrays.equals(XXHash.xxh3Digest(raw), chain.contentHash)) {
            throw new IOException("Chunk " + region + ":" + x + "," + z + " v" + version + " does not match its recorded hash");
        }
        int type = chain.baseBlob[4] & 0xFF;
        byte[] blob = Compression.compressChunk(raw, type);
        if (blob == null) {
            throw new IOException("Unsupported chunk compression type " + type);
        }
        return blob;
    }

    /**
     * Uncompressed NBT of a chunk version, rebuilt through its diff chain without
     * recompressing it; null if the chain is broken.
     */
    public static byte[] chunkRaw(BackupStore store, String region, int x, int z, int version) throws IOException {
        Chain chain = chunkChain(store, region, x, z, version);
        if (chain == null) {
            return null;
        }
        return chain.diffs.isEmpty() ? Compression.decompressChunk(chain.baseBlob) : ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
    }

    /** A file version, rebuilt through its diff chain; null if broken. */
    public static byte[] fileData(BackupStore store, String path, int version) throws IOException {
        BackupStore.Row row = store.getFile(path, version);
        if (row == null) {
            return null;
        }
        if (!row.isDiff) {
            return row.data;
        }
        List<Diff> diffs = new ArrayList<>();
        Set<Integer> visited = new HashSet<>();
        int current = version;
        while (true) {
            if (!visited.add(current)) {
                return null;
            }
            BackupStore.Row r = current == version ? row : store.getFile(path, current);
            if (r == null) {
                return null;
            }
            if (!r.isDiff) {
                byte[] data = r.data;
                for (int i = diffs.size() - 1; i >= 0; i--) {
                    data = ChunkDiffs.applyFileDiff(data, diffs.get(i));
                }
                if (row.contentHash != null && !Arrays.equals(XXHash.xxh3Digest(data), row.contentHash)) {
                    throw new IOException("File " + path + " v" + version + " does not match its recorded hash");
                }
                return data;
            }
            Diff diff = DiffCodec.deserialize(r.data, store.diffDictionaries());
            diffs.add(diff);
            Integer prev = diff.baseVersion();
            if (prev == null) {
                return null;
            }
            current = prev;
        }
    }

    /**
     * Base version for a new diff in "jump" mode: the parent of diff number n (counted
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
