package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A slice of a store's stored data checked as verify --deep checks it, without manifests:
 * every stored version of some region files and files, each chunk and file version rebuilt
 * through its diff chain and checked against the hash recorded with it, and each region's
 * timestamp tables and re-saved chunks' rows read. Given a reference (the store a mirror
 * mirrors), each key's index is compared with the reference's too (BackupStore.versionKeys):
 * every version the reference holds must be there, which finds rows that are missing
 * (nothing else would: the rebuild checks only the rows there). Keys are {@link #REGION} + a region's path and {@link #FILE}
 * + a file's key, as stored; regions first, each kind by path. A mirror's rolling check
 * (cli.MirrorCheck) and the store's own (cli.StoreCheck) go through them a slice at a time.
 */
public final class RollingCheck {
    public static final String REGION = "r:";
    public static final String FILE = "f:";

    /** Regions first, then files; each by path. */
    public static final Comparator<String> ORDER = Comparator.<String>comparingInt(k -> k.startsWith(REGION) ? 0 : 1)
            .thenComparing(k -> k.substring(2));

    /** What a slice checked and found. */
    public static final class Slice {
        /** The keys checked in order, rechecks first. */
        public final List<String> keys = new ArrayList<>();
        /** Their stored bytes (BackupStore.storedBytes), rechecks left out. */
        public long bytes;
        /** The last key it checked after the cursor (not a recheck), or null if none. */
        public String last;
        /** The slice went through the last key. */
        public boolean reachedEnd;
        /** One line per stored version that fails. */
        public final List<String> problems = Collections.synchronizedList(new ArrayList<>());
        /** The keys those are in. */
        public final List<String> damagedKeys = new ArrayList<>();
        /** Every version that failed, as {@link #problemIn} takes it. */
        public final List<String[]> refs = Collections.synchronizedList(new ArrayList<>());
        /** The first version that failed, to check in another store (see {@link #problemIn}): null if none. */
        public volatile String[] first;
    }

    private RollingCheck() {
    }

    /** Every key of the store and of the reference (if not null), in check order. */
    public static List<String> keys(BackupStore store, BackupStore reference) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (BackupStore s : reference == null ? new BackupStore[]{store} : new BackupStore[]{store, reference}) {
            for (String region : s.regionPathList()) {
                out.add(REGION + region);
            }
            for (String file : s.filePathList()) {
                out.add(FILE + file);
            }
        }
        List<String> sorted = new ArrayList<>(out);
        sorted.sort(ORDER);
        return sorted;
    }

    /**
     * Checks recheck's keys (those still in the store), then the keys after after (from the
     * first if null) until their stored bytes reach budget or the keys end: at least one if
     * budget is above 0, none if not. reference: the store whose index each key's is compared
     * with, or null; upTo: the reference's rows to compare (BackupStore.versionKeys).
     */
    public static Slice check(BackupStore store, BackupStore reference, Map<String, Long> upTo, List<String> keys, String after,
                              double budget, Collection<String> recheck, int threads) throws IOException {
        Slice slice = new Slice();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads), r -> {
            Thread t = new Thread(r, "dragonbackup-mirror-check");
            t.setDaemon(true);
            return t;
        });
        List<BackupStore> readers = Collections.synchronizedList(new ArrayList<>());
        ThreadLocal<BackupStore> reader = new ThreadLocal<>();
        Reader own = () -> {
            BackupStore r = reader.get();
            if (r == null) {
                r = store.openReader();
                reader.set(r);
                readers.add(r);
            }
            return r;
        };
        try {
            for (String key : recheck) {
                if (Collections.binarySearch(keys, key, ORDER) >= 0) {
                    checkKey(store, reference, upTo, own, pool, threads, key, slice);
                    slice.keys.add(key);
                }
            }
            int i = after == null ? 0 : Collections.binarySearch(keys, after, ORDER);
            if (after != null) {
                i = i >= 0 ? i + 1 : -i - 1;
            }
            while (i < keys.size() && slice.bytes < budget) {
                String key = keys.get(i++);
                checkKey(store, reference, upTo, own, pool, threads, key, slice);
                slice.keys.add(key);
                slice.last = key;
                slice.bytes += store.storedBytes(key.substring(2), key.startsWith(REGION));
            }
            slice.reachedEnd = i >= keys.size();
            return slice;
        } finally {
            pool.shutdownNow();
            synchronized (readers) {
                for (BackupStore r : readers) {
                    try {
                        r.close();
                    } catch (RuntimeException ignored) {
                        // read-only
                    }
                }
            }
        }
    }

    private interface Reader {
        BackupStore get() throws IOException;
    }

    private interface Task {
        void run(BackupStore reader) throws IOException;
    }

    /**
     * One key's versions, spread over the pool (a region's chunk versions in a batch per
     * thread, each file version on its own), and its index compared with the reference's.
     */
    private static void checkKey(BackupStore store, BackupStore reference, Map<String, Long> upTo, Reader reader, ExecutorService pool, int threads, String key,
                                 Slice slice) throws IOException {
        String path = key.substring(2);
        int before = slice.problems.size();
        if (reference != null) {
            boolean region = key.startsWith(REGION);
            java.util.Set<String> ours = store.versionKeys(path, region, null);
            List<String> theirs = new ArrayList<>(reference.versionKeys(path, region, upTo));
            Collections.sort(theirs);
            for (String ref : theirs) {
                if (!ours.contains(ref)) {
                    String[] parts = ref.split("\0", -1);
                    fail(slice, describe(parts) + ": missing (the store has it)", parts);
                }
            }
        }
        List<Task> tasks = new ArrayList<>();
        if (key.startsWith(REGION)) {
            // The region's chunk versions in as many batches as threads.
            List<int[]> versions = store.chunkVersions(path);
            int batches = Math.max(1, Math.min(threads, versions.size() / 64));
            for (int b = 0; b < batches; b++) {
                List<int[]> batch = versions.subList(versions.size() * b / batches, versions.size() * (b + 1) / batches);
                tasks.add(r -> {
                    for (int[] v : batch) {
                        String problem = Verifier.chunkVersionProblem(r, path, v[0], v[1], v[2]);
                        if (problem != null) {
                            fail(slice, "chunk " + path + ":" + v[0] + "," + v[1] + " v" + v[2] + ": " + problem,
                                    new String[]{"chunk", path, String.valueOf(v[0]), String.valueOf(v[1]), String.valueOf(v[2])});
                        }
                    }
                });
            }
            for (String table : new String[]{"region_timestamps", "chunk_volatile"}) {
                List<Integer> rows = store.regionRowVersions(path, table);
                tasks.add(r -> {
                    for (int v : rows) {
                        String problem = regionRowProblem(r, table, path, v);
                        if (problem != null) {
                            fail(slice, path + ": " + problem, new String[]{table, path, String.valueOf(v)});
                        }
                    }
                });
            }
        } else {
            for (int[] row : store.fileRows(path)) {
                int v = row[0];
                tasks.add(r -> {
                    String problem = Verifier.fileVersionProblem(r, path, v);
                    if (problem != null) {
                        fail(slice, "file " + path + " v" + v + ": " + problem, new String[]{"file", path, String.valueOf(v)});
                    }
                });
            }
        }
        List<Future<?>> futures = new ArrayList<>();
        for (Task task : tasks) {
            futures.add(pool.submit(() -> {
                task.run(reader.get());
                return null;
            }));
        }
        try {
            for (Future<?> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("The check was interrupted", e);
        } catch (ExecutionException e) {
            throw new IOException("The check failed: " + e.getCause(), e.getCause());
        }
        if (slice.problems.size() > before) {
            slice.damagedKeys.add(key);
        }
    }

    /** A version's reference (see {@link #problemIn}) as the problems name it. */
    private static String describe(String[] ref) {
        String v = " v" + ref[ref.length - 1];
        switch (ref[0]) {
            case "chunk":
                return "chunk " + ref[1] + ":" + ref[2] + "," + ref[3] + v;
            case "file":
                return "file " + ref[1] + v;
            default:
                return ref[1] + ": " + (ref[0].equals("region_timestamps") ? "timestamp table" : "re-saved chunks' row") + v;
        }
    }

    private static void fail(Slice slice, String problem, String[] ref) {
        synchronized (slice) {
            slice.problems.add(problem);
            slice.refs.add(ref);
            if (slice.first == null) {
                slice.first = ref;
            }
        }
    }

    /** A timestamp table or re-saved chunks' row that cannot be read (they record no hash); null if it reads. */
    private static String regionRowProblem(BackupStore store, String table, String region, int version) {
        try {
            if (table.equals("region_timestamps")) {
                return store.getTimestamps(region, version) == null ? "timestamp table v" + version + " missing" : null;
            }
            byte[] row = store.getVolatile(region, version);
            if (row == null) {
                return "re-saved chunks' row v" + version + " missing";
            }
            VolatileFields.decodeRow(row);
            return null;
        } catch (IOException | RuntimeException e) {
            return (table.equals("region_timestamps") ? "timestamp table v" : "re-saved chunks' row v") + version + ": " + Restorer.message(e);
        }
    }

    /** What is wrong with the version a slice found failing first (Slice.first) in store: null if it is sound there. */
    public static String problemIn(BackupStore store, String[] ref) {
        int version = Integer.parseInt(ref[ref.length - 1]);
        switch (ref[0]) {
            case "chunk":
                return Verifier.chunkVersionProblem(store, ref[1], Integer.parseInt(ref[2]), Integer.parseInt(ref[3]), version);
            case "file":
                return Verifier.fileVersionProblem(store, ref[1], version);
            default:
                return regionRowProblem(store, ref[0], ref[1], version);
        }
    }
}
