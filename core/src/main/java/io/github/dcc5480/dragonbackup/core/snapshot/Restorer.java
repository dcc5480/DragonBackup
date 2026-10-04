package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.io.RegionWriter;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Restores a snapshot into a directory (port of restore_snapshot_v2). */
public final class Restorer {
    /** Outcome counts. */
    public static final class Result {
        public final AtomicLong chunksRestored = new AtomicLong();
        public final AtomicLong chunksFailed = new AtomicLong();
        public final AtomicLong filesRestored = new AtomicLong();
        public final AtomicLong filesFailed = new AtomicLong();
        public final List<String> errors = Collections.synchronizedList(new ArrayList<>());

        public boolean ok() {
            return chunksFailed.get() == 0 && filesFailed.get() == 0;
        }
    }

    private final BackupStore store;
    private final int threads;
    private final Consumer<String> log;
    private final List<BackupStore> readers = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<BackupStore> reader = new ThreadLocal<>();
    public Runnable onRegionProcessed;
    public Runnable onFileProcessed;

    public Restorer(BackupStore store, int threads, Consumer<String> log) {
        this.store = store;
        this.threads = Math.max(1, threads);
        this.log = log == null ? s -> { } : log;
    }

    private BackupStore reader() throws IOException {
        BackupStore r = reader.get();
        if (r == null) {
            r = store.openReader();
            reader.set(r);
            readers.add(r);
        }
        return r;
    }

    @SuppressWarnings("unchecked")
    public Result restore(int version, Path output, List<String> onlyRegions) throws IOException {
        Map<String, Object> manifest = Manifests.load(store, version);
        Files.createDirectories(output);
        Map<String, Object> regions = new TreeMap<>((Map<String, Object>) manifest.get("regions"));
        if (onlyRegions != null) {
            regions.keySet().retainAll(onlyRegions);
        }
        Map<String, Object> files = new TreeMap<>((Map<String, Object>) manifest.get("other_files"));
        Result result = new Result();
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "dragonbackup-restore");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Map.Entry<String, Object> e : regions.entrySet()) {
                futures.add(pool.submit(() -> {
                    restoreRegion(e.getKey(), e.getValue(), output, result);
                    if (onRegionProcessed != null) {
                        onRegionProcessed.run();
                    }
                    return null;
                }));
            }
            for (Map.Entry<String, Object> e : files.entrySet()) {
                futures.add(pool.submit(() -> {
                    Object info = e.getValue();
                    if (!(info instanceof Map && ((Map<?, ?>) info).containsKey(Manifests.ERROR_KEY))) {
                        if (restoreFile(reader(), e.getKey(), info, output.resolve(e.getKey()), result)) {
                            result.filesRestored.incrementAndGet();
                        } else {
                            result.filesFailed.incrementAndGet();
                        }
                    }
                    if (onFileProcessed != null) {
                        onFileProcessed.run();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Restore interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Restore failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
            closeReaders();
        }
        return result;
    }

    private void closeReaders() {
        synchronized (readers) {
            for (BackupStore r : readers) {
                try {
                    r.close();
                } catch (RuntimeException ignored) {
                    // read-only
                }
            }
            readers.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private void restoreRegion(String key, Object entryObj, Path output, Result result) {
        if (!(entryObj instanceof Map)) {
            return;
        }
        Map<String, Object> entry = (Map<String, Object>) entryObj;
        if (entry.containsKey(Manifests.ERROR_KEY)) {
            log.accept("Skipping " + key + " (error in snapshot)");
            return;
        }
        Path regionPath = output.resolve(key);
        try {
            BackupStore reader = reader();
            RegionWriter writer = new RegionWriter();
            ChunkFinisher finisher = new ChunkFinisher(reader, key, entry);
            byte[] table = null;
            Object tsRef = entry.get(Manifests.TIMESTAMPS_KEY);
            if (tsRef instanceof Long) {
                table = reader.getTimestamps(key, (int) (long) (Long) tsRef);
            }
            for (Map.Entry<String, Object> c : entry.entrySet()) {
                String coord = c.getKey();
                if (coord.startsWith("_")) {
                    continue;
                }
                Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
                if (ref.removed) {
                    continue;
                }
                int comma = coord.indexOf(',');
                int x = Integer.parseInt(coord.substring(0, comma).trim());
                int z = Integer.parseInt(coord.substring(comma + 1).trim());
                if (ref.version == null) {
                    result.chunksFailed.incrementAndGet();
                    result.errors.add("chunk " + key + ":" + coord + ": invalid reference");
                    continue;
                }
                byte[] blob;
                try {
                    blob = Chains.chunkBlob(reader, key, x, z, ref.version);
                    if (blob == null) {
                        result.errors.add("chunk " + key + ":" + coord + " v" + ref.version + ": missing from the store or its diff chain is broken");
                    } else {
                        ChunkFinisher.Finished finished = finisher.finish(coord, blob);
                        blob = finished.blob;
                        if (finished.mcc != null) {
                            Path mcc = ChunkRestorer.externalChunkPath(regionPath, x, z);
                            Files.createDirectories(mcc.toAbsolutePath().getParent());
                            Files.write(mcc, finished.mcc);
                        }
                    }
                } catch (Exception | StackOverflowError e) {
                    blob = null;
                    result.errors.add("chunk " + key + ":" + coord + " v" + ref.version + ": " + message(e));
                }
                if (blob == null) {
                    result.chunksFailed.incrementAndGet();
                    continue;
                }
                int ts = 0;
                if (table != null) {
                    int i = ((x & 31) + (z & 31) * 32) * 4;
                    ts = ((table[i] & 0xFF) << 24) | ((table[i + 1] & 0xFF) << 16) | ((table[i + 2] & 0xFF) << 8) | (table[i + 3] & 0xFF);
                }
                writer.addChunk(x, z, blob, ts);
                result.chunksRestored.incrementAndGet();
            }
            if (writer.chunkCount() == 0) {
                if (Boolean.TRUE.equals(entry.get(Manifests.EMPTY_KEY))) {
                    Files.createDirectories(regionPath.toAbsolutePath().getParent());
                    Object size = entry.get(Manifests.FILE_SIZE_KEY);
                    if (size instanceof Long && (Long) size == 0) {
                        Files.write(regionPath, new byte[0]);
                    } else {
                        if (table != null) {
                            writer.setTimestampTable(table);
                        }
                        writer.write(regionPath);
                    }
                }
                return;
            }
            if (table != null) {
                writer.setTimestampTable(table);
            }
            writer.write(regionPath);
        } catch (Exception e) {
            result.chunksFailed.addAndGet(Math.max(1, entry.size()));
            result.errors.add("region " + key + ": " + message(e));
        }
    }

    /** An exception's message without the class name when it has one. */
    static String message(Throwable e) {
        return e.getMessage() != null && e instanceof java.io.IOException ? e.getMessage() : e.toString();
    }

    /** Restores one file entry; true on success (removed entries count as success). */
    public static boolean restoreFile(BackupStore reader, String key, Object info, Path dest, Result result) {
        Manifests.Ref ref = Manifests.parseFileRef(info);
        if (ref.removed) {
            return true;
        }
        if (ref.version == null) {
            if (result != null) {
                result.errors.add("file " + key + ": invalid reference");
            }
            return false;
        }
        try {
            byte[] data = ref.isDiff ? Chains.fileData(reader, key, ref.version) : rowData(reader, key, ref.version);
            if (data == null) {
                if (result != null) {
                    result.errors.add("file " + key + " v" + ref.version + ": missing from the store or its diff chain is broken");
                }
                return false;
            }
            Files.createDirectories(dest.toAbsolutePath().getParent());
            Files.write(dest, data);
            applyMode(dest, ref.mode);
            return true;
        } catch (Exception | StackOverflowError e) {
            if (result != null) {
                result.errors.add("file " + key + " v" + ref.version + ": " + message(e));
            }
            return false;
        }
    }

    private static byte[] rowData(BackupStore reader, String key, int version) {
        BackupStore.Row row = reader.getFile(key, version);
        return row == null ? null : row.data;
    }

    static void applyMode(Path path, Integer mode) {
        if (mode == null) {
            return;
        }
        try {
            Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
            PosixFilePermission[] order = {
                    PosixFilePermission.OTHERS_EXECUTE, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_READ,
                    PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_READ,
            };
            for (int bit = 0; bit < 9; bit++) {
                if ((mode & (1 << bit)) != 0) {
                    perms.add(order[bit]);
                }
            }
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException e) {
            try {
                DosFileAttributeView dos = Files.getFileAttributeView(path, DosFileAttributeView.class);
                if (dos != null) {
                    dos.setReadOnly((mode & 0200) == 0);
                }
            } catch (IOException ignored) {
                // best effort on non-POSIX file systems
            }
        } catch (IOException ignored) {
            // best effort
        }
    }
}
