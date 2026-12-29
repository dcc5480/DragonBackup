package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.JarGroups;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Checks that every version a snapshot references exists; with deep=true also rebuilds
 * each one through its diff chain and compares it with the content hash recorded at
 * backup time. Needs no source world.
 */
public final class Verifier {
    /** Verification result of one snapshot. */
    public static final class Result {
        public final int version;
        public final AtomicLong chunksTotal = new AtomicLong();
        public final AtomicLong chunksFound = new AtomicLong();
        public final AtomicLong filesTotal = new AtomicLong();
        public final AtomicLong filesFound = new AtomicLong();
        public final AtomicLong hashChecked = new AtomicLong();
        public final AtomicLong hashUnhashed = new AtomicLong();
        public final List<String> missing = Collections.synchronizedList(new ArrayList<>());
        public final List<String> mismatches = Collections.synchronizedList(new ArrayList<>());
        /** Not problems with the snapshot: its private files could not be checked (no private section). */
        public final List<String> notes = Collections.synchronizedList(new ArrayList<>());

        Result(int version) {
            this.version = version;
        }

        public boolean valid() {
            return missing.isEmpty() && mismatches.isEmpty();
        }

        /** Counts another result in, its problems after prefix. */
        private void add(Result r, String prefix) {
            chunksTotal.addAndGet(r.chunksTotal.get());
            chunksFound.addAndGet(r.chunksFound.get());
            filesTotal.addAndGet(r.filesTotal.get());
            filesFound.addAndGet(r.filesFound.get());
            hashChecked.addAndGet(r.hashChecked.get());
            hashUnhashed.addAndGet(r.hashUnhashed.get());
            for (String m : new ArrayList<>(r.missing)) {
                missing.add(prefix + m);
            }
            for (String m : new ArrayList<>(r.mismatches)) {
                mismatches.add(prefix + m);
            }
        }
    }

    private final BackupStore store;
    private final int threads;
    private final List<BackupStore> readers = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<BackupStore> reader = new ThreadLocal<>();
    /**
     * What was wrong with each version already rebuilt ("" if nothing): shared across snapshots,
     * so each is checked once and named in every snapshot that has it.
     */
    private final Map<String, String> checked = new ConcurrentHashMap<>();

    /** Whether a version is still to be checked; one checked before gives its problem to this snapshot too. */
    private boolean toCheck(String version, Result result) {
        String known = checked.putIfAbsent(version, "");
        if (known != null && !known.isEmpty()) {
            result.mismatches.add(known);
        }
        return known == null;
    }

    private void mismatch(String version, String problem, Result result) {
        checked.put(version, problem);
        result.mismatches.add(problem);
    }
    /**
     * What a snapshot checked before named for each region and file, where all of it was found
     * and sound. Snapshots share most of what they name, so checking every one costs what
     * changed between them, not every region of each again.
     */
    private final Map<String, Object> intact = new ConcurrentHashMap<>();
    /** Whether intact is of deep checks. */
    private boolean intactDeep;

    /** The private store and its verifier, once a snapshot names a private snapshot. */
    private BackupStore privateStore;
    private Verifier privateSection;

    /** Told each snapshot's number of regions and files as its check starts (for a progress meter); may be null. */
    public java.util.function.IntConsumer onSnapshotEntries;
    /** Called as each region or file of a snapshot has been checked (with 0); may be null. */
    public java.util.function.LongConsumer onEntryChecked;

    public Verifier(BackupStore store, int threads) {
        this.store = store;
        this.threads = Math.max(1, threads);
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

    public void close() {
        if (privateSection != null) {
            privateSection.close();
            privateStore.close();
            privateSection = null;
        }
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

    public Result verify(int version, boolean deep) throws IOException {
        return verify(version, deep, null);
    }

    /**
     * Checks only the paths a predicate accepts, deep, and not the snapshot's private section:
     * what the store editing tools wrote (edit.SectionMover).
     */
    public Result verifyPaths(int version, java.util.function.Predicate<String> paths) throws IOException {
        return verify(version, true, paths);
    }

    @SuppressWarnings("unchecked")
    private Result verify(int version, boolean deep, java.util.function.Predicate<String> paths) throws IOException {
        Map<String, Object> manifest = Manifests.load(store, version);
        Result result = new Result(version);
        if (intactDeep != deep) {
            intact.clear();
            intactDeep = deep;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "dragonbackup-verify");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            java.util.function.LongConsumer done = onEntryChecked;
            for (Map.Entry<String, Object> e : ((Map<String, Object>) manifest.get("regions")).entrySet()) {
                if (!(e.getValue() instanceof Map) || (paths != null && !paths.test(e.getKey()))) {
                    continue;
                }
                futures.add(pool.submit(() -> {
                    verifyRegion(e.getKey(), (Map<String, Object>) e.getValue(), deep, result);
                    if (done != null) {
                        done.accept(0);
                    }
                    return null;
                }));
            }
            for (Map.Entry<String, Object> e : ((Map<String, Object>) manifest.get("other_files")).entrySet()) {
                if (paths != null && !paths.test(e.getKey())) {
                    continue;
                }
                futures.add(pool.submit(() -> {
                    verifyFile(e.getKey(), e.getValue(), deep, result);
                    if (done != null) {
                        done.accept(0);
                    }
                    return null;
                }));
            }
            if (onSnapshotEntries != null) {
                onSnapshotEntries.accept(futures.size());
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Verification interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Verification failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
        }
        if (paths == null) {
            verifyPrivateSection(manifest, deep, result);
        }
        return result;
    }

    /** The snapshot's private files, in the private store's snapshot it names, counted in with its own. */
    private void verifyPrivateSection(Map<String, Object> manifest, boolean deep, Result result) throws IOException {
        Object meta = manifest.get("metadata");
        Object version = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
        if (!(version instanceof Number)) {
            return;
        }
        if (privateSection == null) {
            java.nio.file.Path path = io.github.dcc5480.dragonbackup.core.store.PrivateData.store(store.root);
            if (!java.nio.file.Files.isDirectory(path)) {
                result.notes.add("private files not checked: the store has no private section");
                return;
            }
            privateStore = io.github.dcc5480.dragonbackup.core.store.PrivateData.openReadOnly(store);
            privateSection = new Verifier(privateStore, threads);
        }
        Result r;
        try {
            r = privateSection.verify(((Number) version).intValue(), deep);
        } catch (IOException e) {
            result.missing.add("private snapshot " + version + ": " + e.getMessage());
            return;
        }
        result.add(r, "private: ");
    }

    private void verifyRegion(String key, Map<String, Object> entry, boolean deep, Result all) throws IOException {
        Result result = new Result(all.version);
        @SuppressWarnings("unchecked")
        Map<String, Object> before = (Map<String, Object>) intact.get(key);
        String rows = Manifests.rowsRegion(key, entry);
        if (before != null && !rows.equals(Manifests.rowsRegion(key, before))) {
            before = null;
        }
        if (entry.equals(before)) {
            for (Map.Entry<String, Object> c : entry.entrySet()) {
                if (!c.getKey().startsWith("_")) {
                    result.chunksTotal.incrementAndGet();
                    if (!Manifests.parseChunkRef(c.getValue()).removed) {
                        result.chunksFound.incrementAndGet();
                    }
                }
            }
        } else {
            verifyRegion(key, entry, before, rows, deep, result);
            if (result.valid()) {
                intact.put(key, entry);
            } else {
                intact.remove(key);
            }
        }
        all.add(result, "");
    }

    /** before: what a snapshot already checked, all of it sound, names for this region; or null. */
    private void verifyRegion(String key, Map<String, Object> entry, Map<String, Object> before, String rows, boolean deep, Result result)
            throws IOException {
        BackupStore reader = reader();
        // The region's whole list in one query while it is short: it grows with every backup.
        Map<Integer, List<BackupStore.VersionInfo>> index = before == null && result.version < 16 ? reader.regionIndex(rows) : null;
        // The timestamp table the snapshot names: present and readable (a restore without it
        // would write zeros). No checksum covers its values.
        Object tsRef = entry.get(Manifests.TIMESTAMPS_KEY);
        if (tsRef instanceof Long) {
            try {
                if (reader.getTimestamps(rows, (int) (long) (Long) tsRef) == null) {
                    result.missing.add(key + ": timestamp table v" + tsRef);
                }
            } catch (BackupStore.StoreException e) {
                result.mismatches.add(key + ": timestamp table v" + tsRef + ": " + e.getMessage());
            }
        }
        // Re-saved chunks' LastUpdate/InhabitedTime rows: present, intact, and listing them.
        ChunkFinisher finisher = new ChunkFinisher(reader, key, entry);
        for (String coord : finisher.volatileRefs.keySet()) {
            try {
                finisher.volatileValues(coord);
            } catch (IOException e) {
                result.missing.add(key + ":" + coord + ": " + e.getMessage());
            }
        }
        for (Map.Entry<String, Object> c : entry.entrySet()) {
            String coord = c.getKey();
            if (coord.startsWith("_")) {
                continue;
            }
            result.chunksTotal.incrementAndGet();
            Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
            if (ref.removed) {
                continue;
            }
            if (ref.version == null) {
                result.missing.add(key + ":" + coord);
                continue;
            }
            if (before != null && c.getValue().equals(before.get(coord))) {
                result.chunksFound.incrementAndGet();
                continue;
            }
            int comma = coord.indexOf(',');
            int x = Integer.parseInt(coord.substring(0, comma).trim());
            int z = Integer.parseInt(coord.substring(comma + 1).trim());
            BackupStore.VersionInfo info = null;
            if (index == null) {
                info = reader.chunkInfo(rows, x, z, ref.version);
            } else {
                for (BackupStore.VersionInfo v : index.getOrDefault(BackupStore.chunkKey(x, z), Collections.emptyList())) {
                    if (v.version == ref.version) {
                        info = v;
                    }
                }
            }
            if (info == null) {
                result.missing.add(key + ":" + coord + ":v" + ref.version);
                continue;
            }
            result.chunksFound.incrementAndGet();
            String id = "chunk\0" + rows + ":" + coord + "\0" + ref.version;
            if (!deep || !toCheck(id, result)) {
                continue;
            }
            if (!info.isDiff && info.blobHash != null) {
                // A full version is the region file's compressed bytes: check them directly.
                BackupStore.Row row = reader.getChunk(rows, x, z, ref.version);
                result.hashChecked.incrementAndGet();
                if (row == null || !Arrays.equals(XXHash.xxh3Digest(row.data), info.blobHash)) {
                    mismatch(id, "chunk " + key + ":" + coord + " v" + ref.version + ": full version does not match its recorded hash", result);
                }
                continue;
            }
            if (info.contentHash == null) {
                result.hashUnhashed.incrementAndGet();
                continue;
            }
            result.hashChecked.incrementAndGet();
            String problem;
            try {
                Chains.Chain chain = Chains.chunkChain(reader, rows, x, z, ref.version);
                if (chain == null) {
                    problem = "its diff chain is broken";
                } else {
                    byte[] raw = chain.diffs.isEmpty() ? Compression.decompressChunk(chain.baseBlob)
                            : ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
                    problem = raw != null && Arrays.equals(XXHash.xxh3Digest(raw), info.contentHash) ? null
                            : "rebuilt from " + chain.describe() + ", does not match its recorded hash";
                }
            } catch (Exception | StackOverflowError e) {
                problem = Restorer.message(e);
            }
            if (problem != null) {
                mismatch(id, "chunk " + key + ":" + coord + " v" + ref.version + ": " + problem, result);
            }
        }
    }

    private void verifyFile(String key, Object info, boolean deep, Result all) throws IOException {
        if (info instanceof Map && ((Map<?, ?>) info).containsKey(Manifests.ERROR_KEY)) {
            return;
        }
        String known = "file\0" + key;
        if (info != null && info.equals(intact.get(known))) {
            all.filesTotal.incrementAndGet();
            all.filesFound.incrementAndGet();
            return;
        }
        Result result = new Result(all.version);
        checkFile(key, info, deep, result);
        if (info != null && result.valid() && result.filesFound.get() == 1) {
            intact.put(known, info);
        } else {
            intact.remove(known);
        }
        all.add(result, "");
    }

    private void checkFile(String key, Object info, boolean deep, Result result) throws IOException {
        result.filesTotal.incrementAndGet();
        Manifests.Ref ref = Manifests.parseFileRef(info);
        if (ref.removed) {
            return;
        }
        if (ref.version == null) {
            result.missing.add(key);
            return;
        }
        BackupStore reader = reader();
        BackupStore.Row row;
        try {
            row = reader.getFileInfo(key, ref.version);
        } catch (BackupStore.StoreException e) {
            result.filesFound.incrementAndGet();
            result.mismatches.add("file " + key + " v" + ref.version + ": " + Restorer.message(e));
            return;
        }
        if (row == null) {
            result.missing.add(key + ":v" + ref.version);
            return;
        }
        result.filesFound.incrementAndGet();
        String id = "file\0" + key + "\0" + ref.version;
        if (!deep || !toCheck(id, result)) {
            return;
        }
        if (row.contentHash == null) {
            result.hashUnhashed.incrementAndGet();
            return;
        }
        if (LargeFiles.isLargeVersion(reader, key, ref.version, row)) {
            result.hashChecked.incrementAndGet();
            String problem = null;
            byte[] keys = null;
            try (LargeFiles.VersionStream in = LargeFiles.openVersion(reader, key, ref.version, false)) {  // checks every part's key
                byte[] buf = new byte[1 << 16];
                while (in.read(buf) >= 0) {
                    // read to the end
                }
                keys = in.keys();
            } catch (IOException | RuntimeException e) {
                problem = e.getMessage();
            }
            if (problem == null && !Arrays.equals(LargeFiles.contentHash(keys), row.contentHash)) {
                problem = row.parts ? "its parts do not match its recorded hash" : "rebuilt, it does not match its recorded hash";
            }
            if (problem != null) {
                mismatch(id, "file " + key + " v" + ref.version + ": " + problem, result);
            }
            return;
        }
        try (JarGroups.Hold hold = JarGroups.hold(reader, key, ref.version)) {
            byte[] data;
            if (ref.isDiff) {
                data = Chains.fileData(reader, key, ref.version);
            } else {
                BackupStore.Row whole = reader.getFile(key, ref.version);
                data = whole == null ? null : whole.data;
            }
            result.hashChecked.incrementAndGet();
            if (data == null || !Arrays.equals(XXHash.xxh3Digest(data), row.contentHash)) {
                mismatch(id, "file " + key + " v" + ref.version + ": does not match its recorded hash", result);
            }
        } catch (Exception | StackOverflowError e) {
            result.hashChecked.incrementAndGet();
            mismatch(id, "file " + key + " v" + ref.version + ": " + Restorer.message(e), result);
        }
    }

    /**
     * What is wrong with one stored chunk version, checked as verify --deep checks it (a full
     * version's bytes against their recorded hash, a diff rebuilt from its chain against the
     * NBT's): null if sound, or if it records no hash. region is the path its rows are under.
     */
    public static String chunkVersionProblem(BackupStore store, String region, int x, int z, int version) {
        try {
            BackupStore.Row row = store.getChunk(region, x, z, version);
            if (row == null) {
                return "missing";
            }
            if (!row.isDiff) {
                return row.blobHash == null || Arrays.equals(XXHash.xxh3Digest(row.data), row.blobHash) ? null
                        : "full version does not match its recorded hash";
            }
            if (row.contentHash == null) {
                return null;
            }
            Chains.Chain chain = Chains.chunkChain(store, region, x, z, version);
            if (chain == null) {
                return "its diff chain is broken";
            }
            byte[] raw = chain.diffs.isEmpty() ? Compression.decompressChunk(chain.baseBlob)
                    : ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
            return raw != null && Arrays.equals(XXHash.xxh3Digest(raw), row.contentHash) ? null
                    : "rebuilt from " + chain.describe() + ", does not match its recorded hash";
        } catch (Exception | StackOverflowError e) {
            return Restorer.message(e);
        }
    }

    /** As chunkVersionProblem, for one stored file version (path as stored). */
    public static String fileVersionProblem(BackupStore store, String key, int version) {
        try (JarGroups.Hold hold = JarGroups.hold(store, key, version)) {
            BackupStore.Row row = store.getFile(key, version);
            if (row == null) {
                return "missing";
            }
            if (row.contentHash == null) {
                return null;
            }
            if (LargeFiles.isLargeVersion(store, key, version, row)) {
                byte[] keys;
                try (LargeFiles.VersionStream in = LargeFiles.openVersion(store, key, version, false)) {
                    byte[] buf = new byte[1 << 16];
                    while (in.read(buf) >= 0) {
                        // read to the end (every part's key checked)
                    }
                    keys = in.keys();
                }
                return Arrays.equals(LargeFiles.contentHash(keys), row.contentHash) ? null
                        : row.parts ? "its parts do not match its recorded hash" : "rebuilt, it does not match its recorded hash";
            }
            byte[] data = row.isDiff ? Chains.fileData(store, key, version) : row.data;
            return data != null && Arrays.equals(XXHash.xxh3Digest(data), row.contentHash) ? null : "does not match its recorded hash";
        } catch (Exception | StackOverflowError e) {
            return Restorer.message(e);
        }
    }
}
