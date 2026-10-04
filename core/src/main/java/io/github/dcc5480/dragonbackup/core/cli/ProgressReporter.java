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
 * Progress JSON file the mods poll while a command runs (same fields as the Python
 * engine). Updates are merged under a lock file and written at most every 2 seconds or
 * 32 steps, so several processes (world and environment) can report into one file.
 */
final class ProgressReporter {
    private static final long WRITE_INTERVAL_NANOS = 2_000_000_000L;
    private static final int WRITE_GRANULARITY = 32;
    private static final String[] COMPLETED_KEYS = {
            "backup_non_region_completed", "backup_region_completed", "validation_non_region_completed",
            "validation_region_completed", "restore_non_region_completed", "restore_region_completed"};

    private final Path path;
    private final Map<String, Long> pending = new LinkedHashMap<>();
    private int pendingUpdates;
    private long lastWrite;

    ProgressReporter(Path path) {
        this.path = path.toAbsolutePath().normalize();
        for (String k : COMPLETED_KEYS) {
            pending.put(k, 0L);
        }
    }

    private static Map<String, Object> defaults() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("phase", null);
        for (String prefix : new String[]{"backup", "validation", "restore"}) {
            m.put(prefix + "_non_region_total", -1L);
            m.put(prefix + "_non_region_completed", 0L);
            m.put(prefix + "_region_total", -1L);
            m.put(prefix + "_region_completed", 0L);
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
        locked(s -> {
            s.put("phase", phase);
            return true;
        });
    }

    void addTotals(String prefix, long nonRegion, long region) {
        locked(s -> {
            s.put(prefix + "_non_region_total", Math.max(0, num(s, prefix + "_non_region_total", -1)) + Math.max(0, nonRegion));
            s.put(prefix + "_region_total", Math.max(0, num(s, prefix + "_region_total", -1)) + Math.max(0, region));
            s.put(prefix + "_non_region_completed", Math.max(0, num(s, prefix + "_non_region_completed", 0)));
            s.put(prefix + "_region_completed", Math.max(0, num(s, prefix + "_region_completed", 0)));
            return true;
        });
    }

    void ensureRestoreTotals(long nonRegion, long region) {
        locked(s -> {
            if (num(s, "restore_non_region_total", -1) >= 0 && num(s, "restore_region_total", -1) >= 0) {
                return false;
            }
            s.put("restore_non_region_total", Math.max(0, nonRegion));
            s.put("restore_non_region_completed", 0L);
            s.put("restore_region_total", Math.max(0, region));
            s.put("restore_region_completed", 0L);
            return true;
        });
    }

    synchronized void advance(String key) {
        pending.put(key, pending.get(key) + 1);
        pendingUpdates++;
        flush(false);
    }

    synchronized void flush(boolean force) {
        long now = System.nanoTime();
        if (!force && pendingUpdates < WRITE_GRANULARITY && now - lastWrite < WRITE_INTERVAL_NANOS) {
            return;
        }
        boolean any = false;
        for (long v : pending.values()) {
            any |= v != 0;
        }
        if (any) {
            Map<String, Long> snapshot = new LinkedHashMap<>(pending);
            locked(s -> {
                for (Map.Entry<String, Long> e : snapshot.entrySet()) {
                    if (e.getValue() != 0) {
                        s.put(e.getKey(), Math.max(0, num(s, e.getKey(), 0)) + e.getValue());
                    }
                }
                return true;
            });
            for (String k : COMPLETED_KEYS) {
                pending.put(k, 0L);
            }
        }
        pendingUpdates = 0;
        lastWrite = now;
    }
}
