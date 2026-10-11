package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.snapshot.Chains;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Removes files, and whole region files, from snapshots (the remove command), and erases
 * the stored versions no snapshot names any more.
 *
 * <p>The chosen snapshots' payloads lose every path the patterns select (gitignore rules,
 * the last matching rule deciding). Then every stored version of a selected path that no
 * snapshot names is deleted, with the region files' timestamp tables and re-saved values no
 * snapshot names, and the large-file parts nothing names. A stored version built directly
 * on a deleted one (a diff of it, a version with the same content, another file's append
 * diff of it) is first stored whole, so every snapshot restores as before. Deleted rows are
 * overwritten (SQLite secure_delete) and the write-ahead log emptied, so the data is left in
 * neither file. Each changed snapshot gets an edit note (Manifests.EDITS_KEY) without the
 * removed paths, which may themselves be private (a player's UUID).
 *
 * <p>Payloads that change, and those based on them, are written under new names; the
 * manifests then name them one by one, and only then are the old payloads and the rows
 * deleted: interrupted, the store stays consistent, and removing again finishes the job.
 * The store's write lock keeps backups out meanwhile.
 */
public final class StoreEditor {
    public static final class Result {
        /** Paths removed, by snapshot (changed snapshots only). */
        public final Map<Integer, List<String>> removed = new TreeMap<>();
        public long fileVersionsDeleted;
        public long chunkVersionsDeleted;
        public long regionRowsDeleted;
        public long partsDeleted;
        /** Versions stored whole because what they were built on was deleted. */
        public long storedWhole;
        public long payloadsWritten;
        public long sizeBefore;
        public long sizeAfter;
        public boolean dryRun;

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Object> bySnapshot = new LinkedHashMap<>();
            for (Map.Entry<Integer, List<String>> e : removed.entrySet()) {
                bySnapshot.put(String.valueOf(e.getKey()), new ArrayList<Object>(e.getValue()));
            }
            m.put("removed", bySnapshot);
            m.put("file_versions_deleted", fileVersionsDeleted);
            m.put("chunk_versions_deleted", chunkVersionsDeleted);
            m.put("region_rows_deleted", regionRowsDeleted);
            m.put("parts_deleted", partsDeleted);
            m.put("stored_whole", storedWhole);
            m.put("payloads_written", payloadsWritten);
            m.put("store_size_before", sizeBefore);
            m.put("store_size_after", sizeAfter);
            m.put("dry_run", dryRun);
            return m;
        }
    }

    private final BackupStore store;
    private final ScanPolicy.Compiled patterns;
    private final Set<Integer> selected;
    private final String note;
    private final boolean compact;

    /**
     * @param selected the snapshots to remove the paths from
     * @param compact  rebuild the database afterwards (VACUUM) instead of only giving back
     *                 its free pages
     */
    public StoreEditor(BackupStore store, List<String> patterns, Set<Integer> selected, String note, boolean compact) {
        this.store = store;
        this.patterns = ScanPolicy.compilePatterns(patterns);
        this.selected = selected;
        this.note = note == null || note.trim().isEmpty() ? null : note.trim();
        this.compact = compact;
    }

    /** Whether the patterns select a snapshot's key (Manifests.load gives legacy keys with '/'). */
    private boolean matches(String key) {
        return patterns.excludes(key);
    }

    /**
     * Whether the patterns select a key as stored: with '/' for '\\' too in a store with
     * legacy keys (the oldest Windows engines stored backslashes as separators; since
     * "keys_exact", one is part of a name).
     */
    private boolean matchesStored(String key, boolean legacyKeys) {
        return patterns.excludes(key) || (legacyKeys && patterns.excludes(canon(key)));
    }

    private static String canon(String key) {
        return key.replace('\\', '/');
    }

    /** Versions the snapshots name, of the paths the patterns select. */
    private static final class Named {
        final Map<String, Set<Integer>> files = new HashMap<>();
        final Map<String, Map<String, Set<Integer>>> chunks = new HashMap<>();  // region -> "x,z" -> versions
        final Map<String, Set<Integer>> timestamps = new HashMap<>();
        final Map<String, Set<Integer>> volatileRows = new HashMap<>();
    }

    public Result remove(boolean dryRun) throws IOException {
        try (Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: remove once it is done");
            }
            return removeLocked(dryRun);
        }
    }

    @SuppressWarnings("unchecked")
    private Result removeLocked(boolean dryRun) throws IOException {
        Result result = new Result();
        result.dryRun = dryRun;
        result.sizeBefore = storeSize();
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        int lastSnapshot = manifests.isEmpty() ? -1 : manifests.lastKey();

        // What each chosen snapshot loses, and what every snapshot still names. In a store
        // with legacy keys, names are compared with '/' for '\\' (the oldest Windows engines
        // stored backslashes as separators): keeping a version too many is safe, deleting one
        // is not.
        boolean legacyKeys = false;
        for (int v : manifests.keySet()) {
            legacyKeys |= !Boolean.TRUE.equals(Manifests.loadMain(store, v).get("keys_exact"));
        }
        java.util.function.UnaryOperator<String> name = legacyKeys ? StoreEditor::canon : k -> k;
        Named named = new Named();
        for (int v : manifests.keySet()) {
            Map<String, Object> m = Manifests.load(store, v);
            boolean chosen = selected.contains(v);
            Set<String> removed = new TreeSet<>();
            for (Map.Entry<String, Object> e : section(m, "other_files").entrySet()) {
                if (!matches(e.getKey())) {
                    continue;
                }
                if (chosen) {
                    removed.add(e.getKey());
                } else {
                    addVersion(named.files, name.apply(e.getKey()), Manifests.parseFileRef(e.getValue()).version);
                }
            }
            for (Map.Entry<String, Object> e : section(m, "regions").entrySet()) {
                if (!matches(e.getKey())) {
                    continue;
                }
                if (chosen) {
                    removed.add(e.getKey());
                } else if (e.getValue() instanceof Map) {
                    addRegion(named, name.apply(e.getKey()), (Map<String, Object>) e.getValue());
                }
            }
            if (!removed.isEmpty()) {
                result.removed.put(v, new ArrayList<>(removed));
            }
        }

        // The rows to delete: stored versions of the selected paths nothing names, keyed as
        // stored. Versions after the last snapshot are left alone (there are none while the
        // write lock is held, but they would be a backup's).
        Map<String, List<Integer>> deadFiles = new TreeMap<>();
        Set<String> deadFileRows = new HashSet<>();
        Map<String, List<Integer>> diffsOfSelected = new TreeMap<>();
        for (Object[] row : store.fileRowList()) {
            String path = (String) row[0];
            int version = (Integer) row[1];
            if (!matchesStored(path, legacyKeys)) {
                continue;
            }
            if (version <= lastSnapshot && !named.files.getOrDefault(name.apply(path), Collections.emptySet()).contains(version)) {
                deadFiles.computeIfAbsent(path, k -> new ArrayList<>()).add(version);
                deadFileRows.add(path + "\0" + version);
            } else if ((Boolean) row[2]) {
                diffsOfSelected.computeIfAbsent(path, k -> new ArrayList<>()).add(version);
            }
        }
        Map<String, Map<Integer, List<Integer>>> deadChunks = new TreeMap<>();  // region -> chunk key -> versions
        Map<String, Map<String, List<Integer>>> deadRegionRows = new TreeMap<>();
        List<String> regions = new ArrayList<>();
        for (String region : store.regionPathList()) {
            if (!matchesStored(region, legacyKeys)) {
                continue;
            }
            regions.add(region);
            Map<String, Set<Integer>> keep = named.chunks.getOrDefault(name.apply(region), Collections.emptyMap());
            for (Map.Entry<Integer, List<BackupStore.VersionInfo>> e : store.regionIndex(region).entrySet()) {
                Set<Integer> kept = keep.getOrDefault(coord(e.getKey()), Collections.emptySet());
                for (BackupStore.VersionInfo info : e.getValue()) {
                    if (info.version <= lastSnapshot && !kept.contains(info.version)) {
                        deadChunks.computeIfAbsent(region, k -> new TreeMap<>()).computeIfAbsent(e.getKey(), k -> new ArrayList<>())
                                .add(info.version);
                    }
                }
            }
            for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
                Set<Integer> kept = (table.equals("chunk_volatile") ? named.volatileRows : named.timestamps)
                        .getOrDefault(name.apply(region), Collections.emptySet());
                for (int version : store.regionRowVersions(region, table)) {
                    if (version <= lastSnapshot && !kept.contains(version)) {
                        deadRegionRows.computeIfAbsent(region, k -> new TreeMap<>()).computeIfAbsent(table, k -> new ArrayList<>())
                                .add(version);
                    }
                }
            }
        }

        // Versions built directly on a deleted one, to store whole first: diffs of the
        // selected paths, versions with the same content and append diffs of another file.
        Set<String> wholeFiles = new java.util.LinkedHashSet<>();  // path "\0" version, as stored
        for (Map.Entry<String, List<Integer>> e : diffsOfSelected.entrySet()) {
            for (int version : e.getValue()) {
                String base = fileDiffBase(e.getKey(), version);
                if (base != null && deadFileRows.contains(base)) {
                    wholeFiles.add(e.getKey() + "\0" + version);
                }
            }
        }
        for (Object[] ref : store.crossFileReferences()) {
            String row = ref[0] + "\0" + ref[1];
            if (deadFileRows.contains(ref[2] + "\0" + ref[3]) && !deadFileRows.contains(row)) {
                wholeFiles.add(row);
            }
        }
        List<Object[]> wholeChunks = new ArrayList<>();     // {region, chunk key, version}
        for (Map.Entry<String, Map<Integer, List<Integer>>> r : deadChunks.entrySet()) {
            Map<Integer, List<BackupStore.VersionInfo>> index = store.regionIndex(r.getKey());
            for (Map.Entry<Integer, List<Integer>> c : r.getValue().entrySet()) {
                Set<Integer> dead = new HashSet<>(c.getValue());
                List<BackupStore.VersionInfo> versions = index.getOrDefault(c.getKey(), Collections.emptyList());
                for (BackupStore.VersionInfo info : versions) {
                    if (info.isDiff && !dead.contains(info.version) && dead.contains(chunkDiffBase(r.getKey(), c.getKey(), info.version, versions))) {
                        wholeChunks.add(new Object[]{r.getKey(), c.getKey(), info.version});
                    }
                }
            }
        }

        for (List<Integer> v : deadFiles.values()) {
            result.fileVersionsDeleted += v.size();
        }
        for (Map<Integer, List<Integer>> r : deadChunks.values()) {
            for (List<Integer> v : r.values()) {
                result.chunkVersionsDeleted += v.size();
            }
        }
        for (Map<String, List<Integer>> r : deadRegionRows.values()) {
            for (List<Integer> v : r.values()) {
                result.regionRowsDeleted += v.size();
            }
        }
        result.storedWhole = wholeFiles.size() + wholeChunks.size();
        if (dryRun) {
            result.sizeAfter = result.sizeBefore;
            return result;
        }

        // 1. Store whole what is built on rows about to go (the same content, so safe at any
        // time). From here on, what is deleted or replaced is overwritten.
        store.secureDelete();
        for (String f : wholeFiles) {
            int nul = f.lastIndexOf('\0');
            storeFileWhole(f.substring(0, nul), Integer.parseInt(f.substring(nul + 1)));
        }
        for (Object[] c : wholeChunks) {
            int key = (Integer) c[1];
            int version = (Integer) c[2];
            byte[] blob = Chains.chunkBlob(store, (String) c[0], key >> 5, key & 31, version);
            if (blob == null) {
                throw new IOException("Cannot rebuild chunk " + c[0] + ":" + coord(key) + " v" + version + " to store it whole");
            }
            store.putChunk((String) c[0], key >> 5, key & 31, version, blob, false, null, XXHash.xxh3Digest(blob));
        }
        store.flush();

        // 2. New payloads, then the manifests naming them.
        if (!result.removed.isEmpty()) {
            if (!store.manifestFiles().keySet().equals(manifests.keySet())) {
                throw new IOException("The store's snapshots changed while removing: run remove again");
            }
            result.payloadsWritten = rewritePayloads(manifests, result.removed);
        }

        // 3. Delete.
        Set<ByteBuffer> partsOfDeleted = new HashSet<>();
        for (Map.Entry<String, List<Integer>> e : deadFiles.entrySet()) {
            for (int version : e.getValue()) {
                byte[] keys = store.partKeysOf(e.getKey(), version);
                for (int i = 0; keys != null && i + LargeFiles.KEY_SIZE <= keys.length; i += LargeFiles.KEY_SIZE) {
                    partsOfDeleted.add(ByteBuffer.wrap(java.util.Arrays.copyOfRange(keys, i, i + LargeFiles.KEY_SIZE)));
                }
                store.deleteFile(e.getKey(), version);
            }
        }
        for (Map.Entry<String, Map<Integer, List<Integer>>> r : deadChunks.entrySet()) {
            for (Map.Entry<Integer, List<Integer>> c : r.getValue().entrySet()) {
                for (int version : c.getValue()) {
                    store.deleteChunk(r.getKey(), c.getKey() >> 5, c.getKey() & 31, version);
                }
            }
        }
        for (Map.Entry<String, Map<String, List<Integer>>> r : deadRegionRows.entrySet()) {
            for (Map.Entry<String, List<Integer>> t : r.getValue().entrySet()) {
                for (int version : t.getValue()) {
                    store.deleteRegionRow(r.getKey(), t.getKey(), version);
                }
            }
        }
        if (!partsOfDeleted.isEmpty()) {
            partsOfDeleted.removeAll(store.partKeysInUse());
            for (ByteBuffer key : partsOfDeleted) {
                store.deletePart(key.array());
                result.partsDeleted++;
            }
        }
        for (String region : regions) {
            store.deleteRegionIfUnused(region);
        }
        store.finishErasure(compact);
        result.sizeAfter = storeSize();
        return result;
    }

    // ------------------------------------------------------------------------------
    // Payloads
    // ------------------------------------------------------------------------------

    /**
     * Writes new payloads for the changed snapshots and for every snapshot whose payload is,
     * or is based on, a changed one's; updates their manifests; deletes the payloads no
     * manifest names any more. Returns the number of payloads written.
     */
    @SuppressWarnings("unchecked")
    private long rewritePayloads(TreeMap<Integer, Path> manifests, Map<Integer, List<String>> removed) throws IOException {
        Map<Integer, Map<String, Object>> mains = new TreeMap<>();
        Set<String> oldFiles = new HashSet<>();
        for (int v : manifests.keySet()) {
            Map<String, Object> main = Manifests.loadMain(store, v);
            mains.put(v, main);
            if (removed.containsKey(v)) {
                oldFiles.addAll(payloadFiles(main));
            }
        }
        // A delta names a full payload, and a snapshot sharing another's payload names its
        // delta base too, so one pass finds every snapshot that names a changed payload.
        Set<Integer> rewrite = new TreeSet<>(removed.keySet());
        for (Map.Entry<Integer, Map<String, Object>> e : mains.entrySet()) {
            for (String f : payloadFiles(e.getValue())) {
                if (oldFiles.contains(f)) {
                    rewrite.add(e.getKey());
                }
            }
        }
        for (int v : rewrite) {
            oldFiles.addAll(payloadFiles(mains.get(v)));
        }
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        String at = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        Map<String, Object> previous = null;
        String previousFile = null;
        long written = 0;
        Integer prevVersion = null;
        for (int v : manifests.keySet()) {
            if (!rewrite.contains(v)) {
                previous = null;
                prevVersion = v;
                continue;
            }
            Map<String, Object> m = Manifests.load(store, v);
            Map<String, Object> payload = new LinkedHashMap<>();
            Map<String, Object> regions = new LinkedHashMap<>(section(m, "regions"));
            Map<String, Object> files = new LinkedHashMap<>(section(m, "other_files"));
            for (String key : removed.getOrDefault(v, Collections.emptyList())) {
                regions.remove(key);
                files.remove(key);
            }
            payload.put("regions", regions);
            payload.put("other_files", files);
            Map<String, Object> main = mains.get(v);
            if (previous == null && prevVersion != null) {
                previous = payloadOf(prevVersion);
                previousFile = (String) mains.get(prevVersion).get("payload_file");
            }
            String file;
            String deltaOf;
            if (previous != null && previousFile != null && sameJson(previous, payload)) {
                file = previousFile;
                deltaOf = (String) mains.get(prevVersion).get("payload_delta_of");
            } else {
                Path manifestPath = manifests.get(v);
                String name = manifestPath.getFileName().toString();
                Path path = store.payloadsDir.resolve(name.substring(0, name.length() - ".json".length()) + ".edited-" + stamp + ".payload.json.gz");
                String base = prevVersion == null ? null : Manifests.payloadBaseForNext(store, prevVersion);
                deltaOf = Manifests.writePayload(store, path, payload, base);
                file = store.snapshotsDir.relativize(path).toString().replace('\\', '/');
                written++;
            }
            main.remove("regions");
            main.remove("other_files");
            main.remove("regions_file");
            main.put("payload_file", file);
            if (deltaOf != null) {
                main.put("payload_delta_of", deltaOf);
            } else {
                main.remove("payload_delta_of");
            }
            // keys_exact stays as it was: the keys are as Manifests.load gave them, which loading
            // a manifest without it gives again, and it tells removing again about legacy keys.
            if (removed.containsKey(v)) {
                List<Object> edits = main.get(Manifests.EDITS_KEY) instanceof List
                        ? new ArrayList<>((List<Object>) main.get(Manifests.EDITS_KEY)) : new ArrayList<>();
                Map<String, Object> edit = new LinkedHashMap<>();
                edit.put("at", at);
                edit.put("action", "removed");
                edit.put("paths_removed", (long) removed.get(v).size());
                if (note != null) {
                    edit.put("note", note);
                }
                edits.add(edit);
                main.put(Manifests.EDITS_KEY, edits);
            }
            Manifests.writeMain(store, manifests.get(v), main);
            previous = payload;
            previousFile = file;
            prevVersion = v;
        }
        // Payload files no manifest names any more.
        Set<String> named = new HashSet<>();
        for (int v : store.manifestFiles().keySet()) {
            named.addAll(payloadFiles(Manifests.loadMain(store, v)));
        }
        for (String f : oldFiles) {
            if (!named.contains(f)) {
                Files.deleteIfExists(store.snapshotsDir.resolve(f));
            }
        }
        return written;
    }

    /** The payload of an unchanged snapshot, as the next one compares with it. */
    private Map<String, Object> payloadOf(int version) throws IOException {
        Map<String, Object> m = Manifests.load(store, version);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("regions", section(m, "regions"));
        payload.put("other_files", section(m, "other_files"));
        return payload;
    }

    private static List<String> payloadFiles(Map<String, Object> main) {
        List<String> out = new ArrayList<>();
        for (String k : new String[]{"payload_file", "payload_delta_of", "regions_file"}) {
            if (main.get(k) instanceof String) {
                out.add((String) main.get(k));
            }
        }
        return out;
    }

    private static boolean sameJson(Map<String, Object> a, Map<String, Object> b) {
        return io.github.dcc5480.dragonbackup.core.util.Json.write(a, false).equals(io.github.dcc5480.dragonbackup.core.util.Json.write(b, false));
    }

    // ------------------------------------------------------------------------------
    // Rows
    // ------------------------------------------------------------------------------

    /** The row (path "\0" version, as stored) a file diff is built on, or null. */
    private String fileDiffBase(String path, int version) throws IOException {
        BackupStore.Row row = store.getFile(path, version);
        if (row == null || !row.isDiff) {
            return null;
        }
        if (FileEncoding.isAppend(row.data)) {
            return FileEncoding.appendBasePath(row.data, path) + "\0" + FileEncoding.appendBase(row.data);
        }
        Integer base = DiffCodec.deserialize(row.data).baseVersion();
        return base == null ? null : path + "\0" + base;
    }

    /** The version a chunk diff is built on (its own, or the one before it for the oldest diffs). */
    private Integer chunkDiffBase(String region, int key, int version, List<BackupStore.VersionInfo> versions) throws IOException {
        BackupStore.Row row = store.getChunk(region, key >> 5, key & 31, version);
        if (row == null || !row.isDiff) {
            return null;
        }
        Diff diff = DiffCodec.deserialize(row.data);
        Integer base = diff.baseVersion();
        if (base == null) {
            for (BackupStore.VersionInfo info : versions) {
                if (info.version < version) {
                    base = info.version;
                }
            }
        }
        return base;
    }

    /** Stores a file version whole: its bytes, or for a large file its parts, under the same key. */
    private void storeFileWhole(String path, int version) throws IOException {
        String key = store.storedFileKey(path, version);
        if (key == null) {
            return;
        }
        BackupStore.Row row = store.getFile(key, version);
        byte[] hash = store.getFileHash(key, version);
        if (LargeFiles.isLargeVersion(store, key, version, row)) {
            LargeFiles.PartWriter parts = new LargeFiles.PartWriter(store);
            byte[] keys;
            try (InputStream in = LargeFiles.openVersion(store, key, version, true)) {
                keys = LargeFiles.read(in, parts);
            }
            store.putFile(key, version, keys, false, LargeFiles.contentHash(keys), true, FileEncoding.RAW, parts.size);
            return;
        }
        byte[] data = Chains.fileData(store, key, version);
        if (data == null) {
            throw new IOException("Cannot rebuild " + key + " v" + version + " to store it whole");
        }
        FileEncoding.Encoded encoded = FileEncoding.encodeFull(data);
        store.putFile(key, version, encoded.data, false, hash != null ? hash : XXHash.xxh3Digest(data), false, encoded.encoding,
                (long) data.length);
    }

    // ------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static void addRegion(Named named, String region, Map<String, Object> entry) {
        for (Map.Entry<String, Object> c : entry.entrySet()) {
            String k = c.getKey();
            if (k.equals(Manifests.TIMESTAMPS_KEY)) {
                if (c.getValue() instanceof Long) {
                    addVersion(named.timestamps, region, (int) (long) (Long) c.getValue());
                }
            } else if (k.equals(Manifests.VOLATILE_KEY)) {
                if (c.getValue() instanceof Map) {
                    for (Object v : ((Map<String, Object>) c.getValue()).values()) {
                        if (v instanceof Long) {
                            addVersion(named.volatileRows, region, (int) (long) (Long) v);
                        }
                    }
                }
            } else if (!k.startsWith("_")) {
                Integer version = Manifests.parseChunkRef(c.getValue()).version;
                if (version != null) {
                    named.chunks.computeIfAbsent(region, r -> new HashMap<>()).computeIfAbsent(k, x -> new HashSet<>()).add(version);
                }
            }
        }
    }

    private static void addVersion(Map<String, Set<Integer>> map, String key, Integer version) {
        if (version != null) {
            map.computeIfAbsent(key, k -> new HashSet<>()).add(version);
        }
    }

    private static String coord(int chunkKey) {
        return (chunkKey >> 5) + "," + (chunkKey & 31);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> m, String name) {
        Object v = m.get(name);
        return v instanceof Map ? (Map<String, Object>) v : Collections.emptyMap();
    }

    private long storeSize() {
        long size = 0;
        for (String name : new String[]{"store.db", "store.db-wal"}) {
            try {
                size += Files.size(store.root.resolve(name));
            } catch (IOException ignored) {
                // not there
            }
        }
        return size;
    }
}
