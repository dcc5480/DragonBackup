package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.snapshot.Chains;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Deletes the stored versions no snapshot names (for remove and delete), after the
 * manifests stopped naming them.
 *
 * <p>A deleted version that a kept one is built on (a diff of it, an append diff of it, a
 * version with the same content, another file's append diff of it) is not stored whole in
 * that one's place: it becomes a placeholder, an empty diff of the nearest earlier kept
 * version of the same chunk or file (a few bytes, no data of its own), and each version
 * built on it is computed again against it (verified, as on backup). The version numbers
 * and diff tree stay as they were, so later backups keep their short chains. Only when
 * there is no earlier kept version (or its chain is already long) is the first version
 * built on it stored whole, and the others computed against that one; versions with the
 * same content name one of them, which holds the content.
 *
 * <p>Each chunk, and each file with the versions of other files built on it, is one
 * transaction: interrupted, nothing of it is half done. Which versions the snapshots name
 * is held compactly (a set of longs per region), and files are read one at a time.
 */
public final class Collector {
    public static final class Stats {
        public long fileVersionsDeleted;
        public long chunkVersionsDeleted;
        public long regionRowsDeleted;
        public long partsDeleted;
        /** Deleted versions kept as empty diffs because kept ones are built on them. */
        public long placeholders;
        /** Versions built on a deleted one, computed again (against its placeholder). */
        public long recomputed;
        public long storedWhole;
        /** Of those, the first version left of a chunk or file whose earlier versions all went. */
        public long storedWholeFirst;
        /** Placeholders that did not rebuild their base exactly (their dependents were stored whole or diffed otherwise). */
        public long placeholderFailed;
        /** Placeholders not made because the base's chain was already long. */
        public long chainTooLong;

        /** One line for people. */
        public String describe(boolean dryRun) {
            return (dryRun ? "Would delete " : "Deleted ") + fileVersionsDeleted + " file and " + chunkVersionsDeleted
                    + " chunk version(s) no snapshot names" + (partsDeleted > 0 ? ", " + partsDeleted + " large-file part(s)" : "")
                    + (placeholders > 0 ? "; " + placeholders + " kept as placeholders, " + recomputed + " version(s) built on them"
                    + (dryRun ? " to compute again" : " computed again") : "")
                    + (storedWhole > 0 ? ", " + storedWhole + " stored whole (" + storedWholeFirst
                    + " the first version left of a chunk or file)" : "") + ".";
        }
    }

    /** Longest chain (stored versions read) a placeholder may extend. */
    static final int MAX_CHUNK_CHAIN = 40;

    private final BackupStore store;
    private final int lastVersion;
    private final UnaryOperator<String> name;
    private final Predicate<String> scope;
    private final ChunkDiffs.VerifyStats verify = new ChunkDiffs.VerifyStats();
    private final Map<String, Set<Integer>> namedFiles = new HashMap<>();
    private final Map<String, LongSet> namedChunks = new HashMap<>();
    private final Map<String, Set<Integer>> namedTimestamps = new HashMap<>();
    private final Map<String, Set<Integer>> namedVolatile = new HashMap<>();
    private final Set<String> placeholderFiles = new HashSet<>();
    private final Set<ByteBuffer> partsOfDeleted = new HashSet<>();
    private final Stats stats = new Stats();

    /**
     * @param lastVersion the last snapshot's version before the edit: newer rows are a
     *                    backup's and stay
     * @param legacyKeys  the store has manifests from before keys_exact: names compare with
     *                    '/' for '\' (keeping a version too many is safe, deleting one is not)
     * @param scope       which stored files and region files may lose versions (keys as stored)
     */
    Collector(BackupStore store, int lastVersion, boolean legacyKeys, Predicate<String> scope) {
        this.store = store;
        this.lastVersion = lastVersion;
        this.name = legacyKeys ? k -> k.replace('\\', '/') : k -> k;
        this.scope = scope;
    }

    /** Records what a snapshot that stays names (its payload as it will be). */
    @SuppressWarnings("unchecked")
    void name(Map<String, Object> regions, Map<String, Object> files, Predicate<String> keys) {
        for (Map.Entry<String, Object> e : files.entrySet()) {
            Integer version = keys.test(e.getKey()) ? Manifests.parseFileRef(e.getValue()).version : null;
            if (version != null) {
                namedFiles.computeIfAbsent(name.apply(e.getKey()), k -> new HashSet<>()).add(version);
            }
        }
        for (Map.Entry<String, Object> r : regions.entrySet()) {
            if (!(r.getValue() instanceof Map) || !keys.test(r.getKey())) {
                continue;
            }
            String region = name.apply(r.getKey());
            for (Map.Entry<String, Object> c : ((Map<String, Object>) r.getValue()).entrySet()) {
                String k = c.getKey();
                if (k.equals(Manifests.TIMESTAMPS_KEY)) {
                    if (c.getValue() instanceof Long) {
                        namedTimestamps.computeIfAbsent(region, x -> new HashSet<>()).add((int) (long) (Long) c.getValue());
                    }
                } else if (k.equals(Manifests.VOLATILE_KEY)) {
                    if (c.getValue() instanceof Map) {
                        for (Object v : ((Map<String, Object>) c.getValue()).values()) {
                            if (v instanceof Long) {
                                namedVolatile.computeIfAbsent(region, x -> new HashSet<>()).add((int) (long) (Long) v);
                            }
                        }
                    }
                } else if (!k.startsWith("_")) {
                    Integer version = Manifests.parseChunkRef(c.getValue()).version;
                    int comma = k.indexOf(',');
                    if (version != null && comma > 0) {
                        int key = BackupStore.chunkKey(Integer.parseInt(k.substring(0, comma).trim()), Integer.parseInt(k.substring(comma + 1).trim()));
                        namedChunks.computeIfAbsent(region, x -> new LongSet()).add(((long) key << 32) | version);
                    }
                }
            }
        }
    }

    /** Counts what run would delete, store again and leave as placeholders, changing nothing. */
    Stats plan() throws IOException {
        return go(true);
    }

    Stats run() throws IOException {
        return go(false);
    }

    private Stats go(boolean dryRun) throws IOException {
        Map<String, List<Object[]>> crossByTarget = new HashMap<>();
        for (Object[] ref : store.crossFileReferences()) {
            crossByTarget.computeIfAbsent(ref[2] + "\0" + ref[3], k -> new ArrayList<>()).add(ref);
        }
        for (String path : store.filePathList()) {
            if (scope.test(path)) {
                collectFile(path, crossByTarget, dryRun);
            }
        }
        List<String> regions = new ArrayList<>();
        for (String region : store.regionPathList()) {
            if (scope.test(region)) {
                regions.add(region);
                collectRegion(region, dryRun);
            }
        }
        if (!dryRun) {
            if (!partsOfDeleted.isEmpty()) {
                partsOfDeleted.removeAll(store.partKeysInUse());
                for (ByteBuffer key : partsOfDeleted) {
                    store.deletePart(key.array());
                    stats.partsDeleted++;
                }
            }
            for (String region : regions) {
                store.deleteRegionIfUnused(region);
            }
            store.flush();
        }
        return stats;
    }

    // ------------------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------------------

    private boolean deadFile(String path, int version) {
        return version <= lastVersion && scope.test(path) && !placeholderFiles.contains(path + "\0" + version)
                && !namedFiles.getOrDefault(name.apply(path), Collections.emptySet()).contains(version);
    }

    private void collectFile(String path, Map<String, List<Object[]>> crossByTarget, boolean dryRun) throws IOException {
        List<int[]> rows = store.fileRows(path);
        TreeSet<Integer> dead = new TreeSet<>();
        for (int[] r : rows) {
            if (deadFile(path, r[0])) {
                dead.add(r[0]);
            }
        }
        if (dead.isEmpty()) {
            return;
        }
        // Kept versions built on a dead one: diffs of this file, then other rows naming it.
        Map<Integer, List<Object[]>> deps = new TreeMap<>();
        for (int[] r : rows) {
            if (r[1] == 1 && !dead.contains(r[0])) {
                String[] base = fileDiffBase(path, r[0]);
                if (base != null && base[0].equals(path) && dead.contains(Integer.parseInt(base[1]))) {
                    deps.computeIfAbsent(Integer.parseInt(base[1]), k -> new ArrayList<>()).add(new Object[]{path, r[0]});
                }
            }
        }
        for (int d : dead) {
            for (Object[] ref : crossByTarget.getOrDefault(path + "\0" + d, Collections.emptyList())) {
                if (!deadFile((String) ref[0], (Integer) ref[1])) {
                    deps.computeIfAbsent(d, k -> new ArrayList<>()).add(new Object[]{ref[0], ref[1]});
                }
            }
        }
        if (dryRun) {
            for (int d : dead) {
                List<Object[]> list = deps.get(d);
                boolean kept = false;
                for (int[] r : rows) {
                    kept |= r[0] < d && !dead.contains(r[0]);
                }
                if (list == null) {
                    stats.fileVersionsDeleted++;
                } else if (kept) {
                    stats.placeholders++;
                    stats.recomputed += list.size();
                } else {
                    stats.fileVersionsDeleted++;
                    stats.storedWhole++;
                    stats.storedWholeFirst++;
                    stats.recomputed += list.size() - 1;
                }
            }
            return;
        }
        store.holdCommits(true);
        try {
            // Their contents, before anything changes (a large one is stored whole at once,
            // streaming its old chain).
            Map<String, byte[]> contents = new HashMap<>();
            Set<String> done = new HashSet<>();
            for (List<Object[]> list : deps.values()) {
                for (Object[] dep : list) {
                    String p = (String) dep[0];
                    int v = (Integer) dep[1];
                    if (LargeFiles.isLargeVersion(store, p, v, store.getFile(p, v))) {
                        storeLargeWhole(p, v);
                        stats.storedWhole++;
                        done.add(p + "\0" + v);
                    } else {
                        byte[] data = Chains.fileData(store, p, v);
                        if (data == null) {
                            throw new IOException("Cannot rebuild " + p + " v" + v);
                        }
                        contents.put(p + "\0" + v, data);
                    }
                }
            }
            for (Map.Entry<Integer, List<Object[]>> e : deps.entrySet()) {
                int d = e.getKey();
                List<Object[]> list = new ArrayList<>(e.getValue());
                list.removeIf(dep -> done.contains(dep[0] + "\0" + dep[1]));
                list.sort((a, b) -> Integer.compare((Integer) a[1], (Integer) b[1]));
                List<Object[]> sameAs = new ArrayList<>();
                List<Object[]> others = new ArrayList<>();
                for (Object[] dep : list) {
                    Object[] raw = store.rawFileRow((String) dep[0], (Integer) dep[1]);
                    (raw != null && !(Boolean) raw[2] && (Integer) raw[1] == FileEncoding.SAME_AS ? sameAs : others).add(dep);
                }
                // Versions with the same content: one holds it, the others name that one.
                for (int i = 0; i < sameAs.size(); i++) {
                    Object[] dep = sameAs.get(i);
                    if (i == 0) {
                        byte[] data = contents.get(dep[0] + "\0" + dep[1]);
                        FileEncoding.Encoded encoded = FileEncoding.encodeFull(data);
                        store.putFile((String) dep[0], (Integer) dep[1], encoded.data, false, XXHash.xxh3Digest(data), false,
                                encoded.encoding, (long) data.length);
                        stats.storedWhole++;
                    } else {
                        store.setRawFileData((String) dep[0], (Integer) dep[1],
                                FileEncoding.encodeSameAs((String) sameAs.get(0)[0], (Integer) sameAs.get(0)[1]));
                        stats.recomputed++;
                    }
                }
                if (others.isEmpty()) {
                    continue;
                }
                // The placeholder: an empty append diff of the nearest earlier kept version.
                Integer keep = null;
                for (int[] r : rows) {
                    if (r[0] < d && !dead.contains(r[0])) {
                        keep = r[0];
                    }
                }
                byte[] baseData = null;
                String basePath = null;
                int baseVersion = -1;
                if (keep != null && Chains.fileChainLength(store, path, keep) < Chains.MAX_FILE_CHAIN
                        && !LargeFiles.isLargeVersion(store, path, keep, store.getFile(path, keep))) {
                    byte[] keepData = Chains.fileData(store, path, keep);
                    store.putFile(path, d, FileEncoding.encodeAppend(keep, new byte[0], 0), true, XXHash.xxh3Digest(keepData), false,
                            FileEncoding.RAW, (long) keepData.length);
                    if (Arrays.equals(Chains.fileData(store, path, d), keepData)) {
                        placeholderFiles.add(path + "\0" + d);
                        stats.placeholders++;
                        baseData = keepData;
                        basePath = path;
                        baseVersion = d;
                    } else {
                        stats.placeholderFailed++;
                    }
                }
                for (Object[] dep : others) {
                    String p = (String) dep[0];
                    int v = (Integer) dep[1];
                    byte[] data = contents.get(p + "\0" + v);
                    byte[] encoded = baseData == null ? null : reencode(p, v, data, basePath, baseVersion, baseData);
                    if (encoded != null) {
                        store.putFile(p, v, encoded, true, XXHash.xxh3Digest(data), false, FileEncoding.RAW, (long) data.length);
                        stats.recomputed++;
                    } else {
                        FileEncoding.Encoded full = FileEncoding.encodeFull(data);
                        store.putFile(p, v, full.data, false, XXHash.xxh3Digest(data), false, full.encoding, (long) data.length);
                        stats.storedWhole++;
                        if (baseData == null) {
                            // No placeholder: the others are computed against this one.
                            baseData = data;
                            basePath = p;
                            baseVersion = v;
                            if (keep == null) {
                                stats.storedWholeFirst++;
                            }
                        }
                    }
                }
            }
            for (int d : dead) {
                if (!placeholderFiles.contains(path + "\0" + d)) {
                    byte[] keys = store.partKeysOf(path, d);
                    for (int i = 0; keys != null && i + LargeFiles.KEY_SIZE <= keys.length; i += LargeFiles.KEY_SIZE) {
                        partsOfDeleted.add(ByteBuffer.wrap(Arrays.copyOfRange(keys, i, i + LargeFiles.KEY_SIZE)));
                    }
                    store.deleteFile(path, d);
                    stats.fileVersionsDeleted++;
                }
            }
        } finally {
            store.holdCommits(false);
        }
    }

    /**
     * A version (path, version, its data) encoded against base version baseVersion of
     * basePath (whose data is baseData), as it was encoded against its old base: an append
     * diff (of the same file or another), or an NBT diff; null if none fits.
     */
    private byte[] reencode(String path, int version, byte[] data, String basePath, int baseVersion, byte[] baseData) throws IOException {
        boolean prefix = data.length >= baseData.length && startsWith(data, baseData);
        if (!path.equals(basePath)) {
            return prefix ? FileEncoding.encodeAppendOther(basePath, baseVersion, data, baseData.length) : null;
        }
        BackupStore.Row row = store.getFile(path, version);
        if (row != null && row.isDiff && !FileEncoding.isAppend(row.data)) {
            Diff diff = ChunkDiffs.computeFileDiff(baseData, data, ":" + baseVersion, verify);
            return diff != null ? diff.serialized : null;
        }
        return prefix ? FileEncoding.encodeAppend(baseVersion, data, baseData.length) : null;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** {base path, base version} of a file diff, or null. */
    private String[] fileDiffBase(String path, int version) throws IOException {
        BackupStore.Row row = store.getFile(path, version);
        if (row == null || !row.isDiff) {
            return null;
        }
        if (FileEncoding.isAppend(row.data)) {
            return new String[]{FileEncoding.appendBasePath(row.data, path), String.valueOf(FileEncoding.appendBase(row.data))};
        }
        Integer base = DiffCodec.deserialize(row.data).baseVersion();
        return base == null ? null : new String[]{path, String.valueOf(base)};
    }

    /** Stores a large file's version whole, in parts, under the same key. */
    private void storeLargeWhole(String path, int version) throws IOException {
        LargeFiles.PartWriter parts = new LargeFiles.PartWriter(store);
        byte[] keys;
        try (InputStream in = LargeFiles.openVersion(store, path, version, true)) {
            keys = LargeFiles.read(in, parts);
        }
        store.putFile(path, version, keys, false, LargeFiles.contentHash(keys), true, FileEncoding.RAW, parts.size);
    }

    // ------------------------------------------------------------------------------
    // Chunks
    // ------------------------------------------------------------------------------

    private void collectRegion(String region, boolean dryRun) throws IOException {
        LongSet named = namedChunks.get(name.apply(region));
        for (Map.Entry<Integer, List<BackupStore.VersionInfo>> e : store.regionIndex(region).entrySet()) {
            collectChunk(region, e.getKey(), e.getValue(), named, dryRun);
        }
        for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
            Set<Integer> kept = (table.equals("chunk_volatile") ? namedVolatile : namedTimestamps)
                    .getOrDefault(name.apply(region), Collections.emptySet());
            for (int version : store.regionRowVersions(region, table)) {
                if (version <= lastVersion && !kept.contains(version)) {
                    if (!dryRun) {
                        store.deleteRegionRow(region, table, version);
                    }
                    stats.regionRowsDeleted++;
                }
            }
        }
    }

    private void collectChunk(String region, int key, List<BackupStore.VersionInfo> versions, LongSet named, boolean dryRun)
            throws IOException {
        int x = key >> 5;
        int z = key & 31;
        TreeSet<Integer> dead = new TreeSet<>();
        for (BackupStore.VersionInfo info : versions) {
            if (info.version <= lastVersion && (named == null || !named.contains(((long) key << 32) | info.version))) {
                dead.add(info.version);
            }
        }
        if (dead.isEmpty()) {
            return;
        }
        Map<Integer, List<Integer>> deps = new TreeMap<>();
        for (BackupStore.VersionInfo info : versions) {
            if (info.isDiff && !dead.contains(info.version)) {
                int base = diffBase(store.getChunk(region, x, z, info.version).data, versions, info.version);
                if (dead.contains(base)) {
                    deps.computeIfAbsent(base, k -> new ArrayList<>()).add(info.version);
                }
            }
        }
        if (dryRun) {
            for (int d : dead) {
                List<Integer> list = deps.get(d);
                if (list == null) {
                    stats.chunkVersionsDeleted++;
                } else if (keptBefore(versions, dead, d) != null) {
                    stats.placeholders++;
                    stats.recomputed += list.size();
                } else {
                    stats.chunkVersionsDeleted++;
                    stats.storedWhole++;
                    stats.storedWholeFirst++;
                    stats.recomputed += list.size() - 1;
                }
            }
            return;
        }
        store.holdCommits(true);
        try {
            Map<Integer, byte[]> raws = new HashMap<>();
            Map<Integer, Integer> types = new HashMap<>();
            for (List<Integer> list : deps.values()) {
                for (int v : list) {
                    Chains.Chain chain = Chains.chunkChain(store, region, x, z, v);
                    byte[] raw = Chains.chunkRaw(store, region, x, z, v);
                    if (chain == null || raw == null) {
                        throw new IOException("Cannot rebuild chunk " + region + ":" + x + "," + z + " v" + v);
                    }
                    raws.put(v, raw);
                    types.put(v, chain.compression);
                }
            }
            Set<Integer> placeholders = new HashSet<>();
            for (Map.Entry<Integer, List<Integer>> e : deps.entrySet()) {
                int d = e.getKey();
                Integer keep = keptBefore(versions, dead, d);
                Integer base = null;
                boolean first = keep == null;
                if (keep != null) {
                    Chains.Chain keepChain = Chains.chunkChain(store, region, x, z, keep);
                    if (keepChain != null && keepChain.versions.size() >= MAX_CHUNK_CHAIN) {
                        stats.chainTooLong++;
                    }
                    if (keepChain != null && keepChain.versions.size() < MAX_CHUNK_CHAIN) {
                        byte[] keepRaw = Chains.chunkRaw(store, region, x, z, keep);
                        store.putChunk(region, x, z, d, DiffCodec.serialize(new Diff(":" + keep, new ArrayList<>())), true,
                                XXHash.xxh3Digest(keepRaw), null, keepChain.compression);
                        if (Arrays.equals(Chains.chunkRaw(store, region, x, z, d), keepRaw)) {
                            placeholders.add(d);
                            stats.placeholders++;
                            base = d;
                        } else {
                            stats.placeholderFailed++;
                        }
                    }
                }
                List<Integer> list = new ArrayList<>(e.getValue());
                Collections.sort(list);
                for (int v : list) {
                    byte[] raw = raws.get(v);
                    int type = types.get(v);
                    byte[] blob = Compression.compressChunk(raw, type);
                    if (blob == null) {
                        throw new IOException("Chunk " + region + ":" + x + "," + z + " uses an unsupported compression type");
                    }
                    Diff diff = null;
                    if (base != null) {
                        Chains.Chain chain = Chains.chunkChain(store, region, x, z, base);
                        if (chain != null) {
                            diff = ChunkDiffs.computeChunkDiff(ChunkDiffs.replay(chain.baseBlob, chain.diffs), chain.baseBlob, blob, raw,
                                    ":" + base, verify);
                        }
                    }
                    if (diff != null) {
                        store.putChunk(region, x, z, v, diff.serialized, true, XXHash.xxh3Digest(raw), null, type);
                        stats.recomputed++;
                    } else {
                        store.putChunk(region, x, z, v, blob, false, null, XXHash.xxh3Digest(blob));
                        stats.storedWhole++;
                        if (base == null) {
                            base = v;  // no placeholder: the others are computed against this one
                            if (first) {
                                stats.storedWholeFirst++;
                            }
                        }
                    }
                }
            }
            for (int d : dead) {
                if (!placeholders.contains(d)) {
                    store.deleteChunk(region, x, z, d);
                    stats.chunkVersionsDeleted++;
                }
            }
        } finally {
            store.holdCommits(false);
        }
    }

    /** The nearest version before d that stays, or null. */
    private static Integer keptBefore(List<BackupStore.VersionInfo> versions, Set<Integer> dead, int d) {
        Integer keep = null;
        for (BackupStore.VersionInfo info : versions) {
            if (info.version < d && !dead.contains(info.version)) {
                keep = info.version;
            }
        }
        return keep;
    }

    /** A chunk diff's base version: the one it names, or (the oldest diffs) the version before it. */
    private static int diffBase(byte[] diffData, List<BackupStore.VersionInfo> versions, int version) throws IOException {
        Integer b = DiffCodec.deserialize(diffData).baseVersion();
        if (b == null) {
            for (BackupStore.VersionInfo info : versions) {
                if (info.version < version) {
                    b = info.version;
                }
            }
        }
        if (b == null) {
            throw new IOException("A stored diff names no base");
        }
        return b;
    }
}
