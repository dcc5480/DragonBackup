package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Map;

/**
 * How much a snapshot added to its store, from the sizes its stats record: its chunks, files
 * and manifest, in the main section and in the private one.
 */
final class AddedSize {
    private static final String[] SIZES = {"added_chunks_size", "updated_chunks_size", "diff_chunks_size", "added_files_size",
            "updated_files_size", "new_files_size", "diff_files_size", "manifest_size"};

    private AddedSize() {
    }

    /** What the snapshot added to both sections. */
    static long total(BackupStore store, Map<String, Object> manifest) {
        return inSection(stats(manifest)) + inSection(privateStats(store, manifest, null));
    }

    /** What one section's snapshot added to it, from that snapshot's stats. */
    static long inSection(Map<?, ?> stats) {
        long total = 0;
        for (String key : SIZES) {
            total += number(stats, key);
        }
        return total;
    }

    /** How much more the section would have taken with diffs off: its diffs as stored whole (as the snapshot recorded them). */
    static long savedByDiffs(Map<?, ?> stats) {
        long saved = 0;
        for (String kind : new String[]{"diff_chunks", "diff_files"}) {
            if (stats.containsKey(kind + "_whole_size")) {
                saved += number(stats, kind + "_whole_size") - number(stats, kind + "_size");
            }
        }
        return saved;
    }

    static Map<?, ?> stats(Map<String, Object> manifest) {
        return manifest.get("stats") instanceof Map ? (Map<?, ?>) manifest.get("stats") : Collections.emptyMap();
    }

    /**
     * The stats of the private section's snapshot made with this one. Empty if there is none:
     * no private files, a store shared without its private section, or a chunk range backup
     * that names an earlier snapshot's private section, which added nothing. Opened keeps the
     * private stores it opens, by path, for the caller to close with close() (null: closed at once).
     */
    static Map<?, ?> privateStats(BackupStore store, Map<String, Object> manifest, Map<String, BackupStore> opened) {
        Object meta = manifest.get("metadata");
        Object named = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
        Object version = manifest.get("version");
        if (!(named instanceof Number) || !(version instanceof Number) || ((Number) named).intValue() != ((Number) version).intValue()) {
            return Collections.emptyMap();
        }
        String path = PrivateData.store(store.root).toString();
        BackupStore priv = null;
        try {
            if (opened != null && opened.containsKey(path)) {
                priv = opened.get(path);
            } else {
                priv = Files.isDirectory(PrivateData.store(store.root)) ? PrivateData.openReadOnly(store) : null;
            }
            return priv == null ? Collections.emptyMap() : stats(Manifests.loadMain(priv, ((Number) named).intValue()));
        } catch (IOException | RuntimeException e) {
            Log.warning("The size that snapshot " + version + " added leaves out its private section, which cannot be read: "
                    + e.getMessage());
            return Collections.emptyMap();
        } finally {
            if (opened != null) {
                opened.put(path, priv);
            } else if (priv != null) {
                priv.close();
            }
        }
    }

    /** Closes the stores privateStats (or a caller) opened; the map may hold nulls for those that could not be. */
    static void close(Map<String, BackupStore> opened) {
        for (BackupStore store : opened.values()) {
            if (store != null) {
                store.close();
            }
        }
    }

    private static long number(Map<?, ?> stats, String key) {
        return stats.get(key) instanceof Number ? ((Number) stats.get(key)).longValue() : 0;
    }
}
