package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.util.ChunkMap;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Backups cut off before their snapshot was written (a crash, a kill, a power cut). A backup
 * records the snapshot it writes in store_meta (WRITING_KEY: its manifest's first part, with
 * its first rows, so in the same commit and no extra one), and nothing clears it: the next
 * backup finds it, and if no snapshot has that number, the rows written under it belong to
 * none. By default they are deleted ({@link #settle}); with keep (the mods' keepCutOffBackups,
 * backup --keep-cut-off) they become a partial snapshot (Manifests.PARTIAL_KEY, "Partial:
 * cut-off backup"): the snapshot before it, with what the backup wrote in place, as a chunk
 * range backup is built. What the backup did not reach is listed as before; what it would
 * have marked removed is not known, so nothing is. Restores refuse it unless asked, as any
 * partial snapshot.
 *
 * <p>A backup takes the private section first, under the same number: cut off during the main
 * section, its private snapshot is whole, and the partial snapshot names it; cut off during the
 * private section, nothing of the main section was written, and those rows are deleted.
 */
public final class CutOffBackups {
    /** store_meta: the snapshot a backup is writing (JSON: its manifest without regions and files). */
    static final String WRITING_KEY = "writing_snapshot";

    private CutOffBackups() {
    }

    /** What a backup records as it starts writing (SnapshotCreator.markWriting). */
    static String marker(Map<String, Object> manifest) {
        Map<String, Object> m = new LinkedHashMap<>(manifest);
        m.remove(Manifests.EMPTY_DIRS_KEY);
        return Json.write(m, false);
    }

    /**
     * Before a backup: a snapshot an earlier backup was writing and never finished is deleted
     * (its rows), or with keep made a partial snapshot. Returns that snapshot's number if
     * kept, else null.
     */
    @SuppressWarnings("unchecked")
    static Integer settle(BackupStore store, boolean keep) throws IOException {
        String marker = store.meta(WRITING_KEY);
        if (marker == null) {
            return null;
        }
        Map<String, Object> head;
        try {
            head = (Map<String, Object>) Json.parse(marker);
        } catch (IOException | RuntimeException e) {
            head = null;  // unreadable: nothing to keep
        }
        Object v = head != null ? head.get("version") : null;
        Integer kept = null;
        if (v instanceof Number && !store.manifestFiles().containsKey(((Number) v).intValue())) {
            int version = ((Number) v).intValue();
            if (store.heldSnapshots().contains(version)) {
                // It was written, and its manifest has gone missing since: not cut off, and its rows stay.
                Log.warning("Snapshot " + version + "'s manifest is missing, but the snapshot was written: its rows are kept");
            } else if (keep) {
                kept = fromRows(store, version, head, "cut-off backup");
            } else {
                long n = store.deleteVersionRows(version);
                if (n > 0) {
                    boolean privateSection = io.github.dcc5480.dragonbackup.core.store.PrivateData.isPrivateStore(store.root);
                    Log.info("A backup was cut off before snapshot " + version + " was written: " + n + " row(s) it wrote"
                            + (privateSection ? " in its private section" : "") + " deleted"
                            + (privateSection ? "" : " (keepCutOffBackups keeps them as a partial snapshot)"));
                }
            }
        }
        store.setMeta(WRITING_KEY, null);
        store.flush();
        return kept;
    }

    /**
     * A partial snapshot under version from what the store holds: the snapshot before it, with
     * what was stored under its number in place (Manifests.PARTIAL_KEY, reason as given: a
     * cut-off backup, or one whose manifest and payload were lost, SnapshotRebuild). head: its
     * manifest without regions and files, as far as known. Returns version.
     */
    @SuppressWarnings("unchecked")
    static int fromRows(BackupStore store, int version, Map<String, Object> head, String reason) throws IOException {
        Integer prevVersion = store.manifestFiles().lowerKey(version);
        Map<String, Object> prev = prevVersion != null ? Manifests.load(store, prevVersion) : null;
        Map<String, Object> regions = new LinkedHashMap<>();
        Map<String, Object> files = new LinkedHashMap<>();
        Map<String, String> keyOfRows = new HashMap<>();
        if (prev != null) {
            regions.putAll((Map<String, Object>) prev.get("regions"));
            files.putAll((Map<String, Object>) prev.get("other_files"));
            for (Map.Entry<String, Object> e : regions.entrySet()) {
                keyOfRows.putIfAbsent(Manifests.rowsRegion(e.getKey(), e.getValue()), e.getKey());
            }
        }
        Map<String, Map<String, Object>> changed = new LinkedHashMap<>();
        long[] counts = new long[2];
        String fresh = "#" + version;
        store.versionRows(version, new BackupStore.VersionRowVisitor() {
            /** The entry for the region file stored as rows (a copy of the snapshot before's, its whole-file values gone). */
            private Map<String, Object> entry(String rows) {
                String key = keyOfRows.getOrDefault(rows, rows.endsWith(fresh) ? rows.substring(0, rows.length() - fresh.length()) : rows);
                return changed.computeIfAbsent(key, k -> {
                    Object before = regions.get(k);
                    Map<String, Object> e = before instanceof Map ? new ChunkMap((Map<String, Object>) before) : new ChunkMap();
                    for (String drop : new String[]{Manifests.FILE_XXH3_KEY, Manifests.FILE_SIZE_KEY, Manifests.FILE_HASH_KEY,
                            Manifests.REGION_MTIME_KEY, Manifests.REGION_SAMPLE_KEY, Manifests.EMPTY_KEY, Manifests.ERROR_KEY}) {
                        e.remove(drop);
                    }
                    if (!rows.equals(k)) {
                        e.put(Manifests.ROWS_KEY, rows);
                    }
                    return e;
                });
            }

            @Override
            public void chunk(String region, int cx, int cz, boolean isDiff, byte[] head) throws IOException {
                Object ref = (long) version;
                if (isDiff) {
                    Integer base = DiffCodec.baseVersion(head);
                    if (base == null) {
                        return;  // names no base version (damaged): left as before
                    }
                    ref = "D:" + version + ":" + base;
                }
                entry(region).put(cx + "," + cz, ref);
                counts[0]++;
            }

            @Override
            public void file(String path, boolean isDiff, byte[] head) {
                Object ref = (long) version;
                if (isDiff) {
                    try {
                        Integer base = FileEncoding.isAppend(head) ? Integer.valueOf(FileEncoding.appendBase(head)) : DiffCodec.baseVersion(head);
                        if (base == null) {
                            return;
                        }
                        ref = "D:" + version + ":" + base;
                    } catch (IOException e) {
                        return;  // damaged: left as before
                    }
                }
                Object before = files.get(path);
                Object mode = before instanceof Map ? ((Map<?, ?>) before).get("mode") : null;
                files.put(path, Manifests.fileEntry(ref, mode instanceof Number ? ((Number) mode).intValue() : null));
                counts[1]++;
            }

            @Override
            public void regionRow(String table, String region, byte[] data) {
                Map<String, Object> e = entry(region);
                if (table.equals("region_timestamps")) {
                    e.put(Manifests.TIMESTAMPS_KEY, (long) version);
                    return;
                }
                Map<String, Object> vol = new HashMap<>();
                if (e.get(Manifests.VOLATILE_KEY) instanceof Map) {
                    vol.putAll((Map<String, Object>) e.get(Manifests.VOLATILE_KEY));
                }
                try {
                    for (int index : VolatileFields.decodeRow(data).keySet()) {
                        vol.put((index & 31) + "," + (index >> 5), (long) version);
                    }
                } catch (IOException | RuntimeException ex) {
                    return;  // damaged: verify names it
                }
                e.put(Manifests.VOLATILE_KEY, new ChunkMap(vol).trim());
            }
        });
        for (Map.Entry<String, Map<String, Object>> e : changed.entrySet()) {
            regions.put(e.getKey(), e.getValue() instanceof ChunkMap ? ((ChunkMap) e.getValue()).trim() : e.getValue());
        }

        Map<String, Object> manifest = new LinkedHashMap<>(head);
        manifest.put("version", (long) version);
        Object name = manifest.get("name");
        manifest.put("name", "Partial: " + reason);
        Map<String, Object> meta = manifest.get("metadata") instanceof Map
                ? new LinkedHashMap<>((Map<String, Object>) manifest.get("metadata")) : new LinkedHashMap<>();
        Map<String, Object> partial = new LinkedHashMap<>();
        partial.put("reason", reason);
        partial.put("name", name);
        partial.put("chunks_written", counts[0]);
        partial.put("files_written", counts[1]);
        partial.put("listed_as_before_from", prevVersion == null ? null : (long) (int) prevVersion);
        meta.put(Manifests.PARTIAL_KEY, partial);
        // Its private section: whole if the cut came after it (a snapshot under this number), else the one before's.
        Path privateStore = io.github.dcc5480.dragonbackup.core.store.PrivateData.store(store.root);
        boolean privateWhole = false;
        if (Files.isDirectory(privateStore)) {
            try (BackupStore priv = io.github.dcc5480.dragonbackup.core.store.PrivateData.openReadOnly(store)) {
                privateWhole = priv.manifestFiles().containsKey(version);
            }
        }
        Object prevPrivate = prev == null || !(prev.get("metadata") instanceof Map) ? null
                : ((Map<?, ?>) prev.get("metadata")).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY);
        if (privateWhole) {
            meta.put(SnapshotCreator.PRIVATE_SNAPSHOT_KEY, (long) version);
        } else if (prevPrivate != null) {
            meta.put(SnapshotCreator.PRIVATE_SNAPSHOT_KEY, prevPrivate);
        } else {
            meta.remove(SnapshotCreator.PRIVATE_SNAPSHOT_KEY);
        }
        manifest.put("metadata", meta);
        if (prev != null && prev.get(Manifests.EMPTY_DIRS_KEY) != null) {
            manifest.put(Manifests.EMPTY_DIRS_KEY, prev.get(Manifests.EMPTY_DIRS_KEY));
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total_chunks", 0L);
        stats.put("total_files", (long) files.size());
        manifest.put("stats", stats);

        Path manifestPath = store.newManifestPath(version);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("regions", regions);
        payload.put("other_files", files);
        Path payloadPath = store.payloadPath(manifestPath);
        String base = prevVersion != null ? Manifests.payloadBaseForNext(store, prevVersion) : null;
        String deltaOf = Manifests.writePayload(store, payloadPath, payload, base, new Manifests.FullPayload());
        manifest.put("payload_file", store.snapshotsDir.relativize(payloadPath).toString().replace('\\', '/'));
        manifest.put("payload_format", "json.gz");
        if (deltaOf != null) {
            manifest.put("payload_delta_of", deltaOf);
        }
        manifest.put("regions_count", (long) regions.size());
        manifest.put("other_files_count", (long) files.size());
        Manifests.writeMain(store, manifestPath, manifest);
        store.holdSnapshots(java.util.Collections.singleton(version));
        store.flush();
        Log.info("Snapshot " + version + " (" + reason + ") kept as a partial snapshot (" + counts[0] + " chunk(s) and " + counts[1]
                + " file(s) stored under its number, the rest as in snapshot " + prevVersion + ")");
        return version;
    }
}
