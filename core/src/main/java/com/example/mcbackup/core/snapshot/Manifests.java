package com.example.mcbackup.core.snapshot;

import com.example.mcbackup.core.store.BackupStore;
import com.example.mcbackup.core.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
 * {"ref": ..., "mode": permissions}.
 */
public final class Manifests {
    private Manifests() {
    }

    public static final String FILE_HASH_KEY = "_file_hash";
    /** XXH3-64 of the whole region file (hex), written by the Java engine. */
    public static final String FILE_XXH3_KEY = "_file_xxh3";
    public static final String FILE_SIZE_KEY = "_file_size";
    public static final String TIMESTAMPS_KEY = "_ts";
    public static final String EMPTY_KEY = "_empty";
    public static final String ERROR_KEY = "_error";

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

    // ------------------------------------------------------------------------------
    // Loading and writing
    // ------------------------------------------------------------------------------

    public static Map<String, Object> loadMain(BackupStore store, int version) throws IOException {
        Path path = store.manifestPath(version);
        if (path == null) {
            throw new IOException("Snapshot not found: version " + version);
        }
        return Json.parseObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
    }

    /** Loads a manifest with its "regions" and "other_files" sections. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> load(BackupStore store, int version) throws IOException {
        Map<String, Object> manifest = loadMain(store, version);
        Map<String, Object> regions;
        Map<String, Object> otherFiles;
        if (manifest.containsKey("payload_file")) {
            Path payload = store.snapshotsDir.resolve((String) manifest.get("payload_file"));
            Map<String, Object> p = readGzipJson(payload);
            regions = (Map<String, Object>) p.getOrDefault("regions", new LinkedHashMap<>());
            otherFiles = (Map<String, Object>) p.getOrDefault("other_files", new LinkedHashMap<>());
        } else if (manifest.containsKey("regions_file")) {
            Path payload = store.snapshotsDir.resolve((String) manifest.get("regions_file"));
            regions = readGzipJson(payload);
            otherFiles = (Map<String, Object>) manifest.getOrDefault("other_files", new LinkedHashMap<>());
        } else {
            regions = (Map<String, Object>) manifest.getOrDefault("regions", new LinkedHashMap<>());
            otherFiles = (Map<String, Object>) manifest.getOrDefault("other_files", new LinkedHashMap<>());
        }
        manifest.put("regions", normalizeKeys(regions));
        manifest.put("other_files", normalizeKeys(otherFiles));
        return manifest;
    }

    private static Map<String, Object> normalizeKeys(Map<String, Object> m) {
        boolean needed = false;
        for (String k : m.keySet()) {
            if (k.indexOf('\\') >= 0) {
                needed = true;
                break;
            }
        }
        if (!needed) {
            return m;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            out.putIfAbsent(BackupStore.normalizeKey(e.getKey()), e.getValue());
        }
        return out;
    }

    public static Map<String, Object> readGzipJson(Path path) throws IOException {
        if (!Files.exists(path)) {
            throw new IOException("Snapshot payload file not found: " + path);
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(path), 1 << 16)) {
            byte[] data = readAll(in);
            return Json.parseObject(new String(data, StandardCharsets.UTF_8));
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 16);
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static long writeGzipJson(Path path, Object value) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(tmp), 1 << 16)) {
            out.write(Json.write(value, false).getBytes(StandardCharsets.UTF_8));
        }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return Files.size(path);
    }

    public static long writeJson(Path path, Object value) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.write(tmp, Json.write(value, true).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return Files.size(path);
    }
}
