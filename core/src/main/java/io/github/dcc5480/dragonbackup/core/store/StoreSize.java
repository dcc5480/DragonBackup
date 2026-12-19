package io.github.dcc5480.dragonbackup.core.store;

import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * How much room a store takes: the database's pages in use (its free pages left out, as the
 * next backup reuses them), the snapshots' manifests, the store's logs, and its private section
 * the same way. Recorded in each snapshot's stats as "store_total_size" (the store just after
 * that backup) and shown by the mods after a backup and by their info command. Cheap: the
 * database's page counts and a listing of two folders, nothing read row by row.
 */
public final class StoreSize {
    /** The stats key a snapshot records it under. */
    public static final String KEY = "store_total_size";

    private StoreSize() {
    }

    public static long total(BackupStore store) throws IOException {
        long total = store.usedDatabaseBytes() + folderSize(store.snapshotsDir) + Log.storeLogsSize(store.root);
        if (!PrivateData.isPrivateStore(store.root) && Files.isDirectory(PrivateData.store(store.root))) {
            try (BackupStore priv = BackupStore.openReadOnly(PrivateData.store(store.root))) {
                total += total(priv);
            }
        }
        return total;
    }

    static long folderSize(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        long[] total = {0};
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.filter(p -> Files.isRegularFile(p) && !p.getFileName().toString().endsWith(".tmp")).forEach(p -> {
                try {
                    total[0] += Files.size(p);
                } catch (IOException ignored) {
                    // removed while counting
                }
            });
        } catch (IOException | UncheckedIOException ignored) {
            // count what was seen
        }
        return total[0];
    }
}
