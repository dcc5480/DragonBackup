package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Progress JSON file the mods poll while a command runs. Updates are merged under a lock
 * file and written at most every second, so several processes (world and game folder, or
 * a backup and then a restore) can report into one file.
 *
 * <p>Each phase (backup, validation, restore, and the game folder's environment_backup and
 * environment_validation, apart from the world's as their speeds differ) has counts of region
 * files and other files, and work: bytes plus {@link #ITEM_COST} for each file, so that a
 * folder of many small files counts for the time opening them takes. A file a backup's copy
 * left out as unchanged counts as a file only, as it is not read. The mods estimate the time
 * left from the work.
 */
final class ProgressReporter {
    /** Work one file counts for besides its bytes (about the time opening and closing it takes). */
    static final long ITEM_COST = 64 * 1024;
    private static final long WRITE_INTERVAL_NANOS = 1_000_000_000L;
    private static final String[] PHASES = {"backup", "validation", "restore", "environment_backup", "environment_validation"};

    private final Path path;
    /** Completed counts and work not yet written, by key ("backup_region_completed", "backup_work_completed", ...). */
    private final Map<String, Long> pending = new LinkedHashMap<>();
    private long lastWrite = System.nanoTime();

    ProgressReporter(Path path) {
        this.path = path.toAbsolutePath().normalize();
    }

    /** Work for files of these lengths in all. */
    static long work(long items, long bytes) {
        return Math.max(0, bytes) + ITEM_COST * Math.max(0, items);
    }

    private static Map<String, Object> defaults() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("phase", null);
        for (String prefix : PHASES) {
            m.put(prefix + "_non_region_total", -1L);
            m.put(prefix + "_non_region_completed", 0L);
            m.put(prefix + "_region_total", -1L);
            m.put(prefix + "_region_completed", 0L);
            m.put(prefix + "_work_total", -1L);
            m.put(prefix + "_work_completed", 0L);
        }
        m.put("updated_at", Orphans.now());
        return m;
    }

    private interface Update {
        boolean apply(Map<String, Object> state);
    }

    private synchronized void locked(Update update) {
        try {
            Files.createDirectories(path.getParent());
            Path lockPath = path.resolveSibling(path.getFileName() + ".lock");
            try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                Map<String, Object> state = defaults();
                if (Files.exists(path)) {
                    try {
                        state.putAll(FileOps.readJsonObject(path));
                    } catch (IOException | RuntimeException e) {
                        // start from defaults
                    }
                }
                if (update.apply(state)) {
                    state.put("updated_at", Orphans.now());
                    FileOps.writeJsonAtomic(path, state);
                }
            }
        } catch (IOException e) {
            // progress is best effort
        }
    }

    private static long num(Map<String, Object> s, String key, long dflt) {
        Object v = s.get(key);
        return v instanceof Number ? ((Number) v).longValue() : dflt;
    }

    void setPhase(String phase) {
        flush(true);
        locked(s -> {
            s.put("phase", phase);
            return true;
        });
    }

    /** Adds to a phase's totals (several processes or stores add theirs). */
    void addTotals(String prefix, long nonRegion, long region, long work) {
        locked(s -> {
            add(s, prefix + "_non_region_total", nonRegion);
            add(s, prefix + "_region_total", region);
            add(s, prefix + "_work_total", work);
            return true;
        });
    }

    private static void add(Map<String, Object> s, String key, long value) {
        s.put(key, Math.max(0, num(s, key, -1)) + Math.max(0, value));
    }

    /**
     * Sets the restore totals unless the mod already did (it adds those of the world and
     * the game folder it restores before the first restore process starts).
     */
    void ensureRestoreTotals(long nonRegion, long region, long work) {
        locked(s -> {
            if (num(s, "restore_non_region_total", -1) >= 0 && num(s, "restore_region_total", -1) >= 0
                    && num(s, "restore_work_total", -1) >= 0) {
                return false;
            }
            s.put("restore_non_region_total", Math.max(0, nonRegion));
            s.put("restore_non_region_completed", 0L);
            s.put("restore_region_total", Math.max(0, region));
            s.put("restore_region_completed", 0L);
            s.put("restore_work_total", Math.max(0, work));
            s.put("restore_work_completed", 0L);
            return true;
        });
    }

    /** A region file or other file of this many bytes is done. */
    synchronized void advance(String phase, boolean region, long bytes) {
        pending.merge(phase + (region ? "_region_completed" : "_non_region_completed"), 1L, Long::sum);
        pending.merge(phase + "_work_completed", work(1, bytes), Long::sum);
        flush(false);
    }

    synchronized void flush(boolean force) {
        long now = System.nanoTime();
        if (pending.isEmpty() || (!force && now - lastWrite < WRITE_INTERVAL_NANOS)) {
            return;
        }
        Map<String, Long> snapshot = new LinkedHashMap<>(pending);
        pending.clear();
        locked(s -> {
            for (Map.Entry<String, Long> e : snapshot.entrySet()) {
                s.put(e.getKey(), Math.max(0, num(s, e.getKey(), 0)) + e.getValue());
            }
            return true;
        });
        lastWrite = now;
    }
}
