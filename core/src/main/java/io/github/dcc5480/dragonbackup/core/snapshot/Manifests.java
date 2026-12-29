package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.ChunkMap;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Snapshot manifests: {@code snapshots/<time>_<version>.json} holds metadata and stats;
 * {@code snapshots/payloads/<stem>.payload.json.gz} holds "regions" and "other_files".
 *
 * <p>Chunk references: an int (full version), "D:v:base" (diff), "R:v" / "RD:v:base"
 * (removed since). File references are the same, optionally wrapped as
 * {"ref": ..., "mode": permissions, "mtime": modification time, "attrs": attributes} (store
 * format 12 adds the last two).
 *
 * <p>Store format 4: a payload may be a delta against the most recent full payload,
 * {@code {"delta_of": <that payload, relative to snapshots/>, "regions": {region: {key:
 * value or null} or null}, "other_files": {path: value or null}}}, null meaning removed. A
 * delta always names a full payload, never another delta, and is written only while it
 * stays under {@link #PAYLOAD_DELTA_MAX_RATIO} of the full payload's size. A snapshot
 * identical to the previous one names the previous snapshot's payload file as its own.
 * (Deleting a snapshot must first rewrite the deltas naming its payload as full ones, and
 * keep its payload file while later snapshots name it.)
 */
public final class Manifests {
    private Manifests() {
    }

    public static final String FILE_HASH_KEY = "_file_hash";
    /** XXH3-64 of the whole region file (hex). */
    public static final String FILE_XXH3_KEY = "_file_xxh3";
    public static final String FILE_SIZE_KEY = "_file_size";
    public static final String TIMESTAMPS_KEY = "_ts";
    public static final String EMPTY_KEY = "_empty";
    public static final String ERROR_KEY = "_error";
    /** Store format 5. {"x,z": version}: chunks saved again with only LastUpdate/InhabitedTime
     *  changed; their values are in that version's chunk_volatile row (see VolatileFields). */
    public static final String VOLATILE_KEY = "_vol";
    /** Store format 5. ["x,z", ...]: chunks too large for the region file, kept in a
     *  c.&lt;x&gt;.&lt;z&gt;.mcc file beside it; stored like any chunk, written back as that file. */
    public static final String EXTERNAL_KEY = "_ext";
    /** Store format 12. Top level: ["path", ...], the folders with nothing backed up in them,
     *  which a restore makes again (in each section, its own; see SourceScan.emptyDirs). */
    public static final String EMPTY_DIRS_KEY = "empty_dirs";
    /** Store format 12. Top level: when the snapshot's files were read where they change (for
     *  the mods' temporary copies, when the copy began), ISO 8601; files modified since the
     *  instant before it are read again (see SnapshotCreator.skipBefore). */
    public static final String READ_AT_KEY = "read_at";
    /** Store format 12. Top level: when the last snapshot that read every file was taken. */
    public static final String FULL_READ_AT_KEY = "full_read_at";
    /** Store format 12. A file's sample (files of SnapshotCreator.SAMPLE_MIN bytes or more):
     *  XXH3-64 of its first 8 KiB, 4 KiB from its middle and its last 4 KiB, in hex; a file
     *  not read again must still have it. */
    public static final String SAMPLE_KEY = "sample";
    /** A file whose content changed while its modification time stayed the same (as a file
     *  written through a memory map on Windows does): true, and it is read whole by every
     *  backup from then on. Kept from snapshot to snapshot; readers that do not know it ignore it. */
    public static final String READ_ALWAYS_KEY = "read_always";
    /** The rolling read (java-engine.md "Files not read again"): the snapshot whose backup last
     *  read the file whole, when it is not the one the file is stored from (a file read and found
     *  unchanged). Readers that do not know it ignore it. */
    public static final String READ_IN_KEY = "read_in";
    /** The rolling read: true, the next backup reads the file whole whatever its size and time
     *  (and the mods' copy before it takes it). Readers that do not know it ignore it. */
    public static final String REREAD_KEY = "reread";
    /** {@link #READ_IN_KEY} of a region file: the snapshot whose backup last read it whole. */
    public static final String REGION_READ_IN_KEY = "_read_in";
    /** {@link #REREAD_KEY} of a region file. */
    public static final String REGION_REREAD_KEY = "_reread";
    /** Store format 12. A region file's sample, as {@link #SAMPLE_KEY}. */
    public static final String REGION_SAMPLE_KEY = "_sample";
    /** Store format 12. A region file's modification time, as {@link #MTIME_KEY}. */
    public static final String REGION_MTIME_KEY = "_mtime";
    /** Store format 12. The region its chunks (and timestamp and re-saved rows) are stored
     *  under, when not its own path: a region file Minecraft moved (26.1's dimensions/ layout)
     *  goes on with the versions of its old path, which earlier snapshots name (see
     *  SnapshotCreator.movedFrom, {@link #rowsRegion}). */
    public static final String ROWS_KEY = "_rows";
    /** Store format 12. Metadata of a partial snapshot: one imported from a zip cut off before
     *  its end, {"reason": "cut-off zip", "archive", "member_cut", ...}, or a backup cut off
     *  before it finished and kept (CutOffBackups), {"reason": "cut-off backup", ...}, or one
     *  imported from an incremental backup ({@link #PARTIAL_INCREMENTAL}). What it
     *  lacks is listed as in the previous snapshot (as a chunk range backup lists what is
     *  outside its range); restores refuse it unless asked (--allow-partial), and the mods
     *  never ask. */
    public static final String PARTIAL_KEY = "partial";
    /** Its reason for a snapshot imported from a backup that holds only the files changed since an
     *  earlier one: every file it holds is whole, but files deleted since are listed too. */
    public static final String PARTIAL_INCREMENTAL = "incremental backup";
    /** Store format 12. In a partial snapshot, where the start of the file the zip was cut in
     *  is kept (as .dragonbackup-partial/&lt;its path&gt;): restored only when named. */
    public static final String PARTIAL_FOLDER = ".dragonbackup-partial/";
    /** Store format 12. A file's modification time, in milliseconds since 1970: a file entry
     *  {"ref": ..., "mtime": time}. Snapshots from before have none (restored files then have
     *  the time of the restore). */
    public static final String MTIME_KEY = "mtime";
    /** Store format 12. A file's extended attributes, {name: hex value}: only those FileAttrs
     *  keeps, which restores alone set. */
    public static final String ATTRS_KEY = "attrs";

    /**
     * Store format 9. Changes made to a snapshot after it was taken (by the store editing
     * tools: removing or rewriting data such as a player's): a list of {@code {"at": time,
     * "action": ..., "note": text}}. "removed" (edit.StoreEditor) adds "paths_removed": the
     * number of files and region files the snapshot lost, not their names, which may be what
     * was private. "rewritten" adds "files": [path, ...] and "chunks": {region: ["x,z", ...]}:
     * validating the snapshot against the world it came from leaves these out.
     */
    public static final String EDITS_KEY = "edits";

    /**
     * Store format 11. Metadata: {path: target} of the symbolic links (and Windows junctions)
     * in the folder, kept as links rather than followed. Kept in the snapshot's private data
     * (targets are often absolute paths), so a store copied without private/ has none.
     */
    public static final String SYMLINKS_KEY = "symlinks";

    /**
     * Metadata, in the snapshot's private data: {folder: [rule, ...]}, the rules the backup
     * applied, in order (ScanPolicy.rules), under "" for the whole folder or under each
     * folder's name for a snapshot of several (Bukkit's). apply-private-rules can apply them
     * again. Kept private: rules can name players and paths.
     */
    public static final String POLICY_RULES_KEY = "policy_rules";

    /**
     * Records which Dragon Backup wrote a manifest: "dragonbackup_version" (when run from a
     * built jar) and "store_format", the format it was written in (the store's own may be
     * upgraded later).
     */
    public static void putWriter(Map<String, Object> manifest) {
        String version = io.github.dcc5480.dragonbackup.core.util.Version.current();
        if (version != null) {
            manifest.put("dragonbackup_version", version);
        }
        manifest.put("store_format", (long) io.github.dcc5480.dragonbackup.core.store.BackupStore.STORE_FORMAT_VERSION);
    }

    /** Files a snapshot's edits changed or removed. */
    @SuppressWarnings("unchecked")
    public static java.util.Set<String> editedFiles(Map<String, Object> manifest) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Map<String, Object> edit : edits(manifest)) {
            if (edit.get("files") instanceof java.util.List) {
                for (Object f : (java.util.List<Object>) edit.get("files")) {
                    out.add(String.valueOf(f));
                }
            }
        }
        return out;
    }

    /** Chunks ({region: {"x,z", ...}}) a snapshot's edits changed or removed. */
    @SuppressWarnings("unchecked")
    public static Map<String, java.util.Set<String>> editedChunks(Map<String, Object> manifest) {
        Map<String, java.util.Set<String>> out = new LinkedHashMap<>();
        for (Map<String, Object> edit : edits(manifest)) {
            if (!(edit.get("chunks") instanceof Map)) {
                continue;
            }
            for (Map.Entry<String, Object> e : ((Map<String, Object>) edit.get("chunks")).entrySet()) {
                if (e.getValue() instanceof java.util.List) {
                    for (Object c : (java.util.List<Object>) e.getValue()) {
                        out.computeIfAbsent(e.getKey(), k -> new java.util.HashSet<>()).add(String.valueOf(c));
                    }
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<Map<String, Object>> edits(Map<String, Object> manifest) {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (manifest.get(EDITS_KEY) instanceof java.util.List) {
            for (Object o : (java.util.List<Object>) manifest.get(EDITS_KEY)) {
                if (o instanceof Map) {
                    out.add((Map<String, Object>) o);
                }
            }
        }
        return out;
    }

    /** A parsed chunk or file reference. */
    public static final class Ref {
        public final Integer version;
        public final boolean isDiff;
        public final boolean removed;
        public final Integer diffBase;
        /** "v" or "v:base" of a diff reference. */
        public final String diffPayload;
        /** File permission bits, or null. */
        public final Integer mode;

        Ref(Integer version, boolean isDiff, boolean removed, Integer diffBase, String diffPayload, Integer mode) {
            this.version = version;
            this.isDiff = isDiff;
            this.removed = removed;
            this.diffBase = diffBase;
            this.diffPayload = diffPayload;
            this.mode = mode;
        }
    }

    private static final Ref NONE = new Ref(null, false, false, null, null, null);

    private static Integer parseIntOrNull(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Parses "v" or "v:base". Returns [version, base] (either may be null). */
    private static Integer[] parseDiffRef(String value) {
        if (value.isEmpty()) {
            return new Integer[]{null, null};
        }
        int colon = value.indexOf(':');
        if (colon < 0) {
            return new Integer[]{parseIntOrNull(value), null};
        }
        Integer version = parseIntOrNull(value.substring(0, colon));
        if (version == null) {
            return new Integer[]{null, null};
        }
        return new Integer[]{version, parseIntOrNull(value.substring(colon + 1))};
    }

    public static Ref parseChunkRef(Object info) {
        return parseRef(info, null);
    }

    public static Ref parseFileRef(Object info) {
        Integer mode = null;
        Object ref = info;
        if (info instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) info;
            if (m.containsKey(ERROR_KEY)) {
                return NONE;
            }
            ref = m.get("ref");
            Object rawMode = m.get("mode");
            if (rawMode instanceof Long && (Long) rawMode >= 0) {
                mode = (int) (long) (Long) rawMode;
            }
        }
        return parseRef(ref, mode);
    }

    private static Ref parseRef(Object info, Integer mode) {
        if (info instanceof Long || info instanceof Integer) {
            return new Ref(((Number) info).intValue(), false, false, null, null, mode);
        }
        if (!(info instanceof String)) {
            return new Ref(null, false, false, null, null, mode);
        }
        String s = (String) info;
        if (s.startsWith("D:")) {
            Integer[] vb = parseDiffRef(s.substring(2));
            if (vb[0] == null) {
                return new Ref(null, false, false, null, null, mode);
            }
            return new Ref(vb[0], true, false, vb[1], s.substring(2), mode);
        }
        if (s.startsWith("RD:")) {
            Integer[] vb = parseDiffRef(s.substring(3));
            if (vb[0] == null) {
                return new Ref(null, true, true, null, null, mode);
            }
            return new Ref(vb[0], true, true, vb[1], s.substring(3), mode);
        }
        if (s.startsWith("R:")) {
            Integer[] vb = parseDiffRef(s.substring(2));
            return new Ref(vb[0], false, true, null, null, mode);
        }
        return new Ref(null, false, false, null, null, mode);
    }

    /** The manifest value that references the same stored version (unchanged content). */
    public static Object sameVersionRef(Ref prev) {
        if (prev.isDiff) {
            return "D:" + (prev.diffPayload != null ? prev.diffPayload : String.valueOf(prev.version));
        }
        return (long) prev.version;
    }

    /** Marker for an entry that existed in the previous snapshot but not in this one. */
    public static Object removedRef(Object prevInfo) {
        if (prevInfo instanceof Long || prevInfo instanceof Integer) {
            return "R:" + prevInfo;
        }
        if (prevInfo instanceof String) {
            String s = (String) prevInfo;
            if (s.startsWith("D:")) {
                return "RD:" + s.substring(2);
            }
            if (s.startsWith("RD:") || s.startsWith("R:")) {
                return s;
            }
        }
        return null;
    }

    public static Object fileEntry(Object ref, Integer mode) {
        if (mode == null) {
            return ref;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", ref);
        m.put("mode", (long) mode);
        return m;
    }

    /** A file entry with its modification time, attributes and sample added (an error entry as it is). */
    public static Object withFileMeta(Object entry, Long mtime, Map<String, String> attrs, String sample) {
        if (mtime == null && attrs == null && sample == null || entry instanceof Map && ((Map<?, ?>) entry).containsKey(ERROR_KEY)) {
            return entry;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        if (entry instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) entry).entrySet()) {
                m.put(String.valueOf(e.getKey()), e.getValue());
            }
        } else {
            m.put("ref", entry);
        }
        if (mtime != null) {
            m.put(MTIME_KEY, mtime);
        }
        if (attrs != null) {
            m.put(ATTRS_KEY, new LinkedHashMap<String, Object>(attrs));
        }
        if (sample != null) {
            m.put(SAMPLE_KEY, sample);
        }
        return m;
    }

    /** A file entry's attributes ({name: hex value}), or null. */
    @SuppressWarnings("unchecked")
    public static Map<String, String> attrs(Object entry) {
        Object a = entry instanceof Map ? ((Map<?, ?>) entry).get(ATTRS_KEY) : null;
        if (!(a instanceof Map)) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) a).entrySet()) {
            out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
        return out;
    }

    /** Whether a file entry is to be read whole by every backup ({@link #READ_ALWAYS_KEY}). */
    public static boolean readAlways(Object entry) {
        return entry instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) entry).get(READ_ALWAYS_KEY));
    }

    /** A file entry (with its meta, as withFileMeta made it) marked {@link #READ_ALWAYS_KEY}. */
    @SuppressWarnings("unchecked")
    public static Object withReadAlways(Object entry) {
        if (!(entry instanceof Map) || ((Map<?, ?>) entry).containsKey(ERROR_KEY)) {
            return entry;
        }
        Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) entry);
        m.put(READ_ALWAYS_KEY, true);
        return m;
    }

    /** Whether the snapshot before marked the file to be read whole ({@link #REREAD_KEY}). */
    public static boolean reread(Object entry, boolean region) {
        return entry instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) entry).get(region ? REGION_REREAD_KEY : REREAD_KEY));
    }

    /** The snapshot whose backup last read the file whole, as {@link #READ_IN_KEY} records it, or null. */
    public static Long readIn(Object entry, boolean region) {
        Object v = entry instanceof Map ? ((Map<?, ?>) entry).get(region ? REGION_READ_IN_KEY : READ_IN_KEY) : null;
        return v instanceof Long ? (Long) v : v instanceof Integer ? Long.valueOf((Integer) v) : null;
    }

    /** A file or region file entry's sample, or null. */
    public static String sample(Object entry, boolean region) {
        Object s = entry instanceof Map ? ((Map<?, ?>) entry).get(region ? REGION_SAMPLE_KEY : SAMPLE_KEY) : null;
        return s instanceof String ? (String) s : null;
    }

    /** Whether a snapshot (its manifest) is partial: {@link #PARTIAL_KEY} in its metadata. */
    public static boolean isPartial(Map<String, Object> manifest) {
        Object meta = manifest.get("metadata");
        return meta instanceof Map && ((Map<?, ?>) meta).get(PARTIAL_KEY) != null;
    }

    /** The region a region file entry's chunks are stored under: its {@link #ROWS_KEY}, else its own key. */
    public static String rowsRegion(String key, Object entry) {
        Object rows = entry instanceof Map ? ((Map<?, ?>) entry).get(ROWS_KEY) : null;
        return rows instanceof String ? (String) rows : key;
    }

    /** A file or region file entry's modification time, or null. */
    public static Long mtime(Object entry, boolean region) {
        Object t = entry instanceof Map ? ((Map<?, ?>) entry).get(region ? REGION_MTIME_KEY : MTIME_KEY) : null;
        return t instanceof Long ? (Long) t : t instanceof Integer ? Long.valueOf((Integer) t) : null;
    }

    // ------------------------------------------------------------------------------
    // Loading and writing
    // ------------------------------------------------------------------------------

    /**
     * A snapshot's main manifest, with its private data (PrivateData) back in its metadata and
     * links to other stores as paths.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadMain(BackupStore store, int version) throws IOException {
        Path path = store.manifestPath(version);
        if (path == null) {
            throw new IOException("Snapshot not found: version " + version);
        }
        Map<String, Object> manifest;
        try {
            manifest = Json.parseObject(FileOps.readAllBytes(path));
        } catch (FileOps.Unavailable e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IOException("Snapshot " + version + "'s manifest " + path.getFileName() + " is damaged: " + e.getMessage(), e);
        }
        if (manifest.get("metadata") instanceof Map) {
            PrivateData.merge(store.root, (Map<String, Object>) manifest.get("metadata"), PrivateData.read(store.root, path));
        }
        return manifest;
    }

    /**
     * Writes a snapshot's main manifest, its private data (absolute paths, who asked for it,
     * where an import came from) into its private file instead.
     */
    public static long writeMain(BackupStore store, Path path, Map<String, Object> manifest) throws IOException {
        store.durable();
        Map<String, Object> privateValues = new LinkedHashMap<>();
        Map<String, Object> out = mainPart(store, manifest, privateValues);
        if (out.get("metadata") != null) {
            PrivateData.write(store.root, path, privateValues);
        }
        long size = writeJson(path, out);
        store.durable();  // the manifest itself too, where a file's flush alone is not for good (Java 8 on macOS)
        return size;
    }

    /** The size writeMain would write, without writing anything. */
    public static long mainSize(BackupStore store, Map<String, Object> manifest) {
        return Json.length(mainPart(store, manifest, new LinkedHashMap<String, Object>()), Long.MAX_VALUE);
    }

    /** The manifest as its main file holds it: privateValues gets what goes to the private file. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mainPart(BackupStore store, Map<String, Object> manifest, Map<String, Object> privateValues) {
        Map<String, Object> out = new LinkedHashMap<>(manifest);
        if (manifest.get("metadata") instanceof Map) {
            Map<String, Object> metadata = new LinkedHashMap<>((Map<String, Object>) manifest.get("metadata"));
            privateValues.putAll(PrivateData.split(store.root, metadata));
            out.put("metadata", metadata);
        }
        return out;
    }

    public static final double PAYLOAD_DELTA_MAX_RATIO = 0.5;

    /** A payload file's sections, applied to its base when it is a delta. */
    public static Map<String, Object> loadPayload(Path snapshotsDir, String relative) throws IOException {
        return loadPayload(snapshotsDir, relative, null);
    }

    /**
     * A full payload as read, and the file it was read from (relative to snapshots/): the
     * next snapshot's delta base, which a backup then need not read again.
     */
    public static final class FullPayload {
        public String file;
        public Map<String, Object> payload;
    }

    /** loadPayload, and the full payload it read (the delta's base, or the payload itself) in full if not null. */
    public static Map<String, Object> loadPayload(Path snapshotsDir, String relative, FullPayload full) throws IOException {
        Map<String, Object> payload = readGzipJson(snapshotsDir.resolve(relative));
        Object baseRelative = payload.get("delta_of");
        if (baseRelative == null) {
            if (full != null) {
                full.file = relative;
                full.payload = payload;
            }
            return payload;
        }
        Map<String, Object> base = readGzipJson(snapshotsDir.resolve((String) baseRelative));
        if (base.containsKey("delta_of")) {
            throw new IOException("Snapshot payload " + relative + " is based on " + baseRelative + ", which is itself a delta");
        }
        if (full != null) {
            full.file = (String) baseRelative;
            full.payload = base;
        }
        return applyDelta(base, payload);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> applyDelta(Map<String, Object> base, Map<String, Object> delta) {
        Map<String, Object> regions = new LinkedHashMap<>(section(base, "regions"));
        for (Map.Entry<String, Object> e : section(delta, "regions").entrySet()) {
            if (e.getValue() == null) {
                regions.remove(e.getKey());
                continue;
            }
            Object old = regions.get(e.getKey());
            ChunkMap entry = old instanceof Map ? new ChunkMap((Map<String, Object>) old) : new ChunkMap();
            Map<String, Object> patch = (Map<String, Object>) e.getValue();
            if (patch instanceof ChunkMap) {
                entry.applyChunkChanges((ChunkMap) patch);
                patch = ((ChunkMap) patch).extras();
            }
            for (Map.Entry<String, Object> k : patch.entrySet()) {
                if (k.getValue() == null) {
                    entry.remove(k.getKey());
                } else {
                    entry.put(k.getKey(), k.getValue());
                }
            }
            regions.put(e.getKey(), entry.trim());
        }
        Map<String, Object> files = new LinkedHashMap<>(section(base, "other_files"));
        for (Map.Entry<String, Object> e : section(delta, "other_files").entrySet()) {
            if (e.getValue() == null) {
                files.remove(e.getKey());
            } else {
                files.put(e.getKey(), e.getValue());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("regions", regions);
        out.put("other_files", files);
        return out;
    }

    /** The delta turning payload base into next, or null if next holds what a delta cannot express. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> delta(Map<String, Object> base, Map<String, Object> next) {
        Map<String, Object> baseRegions = section(base, "regions");
        Map<String, Object> nextRegions = section(next, "regions");
        Map<String, Object> regions = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : nextRegions.entrySet()) {
            Object entry = e.getValue();
            Object old = baseRegions.get(e.getKey());
            if (!(entry instanceof Map)) {
                if (entry == null || !jsonEquals(old, entry)) {
                    return null;  // a region entry that is not a map: keep such payloads full
                }
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) entry;
            if (m.containsValue(null)) {
                return null;
            }
            if (old == null) {
                regions.put(e.getKey(), m);
                continue;
            }
            if (!(old instanceof Map)) {
                return null;
            }
            Map<String, Object> o = (Map<String, Object>) old;
            ChunkMap patch = new ChunkMap();
            Map<String, Object> mRest = m;
            Map<String, Object> oRest = o;
            if (m instanceof ChunkMap && o instanceof ChunkMap) {
                patch.putChunkChanges((ChunkMap) o, (ChunkMap) m, Manifests::jsonEquals);
                mRest = ((ChunkMap) m).extras();
                oRest = ((ChunkMap) o).extras();
            }
            for (Map.Entry<String, Object> k : mRest.entrySet()) {
                if (!oRest.containsKey(k.getKey()) || !jsonEquals(oRest.get(k.getKey()), k.getValue())) {
                    patch.put(k.getKey(), k.getValue());
                }
            }
            for (String k : oRest.keySet()) {
                if (!mRest.containsKey(k)) {
                    patch.put(k, null);
                }
            }
            patch.trim();
            if (!patch.isEmpty()) {
                regions.put(e.getKey(), patch);
            }
        }
        for (String k : baseRegions.keySet()) {
            if (!nextRegions.containsKey(k)) {
                regions.put(k, null);
            }
        }
        Map<String, Object> baseFiles = section(base, "other_files");
        Map<String, Object> nextFiles = section(next, "other_files");
        Map<String, Object> files = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : nextFiles.entrySet()) {
            if (e.getValue() == null) {
                return null;
            }
            if (!baseFiles.containsKey(e.getKey()) || !jsonEquals(baseFiles.get(e.getKey()), e.getValue())) {
                files.put(e.getKey(), e.getValue());
            }
        }
        for (String k : baseFiles.keySet()) {
            if (!nextFiles.containsKey(k)) {
                files.put(k, null);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("regions", regions);
        out.put("other_files", files);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> payload, String name) {
        Object v = payload.get(name);
        return v instanceof Map ? (Map<String, Object>) v : new LinkedHashMap<>();
    }

    /** JSON value equality (numbers by value, whatever their Java type). */
    @SuppressWarnings("unchecked")
    public static boolean jsonEquals(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) {
            boolean ia = !(a instanceof Double || a instanceof Float);
            boolean ib = !(b instanceof Double || b instanceof Float);
            if (ia && ib) {
                return ((Number) a).longValue() == ((Number) b).longValue();
            }
            return ia == ib && ((Number) a).doubleValue() == ((Number) b).doubleValue();
        }
        if (a instanceof ChunkMap && b instanceof ChunkMap) {
            return ((ChunkMap) a).chunksEqual((ChunkMap) b, Manifests::jsonEquals)
                    && jsonEquals(((ChunkMap) a).extras(), ((ChunkMap) b).extras());
        }
        if (a instanceof Map && b instanceof Map) {
            Map<String, Object> ma = (Map<String, Object>) a;
            Map<String, Object> mb = (Map<String, Object>) b;
            if (ma.size() != mb.size()) {
                return false;
            }
            for (Map.Entry<String, Object> e : ma.entrySet()) {
                if (!mb.containsKey(e.getKey()) || !jsonEquals(e.getValue(), mb.get(e.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof java.util.List && b instanceof java.util.List) {
            java.util.List<Object> la = (java.util.List<Object>) a;
            java.util.List<Object> lb = (java.util.List<Object>) b;
            if (la.size() != lb.size()) {
                return false;
            }
            for (int i = 0; i < la.size(); i++) {
                if (!jsonEquals(la.get(i), lb.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return a == null ? b == null : a.equals(b);
    }

    /**
     * The full payload the next snapshot's delta may name: the given snapshot's own payload
     * if full, or the payload it is based on; null if there is none.
     */
    public static String payloadBaseForNext(BackupStore store, int version) {
        try {
            Map<String, Object> main = loadMain(store, version);
            Object base = main.get("payload_delta_of");
            if (base == null) {
                base = main.get("payload_file");
            }
            return base instanceof String ? (String) base : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Writes a payload, as a delta against baseRelative when that is small enough. Returns
     * the delta base used, or null for a full payload.
     */
    public static String writePayload(BackupStore store, Path path, Map<String, Object> payload, String baseRelative) throws IOException {
        return writePayload(store, path, payload, baseRelative, null);
    }

    /** writePayload, with the base's contents if already read (known: its file must be baseRelative). */
    public static String writePayload(BackupStore store, Path path, Map<String, Object> payload, String baseRelative,
                                      FullPayload known) throws IOException {
        store.durable();
        Object chosen = payload;
        String deltaOf = null;
        if (baseRelative != null) {
            Map<String, Object> base = null;
            if (known != null && baseRelative.equals(known.file)) {
                base = known.payload;
            } else {
                try {
                    base = readGzipJson(store.snapshotsDir.resolve(baseRelative));
                } catch (IOException | RuntimeException e) {
                    base = null;
                }
            }
            if (base != null && !base.containsKey("delta_of")) {
                Map<String, Object> d = delta(base, payload);
                if (d != null) {
                    Map<String, Object> withBase = new LinkedHashMap<>();
                    withBase.put("delta_of", baseRelative);
                    withBase.putAll(d);
                    // Lengths are counted, not written out: the delta is used if under
                    // PAYLOAD_DELTA_MAX_RATIO of the full payload, so the full one is counted
                    // only as far as that decides it.
                    long deltaLength = Json.length(withBase, Long.MAX_VALUE);
                    long limit = (long) Math.floor(deltaLength / PAYLOAD_DELTA_MAX_RATIO);
                    long fullLength = Json.length(payload, limit);
                    if (deltaLength < PAYLOAD_DELTA_MAX_RATIO * fullLength) {
                        chosen = withBase;
                        deltaOf = baseRelative;
                    }
                }
            }
        }
        writeGzip(path, chosen);
        return deltaOf;
    }

    private static void writeGzip(Path path, Object value) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(tmp), 1 << 16)) {
            Json.write(out, value);
        }
        FileOps.replaceDurably(tmp, path);
    }

    /** Loads a manifest with its "regions" and "other_files" sections. */
    public static Map<String, Object> load(BackupStore store, int version) throws IOException {
        return load(store, version, null);
    }

    /** load, and the full payload it read in full if not null (see loadPayload). */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> load(BackupStore store, int version, FullPayload full) throws IOException {
        Map<String, Object> manifest = loadMain(store, version);
        Map<String, Object> p = loadPayload(store.snapshotsDir, text(manifest, "payload_file", version), full);
        Map<String, Object> regions = section(p, "regions", version);
        Map<String, Object> otherFiles = section(p, "other_files", version);
        for (Map.Entry<String, Object> e : regions.entrySet()) {
            String stray = e.getValue() instanceof Map ? ChunkMap.strayKey((Map<?, ?>) e.getValue()) : null;
            if (stray != null) {
                throw new IOException("Snapshot " + version + "'s manifest is damaged: " + e.getKey() + " lists \"" + stray
                        + "\", which is not a chunk");
            }
        }
        manifest.put("regions", regions);
        manifest.put("other_files", otherFiles);
        return manifest;
    }

    /** A manifest's section of paths (empty if absent); IOException if it is not one (damaged). */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> m, String key, int version) throws IOException {
        Object v = m.get(key);
        if (v == null) {
            return new LinkedHashMap<>();
        }
        if (!(v instanceof Map)) {
            throw new IOException("Snapshot " + version + "'s manifest is damaged: its \"" + key + "\" is not a list of paths");
        }
        return (Map<String, Object>) v;
    }

    private static String text(Map<String, Object> m, String key, int version) throws IOException {
        Object v = m.get(key);
        if (!(v instanceof String)) {
            throw new IOException("Snapshot " + version + "'s manifest is damaged: its \"" + key + "\" is not a file name");
        }
        return (String) v;
    }

    /** A payload file (region entries as ChunkMap), read as a stream. */
    public static Map<String, Object> readGzipJson(Path path) throws IOException {
        if (!Files.exists(path)) {
            throw new IOException("Snapshot payload file not found: " + path);
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(path), 1 << 16)) {
            return Json.parsePayload(in);
        } catch (java.nio.file.NoSuchFileException | java.nio.file.AccessDeniedException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IOException("Snapshot payload " + path.getFileName() + " is damaged: " + e.getMessage(), e);
        }
    }

    public static long writeGzipJson(Path path, Object value) throws IOException {
        writeGzip(path, value);
        return Files.size(path);
    }

    /**
     * Refuses a store key that would lead outside the folder it is restored into (an
     * absolute path, a drive, or a ".." part): a store from someone else must not write
     * anywhere but the restore's target.
     */
    public static void checkSafeKey(String key) throws IOException {
        String k = key.replace('\\', '/');
        boolean unsafe = k.isEmpty() || k.startsWith("/") || (k.length() > 1 && k.charAt(1) == ':');
        for (String part : k.split("/")) {
            unsafe |= part.equals("..");
        }
        if (unsafe) {
            throw new IOException("The snapshot names a path outside the world folder, refusing to restore it: " + key);
        }
    }

    /** Writes a manifest's main JSON file (compact: listing reads every one of them). */
    public static long writeJson(Path path, Object value) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            Json.write(out, value);
        }
        FileOps.replaceDurably(tmp, path);
        return Files.size(path);
    }
}
