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
import io.github.dcc5480.dragonbackup.core.store.JarGroups;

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

/**
 * Deletes the stored versions no snapshot names (for remove and delete), after the
 * manifests stopped naming them.
 *
 * <p>A deleted version that a kept one is built on (a diff of it, an append diff of it, a
 * version with the same content, another file's append diff of it) is not stored whole in
 * that one's place: it becomes a placeholder, an empty diff of its nearest kept ancestor
 * in the chunk's or file's diff tree (a few bytes, no data of its own), and each version
 * built on it is computed again against it (verified, as on backup). The placeholder keeps
 * the deleted version's place in the tree, and is no deeper in it, so the chains of what
 * is built on it, and of later backups' versions, stay as short. Where there is no kept
 * ancestor, the deleted full version the chain starts at keeps its place holding the first
 * version built on it, which becomes an empty diff of it. Only when that fails (a broken
 * chain, or one that does not rebuild exactly) is the first version built on it stored
 * whole, and the others computed against that one; versions with the same content name
 * one of them, which holds the content.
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
        /**
         * Deleted versions whose rows stay without their data, keeping their places: empty diffs
         * of a kept version, and deleted full versions now holding the first version built on them.
         */
        public long placeholders;
        /** Versions built on a deleted one, computed again (against its placeholder). */
        public long recomputed;
        public long storedWhole;
        /** Of those, the first version left of a chunk or file whose earlier versions all went. */
        public long storedWholeFirst;
        /** File placeholders that did not rebuild their base exactly (their dependents were stored whole or diffed otherwise). */
        public long placeholderFailed;
        /** Placeholders not made because the base's chain was already long. */
        public long chainTooLong;

        /** Another store's counts (the private store's) added in. */
        public void add(Stats o) {
            fileVersionsDeleted += o.fileVersionsDeleted;
            chunkVersionsDeleted += o.chunkVersionsDeleted;
            regionRowsDeleted += o.regionRowsDeleted;
            partsDeleted += o.partsDeleted;
            placeholders += o.placeholders;
            recomputed += o.recomputed;
            storedWhole += o.storedWhole;
            storedWholeFirst += o.storedWholeFirst;
            placeholderFailed += o.placeholderFailed;
            chainTooLong += o.chainTooLong;
        }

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
    private final Predicate<String> scope;
    /** Which region files as stored may lose versions (scope, unless an edit widens it). */
    Predicate<String> regionScope;
    private final ChunkDiffs.VerifyStats verify = new ChunkDiffs.VerifyStats();
    private final Map<String, Set<Integer>> namedFiles = new HashMap<>();
    private final Map<String, LongSet> namedChunks = new HashMap<>();
    private final Map<String, Set<Integer>> namedTimestamps = new HashMap<>();
    private final Map<String, Set<Integer>> namedVolatile = new HashMap<>();
    private final Set<String> placeholderFiles = new HashSet<>();
    private final Set<ByteBuffer> partsOfDeleted = new HashSet<>();
    private final Stats stats = new Stats();
    private static final int REGION_WEIGHT = 32;
    /** Told of each file and region done. */
    EditProgress progress = EditProgress.NONE;

    /**
     * @param lastVersion the last snapshot's version before the edit: newer rows are a
     *                    backup's and stay
     * @param scope       which stored files and region files may lose versions (keys as stored)
     */
    Collector(BackupStore store, int lastVersion, Predicate<String> scope) {
        this.store = store;
        this.lastVersion = lastVersion;
        this.scope = scope;
        this.regionScope = scope;
    }

    /** Records what a snapshot that stays names (its payload as it will be). */
    void name(Map<String, Object> regions, Map<String, Object> files, Predicate<String> keys) {
        name(regions, files, keys, keys);
    }

    /**
     * As above, regionKeys telling which regions as stored (a region file's own path, or the one
     * its chunks are stored under: Manifests.ROWS_KEY) are named: every entry stored under a
     * region in scope must be, whatever its own path.
     */
    @SuppressWarnings("unchecked")
    void name(Map<String, Object> regions, Map<String, Object> files, Predicate<String> keys, Predicate<String> regionKeys) {
        for (Map.Entry<String, Object> e : files.entrySet()) {
            // Removed by then: the version it had before is not this snapshot's.
            Manifests.Ref ref = keys.test(e.getKey()) ? Manifests.parseFileRef(e.getValue()) : null;
            if (ref != null && ref.version != null && !ref.removed) {
                namedFiles.computeIfAbsent(e.getKey(), k -> new HashSet<>()).add(ref.version);
            }
        }
        for (Map.Entry<String, Object> r : regions.entrySet()) {
            if (!(r.getValue() instanceof Map)) {
                continue;
            }
            String rows = Manifests.rowsRegion(r.getKey(), r.getValue());
            if (!regionKeys.test(rows)) {
                continue;
            }
            String region = rows;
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
                    Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
                    Integer version = ref.removed ? null : ref.version;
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
        List<String> files = new ArrayList<>();
        for (String path : store.filePathList()) {
            if (scope.test(path)) {
                files.add(path);
            }
        }
        List<String> regions = new ArrayList<>();
        for (String region : store.regionPathList()) {
            if (regionScope.test(region)) {
                regions.add(region);
            }
        }
        // A region file holds up to 1024 chunks, each with its versions: it weighs as much as
        // a few dozen files.
        progress.stage(dryRun ? "Planning" : "Deleting", files.size() + (long) regions.size() * REGION_WEIGHT, 0);
        for (String path : files) {
            collectFile(path, crossByTarget, dryRun);
            progress.items(1);
        }
        for (String region : regions) {
            collectRegion(region, dryRun);
            progress.items(REGION_WEIGHT);
        }
        if (!dryRun) {
            if (!partsOfDeleted.isEmpty()) {
                partsOfDeleted.removeAll(store.partKeysInUse());
                for (ByteBuffer key : partsOfDeleted) {
                    store.deletePart(key.array());
                    stats.partsDeleted++;
                }
            }
            try {
                JarGroups.collect(store);
            } catch (IOException e) {
                // A damaged jar: its entries stay, and nothing else depends on them going.
                io.github.dcc5480.dragonbackup.core.util.Log.warning("Jar entries no longer needed were left in the store: " + e.getMessage());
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
                && !namedFiles.getOrDefault(path, Collections.emptySet()).contains(version);
    }

    /**
     * Whether a dead version of a file that names another file's version (crossFileReferences)
     * must keep its content until its own file is collected: a kept version of its file is built
     * on it, or yet another file's version names it.
     */
    private boolean keptIsBuiltOn(String path, int version, Map<String, List<Object[]>> crossByTarget) throws IOException {
        if (store.isFileDiff(path, version) == null) {
            return false;  // collected already
        }
        if (crossByTarget.containsKey(path + "\0" + version)) {
            return true;
        }
        Set<Integer> bases = deadBases.get(path);
        if (bases == null) {
            bases = new HashSet<>();
            for (int[] r : store.fileRows(path)) {
                if (deadFile(path, r[0])) {
                    continue;
                }
                // Down the chain, to a full version, another file's or one seen already.
                String[] base = fileDiffBase(path, r[0]);
                while (base != null && base[0].equals(path)) {
                    int b = Integer.parseInt(base[1]);
                    if (deadFile(path, b) && !bases.add(b)) {
                        break;
                    }
                    base = b < r[0] ? fileDiffBase(path, b) : null;
                }
            }
            deadBases.put(path, bases);
        }
        return bases.contains(version);
    }

    /** By file, its dead versions a kept version of it is built on, as they were before the file was collected. */
    private final Map<String, Set<Integer>> deadBases = new HashMap<>();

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
                if (!deadFile((String) ref[0], (Integer) ref[1]) || keptIsBuiltOn((String) ref[0], (Integer) ref[1], crossByTarget)) {
                    deps.computeIfAbsent(d, k -> new ArrayList<>()).add(new Object[]{ref[0], ref[1]});
                }
            }
        }
        if (dryRun) {
            Set<Integer> placeholders = new HashSet<>();
            Set<Integer> whole = new HashSet<>();
            for (Map.Entry<Integer, List<Object[]>> e : deps.entrySet()) {
                int d = e.getKey();
                List<Object[]> list = e.getValue();
                boolean samePath = false;
                for (Object[] dep : list) {
                    samePath |= dep[0].equals(path);
                }
                Integer root = samePath && fileKeptAncestor(path, rows, dead, d) == null ? fileRoot(path, rows, d) : null;
                if (root != null && dead.remove(root)) {
                    whole.add(root);
                    stats.placeholders++;
                    stats.storedWhole++;
                    stats.storedWholeFirst += fileKeptBefore(rows, dead, root) == null ? 1 : 0;
                    if (root != d) {
                        placeholders.add(d);
                    }
                    stats.recomputed += list.size();
                } else if (fileKeptBefore(rows, dead, d) != null) {
                    placeholders.add(d);
                    stats.recomputed += list.size();
                } else {
                    for (Object[] dep : list) {
                        if (dep[0].equals(path)) {
                            whole.add((Integer) dep[1]);
                            break;
                        }
                    }
                    stats.storedWhole++;
                    stats.storedWholeFirst++;
                    stats.recomputed += list.size() - 1;
                }
            }
            placeholders.addAll(keepingPlace(fileRowStates(rows, dead, placeholders, whole)));
            stats.placeholders += placeholders.size();
            stats.fileVersionsDeleted += dead.size() - placeholders.size();
            return;
        }
        store.holdCommits(true);
        Set<Integer> whole = new HashSet<>();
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
                        if (p.equals(path)) {
                            whole.add(v);
                        }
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
                // The placeholder: an empty append diff of d's nearest kept ancestor. If d's chain
                // starts at a deleted full version, that version keeps its place instead, holding
                // the first version of this file built on d (which is then an empty diff of it).
                Integer keep = fileKeptAncestor(path, rows, dead, d);
                byte[] baseData = null;
                String basePath = null;
                int baseVersion = -1;
                Object[] first = null;
                byte[] firstEncoded = null;
                if (keep == null) {
                    for (Object[] dep : others) {
                        if (dep[0].equals(path)) {
                            first = dep;
                            break;
                        }
                    }
                    Integer root = first == null ? null : fileRoot(path, rows, d);
                    byte[] data = root == null ? null : contents.get(path + "\0" + first[1]);
                    byte[] encoded = data == null ? null : reencode(path, (Integer) first[1], data, path, root, data);
                    if (encoded != null) {
                        byte[] keys = store.partKeysOf(path, root);  // a large version's parts go unless others name them
                        for (int i = 0; keys != null && i + LargeFiles.KEY_SIZE <= keys.length; i += LargeFiles.KEY_SIZE) {
                            partsOfDeleted.add(ByteBuffer.wrap(Arrays.copyOfRange(keys, i, i + LargeFiles.KEY_SIZE)));
                        }
                        FileEncoding.Encoded full = FileEncoding.encodeFull(data);
                        store.putFile(path, root, full.data, false, XXHash.xxh3Digest(data), false, full.encoding, (long) data.length);
                        dead.remove(root);
                        whole.add(root);
                        placeholderFiles.add(path + "\0" + root);
                        stats.placeholders++;
                        stats.storedWhole++;
                        stats.storedWholeFirst += fileKeptBefore(rows, dead, root) == null ? 1 : 0;
                        if (root == d) {
                            baseData = data;
                            basePath = path;
                            baseVersion = d;
                            firstEncoded = encoded;
                        } else {
                            keep = root;
                        }
                    } else {
                        keep = fileKeptBefore(rows, dead, d);
                    }
                }
                boolean firstLeft = baseData == null && fileKeptBefore(rows, dead, d) == null;
                byte[] keepData = baseData != null || keep == null ? null : filePlaceholder(path, d, keep);
                if (keepData != null) {
                    baseData = keepData;
                    basePath = path;
                    baseVersion = d;
                }
                for (Object[] dep : others) {
                    String p = (String) dep[0];
                    int v = (Integer) dep[1];
                    byte[] data = contents.get(p + "\0" + v);
                    byte[] encoded = dep == first && firstEncoded != null ? firstEncoded
                            : baseData == null ? null : reencode(p, v, data, basePath, baseVersion, baseData);
                    if (encoded != null) {
                        store.putFile(p, v, encoded, true, XXHash.xxh3Digest(data), false, FileEncoding.RAW, (long) data.length);
                        stats.recomputed++;
                    } else {
                        FileEncoding.Encoded full = FileEncoding.encodeFull(data);
                        store.putFile(p, v, full.data, false, XXHash.xxh3Digest(data), false, full.encoding, (long) data.length);
                        if (p.equals(path)) {
                            whole.add(v);
                        }
                        stats.storedWhole++;
                        if (baseData == null) {
                            // No placeholder: the others are computed against this one.
                            baseData = data;
                            basePath = p;
                            baseVersion = v;
                            if (firstLeft) {
                                stats.storedWholeFirst++;
                            }
                        }
                    }
                }
            }
            Set<Integer> placeholders = new HashSet<>();
            for (int d : dead) {
                if (placeholderFiles.contains(path + "\0" + d)) {
                    placeholders.add(d);
                }
            }
            for (int d : keepingPlace(fileRowStates(rows, dead, placeholders, whole))) {
                Integer keep = filePlaceholderBase(path, rows, dead, d);
                if (keep != null) {
                    filePlaceholder(path, d, keep);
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
            store.holdCommits(false);
        } catch (Throwable t) {
            store.abandonHeld();  // versions built on one replaced already may not be done yet
            throw t;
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
            return diff != null && diff.serialized.length < data.length ? diff.serialized : null;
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

    /**
     * Writes version d as a placeholder, an empty append diff of keep, if keep is not a
     * large file's and its chain not already long; keep's content if it then rebuilds that,
     * else null.
     */
    private byte[] filePlaceholder(String path, int d, int keep) throws IOException {
        if (Chains.fileChainLength(store, path, keep) >= Chains.MAX_FILE_CHAIN) {
            stats.chainTooLong++;
            return null;
        }
        if (LargeFiles.isLargeVersion(store, path, keep, store.getFile(path, keep))) {
            return null;
        }
        byte[] keepData = Chains.fileData(store, path, keep);
        byte[] keys = store.partKeysOf(path, d);  // a large version's parts go unless others name them
        for (int i = 0; keys != null && i + LargeFiles.KEY_SIZE <= keys.length; i += LargeFiles.KEY_SIZE) {
            partsOfDeleted.add(ByteBuffer.wrap(Arrays.copyOfRange(keys, i, i + LargeFiles.KEY_SIZE)));
        }
        store.putFile(path, d, FileEncoding.encodeAppend(keep, new byte[0], 0), true, XXHash.xxh3Digest(keepData), false,
                FileEncoding.RAW, (long) keepData.length);
        if (!Arrays.equals(Chains.fileData(store, path, d), keepData)) {
            stats.placeholderFailed++;
            return null;
        }
        placeholderFiles.add(path + "\0" + d);
        stats.placeholders++;
        return keepData;
    }

    /** A file's rows once collected, as keepingPlace takes them. */
    private static TreeMap<Integer, Boolean> fileRowStates(List<int[]> rows, Set<Integer> dead, Set<Integer> placeholders,
                                                           Set<Integer> whole) {
        TreeMap<Integer, Boolean> out = new TreeMap<>();
        for (int[] r : rows) {
            out.put(r[0], whole.contains(r[0]) ? Boolean.FALSE : placeholders.contains(r[0]) ? Boolean.TRUE : dead.contains(r[0]) ? null
                    : r[1] == 1);
        }
        return out;
    }

    /**
     * What dead version d's placeholder is an empty diff of: its nearest kept ancestor in
     * this file's diff tree, else the nearest earlier kept version (d is a full version,
     * or built on another file's); null if none.
     */
    private Integer filePlaceholderBase(String path, List<int[]> rows, Set<Integer> dead, int d) throws IOException {
        Integer keep = fileKeptAncestor(path, rows, dead, d);
        return keep != null ? keep : fileKeptBefore(rows, dead, d);
    }

    /** Dead version d's nearest kept ancestor among this file's versions, or null. */
    private Integer fileKeptAncestor(String path, List<int[]> rows, Set<Integer> dead, int d) throws IOException {
        String[] base = fileDiffBase(path, d);
        for (int steps = 0; base != null && base[0].equals(path) && steps <= rows.size(); steps++) {
            int b = Integer.parseInt(base[1]);
            if (!dead.contains(b)) {
                return b;
            }
            base = fileDiffBase(path, b);
        }
        return null;
    }

    /** The full version of this file version's chain starts at (itself if full); null if it is broken or starts in another file. */
    private Integer fileRoot(String path, List<int[]> rows, int version) throws IOException {
        int v = version;
        for (int steps = 0; steps <= rows.size(); steps++) {
            Boolean isDiff = store.isFileDiff(path, v);
            if (isDiff == null) {
                return null;
            } else if (!isDiff) {
                return v;
            }
            String[] base = fileDiffBase(path, v);
            if (base == null || !base[0].equals(path)) {
                return null;
            }
            v = Integer.parseInt(base[1]);
        }
        return null;
    }

    /** The nearest version of a file before d that stays, or null. */
    private static Integer fileKeptBefore(List<int[]> rows, Set<Integer> dead, int d) {
        Integer keep = null;
        for (int[] r : rows) {
            if (r[0] < d && !dead.contains(r[0])) {
                keep = r[0];
            }
        }
        return keep;
    }

    /** {base path, base version} of a file diff, or null. */
    private String[] fileDiffBase(String path, int version) throws IOException {
        if (!Boolean.TRUE.equals(store.isFileDiff(path, version))) {
            return null;
        }
        BackupStore.Row row = store.getFile(path, version);
        if (row == null || !row.isDiff) {
            return null;
        }
        if (FileEncoding.isAppend(row.data)) {
            return new String[]{FileEncoding.appendBasePath(row.data, path), String.valueOf(FileEncoding.appendBase(row.data))};
        }
        Integer base = DiffCodec.baseVersion(row.data);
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
        LongSet named = namedChunks.get(region);
        for (Map.Entry<Integer, List<BackupStore.VersionInfo>> e : store.regionIndex(region).entrySet()) {
            collectChunk(region, e.getKey(), e.getValue(), named, dryRun);
        }
        for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
            Set<Integer> kept = (table.equals("chunk_volatile") ? namedVolatile : namedTimestamps)
                    .getOrDefault(region, Collections.emptySet());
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
        Map<Integer, Integer> oldSizes = new HashMap<>();
        for (BackupStore.VersionInfo info : versions) {
            if (info.isDiff && !dead.contains(info.version)) {
                byte[] data = store.getChunk(region, x, z, info.version).data;
                int base = diffBase(data, versions, info.version);
                if (dead.contains(base)) {
                    deps.computeIfAbsent(base, k -> new ArrayList<>()).add(info.version);
                    oldSizes.put(info.version, data.length);
                }
            }
        }
        if (dryRun) {
            Set<Integer> placeholders = new HashSet<>();
            Set<Integer> whole = new HashSet<>();
            for (Map.Entry<Integer, List<Integer>> e : deps.entrySet()) {
                int d = e.getKey();
                List<Integer> list = e.getValue();
                Integer root = keptAncestor(region, x, z, versions, dead, d) == null ? chunkRoot(region, x, z, d) : null;
                if (root != null && dead.remove(root)) {
                    whole.add(root);
                    stats.placeholders++;
                    stats.storedWhole++;
                    stats.storedWholeFirst += keptBefore(versions, dead, root) == null ? 1 : 0;
                } else if (root == null && keptAncestor(region, x, z, versions, dead, d) == null && keptBefore(versions, dead, d) == null) {
                    whole.add(Collections.min(list));
                    stats.storedWhole++;
                    stats.storedWholeFirst++;
                    stats.recomputed += list.size() - 1;
                    continue;
                }
                if (!whole.contains(d)) {
                    placeholders.add(d);
                }
                stats.recomputed += list.size();
            }
            placeholders.addAll(keepingPlace(chunkRows(versions, dead, placeholders, whole)));
            stats.placeholders += placeholders.size();
            stats.chunkVersionsDeleted += dead.size() - placeholders.size();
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
            Set<Integer> whole = new HashSet<>();
            for (Map.Entry<Integer, List<Integer>> e : deps.entrySet()) {
                int d = e.getKey();
                List<Integer> list = new ArrayList<>(e.getValue());
                Collections.sort(list);
                Integer base = null;
                ChunkDiffs.ChainState baseState = null;  // replayed once for all versions built on base
                byte[] baseBlob = null;
                Diff firstDiff = null;
                Integer keep = keptAncestor(region, x, z, versions, dead, d);
                if (keep == null) {
                    // d's chain starts at a deleted full version: it keeps its place, holding the
                    // first version built on d (so that one is an empty diff of it).
                    Integer root = chunkRoot(region, x, z, d);
                    int first = list.get(0);
                    byte[] blob = root == null ? null : compressChunk(region, x, z, raws.get(first), types.get(first));
                    ChunkDiffs.ChainState state = blob == null ? null : replayed(blob, Collections.emptyList());
                    Diff diff = state == null ? null : ChunkDiffs.emptyChunkDiff(state, raws.get(first), ":" + root, verify);
                    if (diff != null) {
                        store.putChunk(region, x, z, root, blob, false, null, XXHash.xxh3Digest(blob));
                        dead.remove(root);
                        whole.add(root);
                        stats.placeholders++;
                        stats.storedWhole++;
                        stats.storedWholeFirst += keptBefore(versions, dead, root) == null ? 1 : 0;
                        if (root == d) {
                            base = d;
                            baseState = state;
                            baseBlob = blob;
                            firstDiff = diff;
                        } else {
                            keep = root;
                        }
                    } else {
                        keep = keptBefore(versions, dead, d);
                    }
                }
                Chains.Chain placeholder = base != null || keep == null ? null : chunkPlaceholder(region, x, z, d, keep);
                baseState = placeholder == null ? baseState : replayed(placeholder.baseBlob, placeholder.diffs);
                if (placeholder != null && baseState != null) {
                    baseBlob = placeholder.baseBlob;
                    placeholders.add(d);
                    stats.placeholders++;
                    base = d;
                }
                boolean firstLeft = base == null && keptBefore(versions, dead, d) == null;
                for (int v : list) {
                    byte[] raw = raws.get(v);
                    int type = types.get(v);
                    byte[] blob = null;  // compressed only to store it whole, or to compare sizes
                    if (baseState == null && baseBlob != null) {
                        baseState = replayed(baseBlob, Collections.emptyList());
                        baseBlob = baseState == null ? null : baseBlob;
                    }
                    Diff diff = firstDiff != null && v == list.get(0) ? firstDiff : baseState == null ? null
                            : ChunkDiffs.computeChunkDiff(baseState, type, raw, ":" + base, verify, raw.length);
                    // A diff only if smaller than the full version (backups also want it under half,
                    // for shorter restores; here the smaller row is kept). One no larger than the
                    // diff it replaces is: backups store diffs only when smaller.
                    if (diff != null && diff.serialized.length > oldSizes.get(v)) {
                        blob = compressChunk(region, x, z, raw, type);
                        diff = diff.serialized.length < blob.length ? diff : null;
                    }
                    if (diff != null) {
                        store.putChunk(region, x, z, v, diff.serialized, true, XXHash.xxh3Digest(raw), null, type);
                        stats.recomputed++;
                    } else {
                        blob = blob != null ? blob : compressChunk(region, x, z, raw, type);
                        store.putChunk(region, x, z, v, blob, false, null, XXHash.xxh3Digest(blob));
                        whole.add(v);
                        stats.storedWhole++;
                        if (base == null) {
                            base = v;  // no placeholder: the others are computed against this one
                            baseBlob = blob;
                            if (firstLeft) {
                                stats.storedWholeFirst++;
                            }
                        }
                    }
                }
            }
            for (int d : keepingPlace(chunkRows(versions, dead, placeholders, whole))) {
                Integer keep = chunkPlaceholderBase(region, x, z, versions, dead, d);
                if (keep != null && chunkPlaceholder(region, x, z, d, keep) != null) {
                    placeholders.add(d);
                    stats.placeholders++;
                }
            }
            for (int d : dead) {
                if (!placeholders.contains(d)) {
                    store.deleteChunk(region, x, z, d);
                    stats.chunkVersionsDeleted++;
                }
            }
            store.holdCommits(false);
        } catch (Throwable t) {
            store.abandonHeld();  // versions built on one replaced already may not be done yet
            throw t;
        }
    }

    /**
     * Writes version d as a placeholder, an empty diff of keep, if keep's chain is not
     * already long; d's chain then, else null.
     *
     * <p>It records no content hash. Nothing names it, and each version built on it records
     * its own and is verified against the placeholder as rebuilt (here, or on backup), so
     * rebuilding it here only to hash it (a whole chunk's NBT written again, most of what a
     * deletion's placeholders cost) would check nothing a restore relies on.
     */
    private Chains.Chain chunkPlaceholder(String region, int x, int z, int d, int keep) throws IOException {
        Chains.Chain keepChain = Chains.chunkChain(store, region, x, z, keep);
        if (keepChain == null) {
            return null;
        }
        if (keepChain.versions.size() >= MAX_CHUNK_CHAIN) {
            stats.chainTooLong++;
            return null;
        }
        Diff placeholder = new Diff(":" + keep, new ArrayList<>());
        if (!keepChain.diffs.isEmpty() && keepChain.diffs.get(keepChain.diffs.size() - 1).namedPalettes) {
            // In its chain's palette mode, keeping keep's form (ChunkDiffs.applyAll).
            Diff last = keepChain.diffs.get(keepChain.diffs.size() - 1);
            placeholder.namedPalettes = true;
            placeholder.paletteForm = last.paletteForm;
        }
        store.putChunk(region, x, z, d, DiffCodec.serialize(placeholder), true, null, null, keepChain.compression);
        return Chains.chunkChain(store, region, x, z, d);
    }

    /** A chunk version's region-file bytes (as it was compressed: backups checked that it is). */
    private static byte[] compressChunk(String region, int x, int z, byte[] raw, int type) throws IOException {
        byte[] blob = Compression.compressChunk(raw, type);
        if (blob == null) {
            throw new IOException("Chunk " + region + ":" + x + "," + z + " uses an unsupported compression type");
        }
        return blob;
    }

    /** A chain replayed, or null if it cannot be (diffs of it are then not possible). */
    private static ChunkDiffs.ChainState replayed(byte[] baseBlob, List<Diff> diffs) {
        try {
            return ChunkDiffs.replay(baseBlob, diffs);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            return null;
        }
    }

    /** A chunk's rows once collected (see keepingPlace): placeholders and diffs true, full versions false, deleted ones null. */
    private static TreeMap<Integer, Boolean> chunkRows(List<BackupStore.VersionInfo> versions, Set<Integer> dead,
                                                       Set<Integer> placeholders, Set<Integer> whole) {
        TreeMap<Integer, Boolean> rows = new TreeMap<>();
        for (BackupStore.VersionInfo info : versions) {
            int v = info.version;
            rows.put(v, whole.contains(v) ? Boolean.FALSE : placeholders.contains(v) ? Boolean.TRUE : dead.contains(v) ? null
                    : info.isDiff);
        }
        return rows;
    }

    /**
     * Deleted versions nothing is built on that still keep their place as placeholders:
     * those in the latest run of rows (from the last full version left) with a row left
     * after them. Chains.jumpBase numbers that run's rows, so leaving a gap would shift the
     * bases of later backups' versions and, deletion after deletion, lengthen their chains.
     * rows: each version once collected, true for a diff (or placeholder), false for a full
     * version, null for one deleted.
     */
    static List<Integer> keepingPlace(TreeMap<Integer, Boolean> rows) {
        Integer lastFull = null;
        Integer lastLeft = null;
        for (Map.Entry<Integer, Boolean> e : rows.entrySet()) {
            if (e.getValue() != null) {
                lastLeft = e.getKey();
                if (!e.getValue()) {
                    lastFull = e.getKey();
                }
            }
        }
        List<Integer> out = new ArrayList<>();
        if (lastFull == null) {
            return out;
        }
        for (Map.Entry<Integer, Boolean> e : rows.subMap(lastFull, false, lastLeft, false).entrySet()) {
            if (e.getValue() == null) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /**
     * What dead version d's placeholder is an empty diff of: its nearest kept ancestor in
     * the chunk's diff tree, else the nearest earlier kept version; null if none.
     */
    private Integer chunkPlaceholderBase(String region, int x, int z, List<BackupStore.VersionInfo> versions, Set<Integer> dead,
                                         int d) throws IOException {
        Integer keep = keptAncestor(region, x, z, versions, dead, d);
        return keep != null ? keep : keptBefore(versions, dead, d);
    }

    /** Dead version d's nearest kept ancestor in the chunk's diff tree, or null (its chain starts at a dead full version). */
    private Integer keptAncestor(String region, int x, int z, List<BackupStore.VersionInfo> versions, Set<Integer> dead, int d)
            throws IOException {
        int v = d;
        for (int steps = 0; steps <= versions.size(); steps++) {
            BackupStore.Row row = store.getChunk(region, x, z, v);
            if (row == null || !row.isDiff) {
                return null;
            }
            v = diffBase(row.data, versions, v);
            if (!dead.contains(v)) {
                return v;
            }
        }
        return null;
    }

    /** The full version version's chain starts at (itself if full), or null if the chain is broken. */
    private Integer chunkRoot(String region, int x, int z, int version) throws IOException {
        Chains.Chain chain = Chains.chunkChain(store, region, x, z, version);
        return chain == null ? null : chain.versions.get(0);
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

    /** A chunk diff's base version: the one it names, or if it names none (damaged) the version before it. */
    private static int diffBase(byte[] diffData, List<BackupStore.VersionInfo> versions, int version) throws IOException {
        Integer b = DiffCodec.baseVersion(diffData);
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
