package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What the editing commands share at their end: erasing what was deleted, and compacting. */
final class EditFinish {
    private EditFinish() {
    }

    /**
     * Gives free pages back where the store allows it and empties the write-ahead log; then,
     * with compact, rebuilds the database without its free pages if the disk has room
     * (BackupStore.compact), else adds a warning: the freed space is then reused by later
     * backups, and deleted data was overwritten in any case (secure_delete).
     */
    static void finish(BackupStore store, boolean compact, List<String> warnings, EditProgress progress) throws IOException {
        store.finishErasure();
        if (!compact) {
            return;
        }
        long[] space = store.compactSpace();
        progress.stage("Compacting", 0, space[0]);
        if (!store.compact(progress::bytesDone)) {
            String warning = store.compactRefused() != null
                    ? "Did not compact the store: " + store.compactRefused() + ". Later backups reuse the freed space;"
                    + " what was deleted is overwritten either way."
                    : "Did not compact the store: that needs about " + FileOps.formatBytes(space[0] + space[0] / 10)
                    + " free on its disk, which has " + FileOps.formatBytes(space[1]) + ". Later backups reuse the freed space;"
                    + " what was deleted is overwritten either way.";
            warnings.add(warning);
            Log.warning(warning);
        }
    }

    static long storeSize(BackupStore store) {
        long size = 0;
        for (String name : new String[]{BackupStore.DB_FILENAME, BackupStore.DB_FILENAME + "-wal"}) {
            try {
                size += Files.size(store.root.resolve(name));
            } catch (IOException ignored) {
                // not there
            }
        }
        return size;
    }

    /** Whether the store has manifests from before keys_exact (keys with backslash separators). */
    static boolean legacyKeys(BackupStore store, TreeMap<Integer, Path> manifests) throws IOException {
        for (int v : manifests.keySet()) {
            if (!Boolean.TRUE.equals(Manifests.loadMain(store, v).get("keys_exact"))) {
                return true;
            }
        }
        return false;
    }

    static void put(Map<String, Object> m, Collector.Stats s) {
        m.put("file_versions_deleted", s.fileVersionsDeleted);
        m.put("chunk_versions_deleted", s.chunkVersionsDeleted);
        m.put("region_rows_deleted", s.regionRowsDeleted);
        m.put("parts_deleted", s.partsDeleted);
        m.put("placeholders", s.placeholders);
        m.put("recomputed", s.recomputed);
        m.put("stored_whole", s.storedWhole);
        m.put("stored_whole_first", s.storedWholeFirst);
        m.put("placeholders_failed", s.placeholderFailed);
        m.put("chains_too_long", s.chainTooLong);
    }
}
