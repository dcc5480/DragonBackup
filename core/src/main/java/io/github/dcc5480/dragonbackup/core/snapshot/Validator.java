package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.store.JarGroups;
import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Validates a snapshot against its source directory:
 * every chunk of a region file and every file the snapshot lists must restore to the same
 * bytes as the source's (chunks: the same uncompressed NBT), and region timestamp tables must
 * match. A file the source has and the snapshot does not is not looked for (the rules leave
 * files out); one only the snapshot has is in filesMissingInOriginal, and not a problem for a
 * backup being checked.
 *
 * <p>In quick mode (the default), versions written by this snapshot are rebuilt and
 * compared byte for byte, while versions carried over from earlier snapshots are checked
 * through their recorded hash: of the compressed bytes for full versions, of the
 * uncompressed NBT for diffs (they were validated when written; {@code verify --deep}
 * re-checks stored data). Full mode rebuilds everything.
 *
 * <p>Files and region files the backup did not read again (unchanged in size and time, see
 * SnapshotCreator.skipBefore; notReadAgain) are not read here either, outside full mode:
 * their entries are the previous snapshot's, validated then. Nor are those it read whole and
 * found unchanged by their hash, which is all this would compare again. So only what the
 * snapshot stored is read a second time.
 */
public final class Validator {
    /** Validation result. */
    public static final class Result {
        public final AtomicLong chunksTotal = new AtomicLong();
        public final AtomicLong chunksManifestTotal = new AtomicLong();
        public final AtomicLong chunksRemoved = new AtomicLong();
        public final AtomicLong chunksValid = new AtomicLong();
        public final AtomicLong chunksInvalid = new AtomicLong();
        /** Chunks and files the snapshot's edits changed (Manifests.EDITS_KEY): not compared. */
        public final AtomicLong chunksEdited = new AtomicLong();
        public final AtomicLong filesEdited = new AtomicLong();
        public final List<String> chunkErrors = Collections.synchronizedList(new ArrayList<>());
        public final List<String> regionErrors = Collections.synchronizedList(new ArrayList<>());
        public final AtomicLong filesTotal = new AtomicLong();
        public final AtomicLong filesValid = new AtomicLong();
        public final AtomicLong filesInvalid = new AtomicLong();
        public final List<String> fileErrors = Collections.synchronizedList(new ArrayList<>());
        public final AtomicLong nbtTotal = new AtomicLong();
        public final AtomicLong nbtValid = new AtomicLong();
        public final AtomicLong nbtInvalid = new AtomicLong();
        public final List<String> nbtErrors = Collections.synchronizedList(new ArrayList<>());
        public final AtomicLong binTotal = new AtomicLong();
        public final AtomicLong binValid = new AtomicLong();
        public final AtomicLong binInvalid = new AtomicLong();
        public final List<String> binErrors = Collections.synchronizedList(new ArrayList<>());
        public final List<String> filesMissingInOriginal = Collections.synchronizedList(new ArrayList<>());
        public final AtomicBoolean valid = new AtomicBoolean(true);
        /** Files and region files read from the source to compare, and their bytes (the rest were not read again). */
        public final AtomicLong sourcesRead = new AtomicLong();
        public final AtomicLong bytesRead = new AtomicLong();
        final int maxErrors;

        Result(int maxErrors) {
            this.maxErrors = maxErrors;
        }

        private AtomicLong[] counters() {
            return new AtomicLong[]{chunksTotal, chunksManifestTotal, chunksRemoved, chunksValid, chunksInvalid, chunksEdited,
                    filesEdited, filesTotal, filesValid, filesInvalid, nbtTotal, nbtValid, nbtInvalid, binTotal, binValid, binInvalid,
                    sourcesRead, bytesRead};
        }

        @SuppressWarnings("unchecked")
        private List<String>[] lists() {
            return new List[]{chunkErrors, regionErrors, fileErrors, nbtErrors, binErrors, filesMissingInOriginal};
        }

        /** Another result (a snapshot's private section) counted in. */
        void add(Result other) {
            AtomicLong[] mine = counters();
            AtomicLong[] theirs = other.counters();
            for (int i = 0; i < mine.length; i++) {
                mine[i].addAndGet(theirs[i].get());
            }
            List<String>[] myLists = lists();
            List<String>[] theirLists = other.lists();
            for (int i = 0; i < myLists.length; i++) {
                for (String m : new ArrayList<>(theirLists[i])) {
                    if (myLists[i].size() < maxErrors) {
                        myLists[i].add("private: " + m);
                    }
                }
            }
            if (!other.valid.get()) {
                valid.set(false);
            }
        }

        void error(List<String> list, String message) {
            valid.set(false);
            synchronized (list) {
                if (list.size() < maxErrors) {
                    list.add(message);
                }
            }
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("chunks_total", chunksTotal.get());
            m.put("chunks_manifest_total", chunksManifestTotal.get());
            m.put("chunks_removed", chunksRemoved.get());
            m.put("chunks_edited", chunksEdited.get());
            m.put("files_edited", filesEdited.get());
            m.put("chunks_valid", chunksValid.get());
            m.put("chunks_invalid", chunksInvalid.get());
            m.put("chunk_errors", new ArrayList<>(chunkErrors));
            m.put("files_total", filesTotal.get());
            m.put("files_valid", filesValid.get());
            m.put("files_invalid", filesInvalid.get());
            m.put("file_errors", new ArrayList<>(fileErrors));
            m.put("nbt_files_total", nbtTotal.get());
            m.put("nbt_files_valid", nbtValid.get());
            m.put("nbt_files_invalid", nbtInvalid.get());
            m.put("nbt_file_errors", new ArrayList<>(nbtErrors));
            m.put("binary_files_total", binTotal.get());
            m.put("binary_files_valid", binValid.get());
            m.put("binary_files_invalid", binInvalid.get());
            m.put("binary_file_errors", new ArrayList<>(binErrors));
            if (!regionErrors.isEmpty()) {
                m.put("region_errors", new ArrayList<>(regionErrors));
            }
            if (!filesMissingInOriginal.isEmpty()) {
                m.put("files_missing_in_original", new ArrayList<>(filesMissingInOriginal));
            }
            m.put("valid", valid.get());
            return m;
        }
    }

    private final BackupStore store;
    private final int threads;
    private final boolean full;
    private final List<BackupStore> readers = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<BackupStore> reader = new ThreadLocal<>();
    /** Told the source length of each region file and other file as it is checked (progress). */
    public java.util.function.LongConsumer onRegionProcessed;
    public java.util.function.LongConsumer onFileProcessed;
    /**
     * Check only a chunk range backup's range, against a source that may hold only those
     * chunks (mod-backup checks the copy it backed up). Otherwise a chunk range backup is
     * checked like any snapshot: the whole world it lists, the range and the rest from the
     * snapshot before it.
     */
    public boolean onlyChunkRange;
    /** A partial snapshot (Manifests.PARTIAL_KEY): what the source lacks was listed as in the
     *  snapshot before, so it is not looked for (set from the manifest; the private section's from its snapshot's). */
    private boolean partial;

    /** Paths (regions and files) the backup did not read again or found unchanged, and those of its private section: not read (see above). */
    public java.util.Set<String> notReadAgain = Collections.emptySet();
    /**
     * Files the backup's copy left out as unchanged (CopyIndex), so absent from the source:
     * as the backup took them from the snapshot before, they count as not read again.
     */
    public java.util.Set<String> copySkipped = Collections.emptySet();
    public java.util.Set<String> privateNotReadAgain = Collections.emptySet();

    public Validator(BackupStore store, int threads, boolean full) {
        this.store = store;
        this.threads = Math.max(1, threads);
        this.full = full;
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
    public Result validate(int version, Path source, int maxErrors) throws IOException {
        Map<String, Object> manifest = Manifests.load(store, version);
        partial |= Manifests.isPartial(manifest);
        Result result = new Result(maxErrors);
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "dragonbackup-validate");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            Map<String, Object> files = (Map<String, Object>) manifest.get("other_files");
            java.util.Set<String> editedFiles = Manifests.editedFiles(manifest);
            Map<String, java.util.Set<String>> editedChunks = Manifests.editedChunks(manifest);
            // mod-backup checks a chunk range backup against its source (the range's chunks) only in the range.
            ChunkRange range = onlyChunkRange ? ChunkRange.fromManifest(manifest) : null;
            for (Map.Entry<String, Object> e : ((Map<String, Object>) manifest.get("regions")).entrySet()) {
                if (!(e.getValue() instanceof Map) || (range != null && !range.touches(e.getKey()))) {
                    continue;
                }
                Object asFile = files.get(e.getKey());
                if (asFile != null && !Manifests.parseFileRef(asFile).removed) {
                    continue;  // backed up as an ordinary file (too short or damaged); the entry only marks removed chunks
                }
                Map<String, Object> entry = range != null ? inRange(e.getKey(), (Map<String, Object>) e.getValue(), range)
                        : (Map<String, Object>) e.getValue();
                futures.add(pool.submit(() -> {
                    try {
                        validateRegion(version, e.getKey(), entry, source, result, range,
                                editedChunks.getOrDefault(e.getKey(), Collections.<String>emptySet()));
                    } finally {
                        if (onRegionProcessed != null) {
                            onRegionProcessed.accept(sourceLength(source, e.getKey()));
                        }
                    }
                    return null;
                }));
            }
            for (Map.Entry<String, Object> e : range != null ? Collections.<String, Object>emptyMap().entrySet()
                    : ((Map<String, Object>) manifest.get("other_files")).entrySet()) {
                if (editedFiles.contains(e.getKey())) {
                    result.filesEdited.incrementAndGet();
                    continue;
                }
                futures.add(pool.submit(() -> {
                    try {
                        validateFile(version, e.getKey(), e.getValue(), source, result);
                    } finally {
                        if (onFileProcessed != null) {
                            onFileProcessed.accept(sourceLength(source, e.getKey()));
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Validation interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Validation failed: " + e.getCause(), e.getCause());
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
                readers.clear();
            }
        }
        if (!onlyChunkRange) {
            validateLinks(manifest, source, result);
        }
        validatePrivateSection(manifest, source, maxErrors, result);
        return result;
    }

    /**
     * The snapshot's private files, in the private store's snapshot it names, against the
     * same source. Checking only a chunk range backup's range, a private section it shares with
     * the snapshot before (the range touched no private region file) was checked then.
     */
    private void validatePrivateSection(Map<String, Object> manifest, Path source, int maxErrors, Result result) throws IOException {
        Object meta = manifest.get("metadata");
        Object version = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
        java.nio.file.Path path = io.github.dcc5480.dragonbackup.core.store.PrivateData.store(store.root);
        if (!(version instanceof Number) || !java.nio.file.Files.isDirectory(path)
                || (onlyChunkRange && ((Number) version).longValue() != ((Number) manifest.get("version")).longValue())) {
            return;
        }
        try (BackupStore priv = io.github.dcc5480.dragonbackup.core.store.PrivateData.openReadOnly(store)) {
            Validator part = new Validator(priv, threads, full);
            part.notReadAgain = privateNotReadAgain;
            part.copySkipped = copySkipped;
            part.onlyChunkRange = onlyChunkRange;
            part.partial = partial;
            part.onRegionProcessed = onRegionProcessed;
            part.onFileProcessed = onFileProcessed;
            result.add(part.validate(((Number) version).intValue(), source, maxErrors));
        }
    }

    /** The snapshot's symbolic links (Manifests.SYMLINKS_KEY): each still a link to the same target in the source. */
    @SuppressWarnings("unchecked")
    private static void validateLinks(Map<String, Object> manifest, Path source, Result result) {
        Object meta = manifest.get("metadata");
        Object links = meta instanceof Map ? ((Map<String, Object>) meta).get(Manifests.SYMLINKS_KEY) : null;
        if (!(links instanceof Map)) {
            return;
        }
        for (Map.Entry<String, Object> e : ((Map<String, Object>) links).entrySet()) {
            Path p = source.resolve(e.getKey());
            boolean link = Files.isSymbolicLink(p);
            try {
                link |= FileOps.redirects(p, Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS));  // a Windows junction
            } catch (IOException ignored) {
                // missing: not a link
            }
            if (!link) {
                result.error(result.fileErrors, e.getKey() + " - not a symbolic link in the source");
            } else if (!SourceScan.linkTarget(p).equals(String.valueOf(e.getValue()))) {
                result.error(result.fileErrors, e.getKey() + " - points to " + SourceScan.linkTarget(p) + ", not " + e.getValue());
            }
        }
    }

    /** A source file's length, 0 if it has none (for progress). */
    private static long sourceLength(Path source, String key) {
        try {
            return Files.size(source.resolve(key));
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** The entry with only the range's chunks (and the region's own "_" keys). */
    private static Map<String, Object> inRange(String key, Map<String, Object> entry, ChunkRange range) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> c : entry.entrySet()) {
            if (c.getKey().startsWith("_") || range.contains(key, c.getKey())) {
                out.put(c.getKey(), c.getValue());
            }
        }
        return out;
    }

    private void validateRegion(int snapshotVersion, String key, Map<String, Object> entry, Path source, Result result,
                                ChunkRange range, java.util.Set<String> edited) throws IOException {
        if (entry.containsKey(Manifests.ERROR_KEY)) {  // older snapshots left damaged region files out
            result.error(result.regionErrors, key + " - not backed up: " + entry.get(Manifests.ERROR_KEY));
            return;
        }
        Path regionPath = source.resolve(key);
        boolean leftOut = copySkipped.contains(key) && notReadAgain.contains(key) && !Files.exists(regionPath);
        // A region file too short to hold a chunk is backed up as an ordinary file; a
        // region entry for it (kept from before it shrank) only lists removed chunks.
        if (!leftOut && (!Files.exists(regionPath) || (!Boolean.TRUE.equals(entry.get(Manifests.EMPTY_KEY))
                && Files.size(regionPath) < 2 * RegionFile.SECTOR))) {
            int live = 0;
            for (Map.Entry<String, Object> c : entry.entrySet()) {
                if (!c.getKey().startsWith("_") && !Manifests.parseChunkRef(c.getValue()).removed) {
                    live++;
                }
            }
            if (!partial && (live > 0 || (range == null && Boolean.TRUE.equals(entry.get(Manifests.EMPTY_KEY))))) {
                result.chunksInvalid.addAndGet(live);
                result.error(result.chunkErrors, key + " - region file missing from source");
            }
            return;
        }
        boolean carried = leftOut || !full && edited.isEmpty() && !createdHere(entry, snapshotVersion)
                && !entry.containsKey(Manifests.EXTERNAL_KEY);  // .mcc files are not in the region file's hash
        byte[] bytes = leftOut || carried && notReadAgain.contains(key) ? null : FileOps.readAllBytes(regionPath);
        if (bytes != null) {
            result.sourcesRead.incrementAndGet();
            result.bytesRead.addAndGet(bytes.length);
        }
        Object recordedHash = entry.get(Manifests.FILE_XXH3_KEY);
        Object recordedSize = entry.get(Manifests.FILE_SIZE_KEY);
        if (carried && (bytes == null || recordedHash instanceof String && recordedSize instanceof Long && (Long) recordedSize == bytes.length
                && recordedHash.equals(hex(XXHash.xxh3Digest(bytes))))) {
            long total = 0;
            long removed = 0;
            for (Map.Entry<String, Object> c : entry.entrySet()) {
                if (c.getKey().startsWith("_")) {
                    continue;
                }
                total++;
                if (Manifests.parseChunkRef(c.getValue()).removed) {
                    removed++;
                }
            }
            result.chunksManifestTotal.addAndGet(total);
            result.chunksRemoved.addAndGet(removed);
            result.chunksTotal.addAndGet(total - removed);
            result.chunksValid.addAndGet(total - removed);
            return;
        }
        RegionFile region = new RegionFile(regionPath, bytes);
        BackupStore reader = reader();
        String rows = Manifests.rowsRegion(key, entry);
        Object tsRef = entry.get(Manifests.TIMESTAMPS_KEY);
        if (tsRef instanceof Long && edited.isEmpty()) {
            byte[] stored = reader.getTimestamps(rows, (int) (long) (Long) tsRef);
            byte[] sourceTable = bytes.length >= 8192 ? Arrays.copyOfRange(bytes, 4096, 8192) : Arrays.copyOfRange(bytes, Math.min(4096, bytes.length), bytes.length);
            if (range != null && stored != null && stored.length == 4096 && sourceTable.length == 4096) {
                for (int x = 0; x < 32; x++) {
                    for (int z = 0; z < 32; z++) {
                        int i = (x + z * 32) * 4;
                        if (range.contains(key, x, z) && !Arrays.equals(Arrays.copyOfRange(stored, i, i + 4), Arrays.copyOfRange(sourceTable, i, i + 4))) {
                            result.error(result.regionErrors, key + " - timestamp of " + x + "," + z + " differs");
                        }
                    }
                }
            } else if (!Arrays.equals(stored, sourceTable)) {
                result.error(result.regionErrors, key + " - timestamp table differs");
            }
        }
        for (RegionFile.Chunk chunk : region.chunks()) {
            if ((range != null && !range.contains(key, chunk.x, chunk.z)) || edited.contains(chunk.x + "," + chunk.z)) {
                continue;
            }
            Object ref = entry.get(chunk.x + "," + chunk.z);
            if (ref == null || Manifests.parseChunkRef(ref).removed) {
                result.chunksTotal.incrementAndGet();
                result.chunksInvalid.incrementAndGet();
                result.error(result.chunkErrors, key + ":" + chunk.x + "," + chunk.z + " - in source but not in snapshot");
            }
        }
        ChunkFinisher finisher = new ChunkFinisher(reader, key, entry);
        for (Map.Entry<String, Object> c : entry.entrySet()) {
            String coord = c.getKey();
            if (coord.startsWith("_")) {
                continue;
            }
            if (edited.contains(coord)) {
                result.chunksEdited.incrementAndGet();
                continue;
            }
            result.chunksManifestTotal.incrementAndGet();
            Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
            if (ref.removed) {
                result.chunksRemoved.incrementAndGet();
                continue;
            }
            result.chunksTotal.incrementAndGet();
            if (ref.version == null) {
                result.chunksInvalid.incrementAndGet();
                result.error(result.chunkErrors, key + ":" + coord + " - Invalid version info: " + c.getValue());
                continue;
            }
            int comma = coord.indexOf(',');
            int x = Integer.parseInt(coord.substring(0, comma).trim());
            int z = Integer.parseInt(coord.substring(comma + 1).trim());
            byte[] orig = region.chunkBlob(x, z);
            if (orig == null && partial) {
                continue;  // cut off: listed as before
            }
            if (orig == null) {
                result.chunksInvalid.incrementAndGet();
                result.error(result.chunkErrors, key + ":" + coord + " - in snapshot but not in source");
                continue;
            }
            if (finisher.external.contains(coord)) {
                // An oversized chunk: compare the contents of its .mcc file.
                Path mcc = ChunkRestorer.externalChunkPath(regionPath, x, z);
                if (!ChunkRestorer.isExternal(orig) || mcc == null || !Files.isRegularFile(mcc)) {
                    result.chunksInvalid.incrementAndGet();
                    result.error(result.chunkErrors, key + ":" + coord + " - oversized chunk (.mcc file) in snapshot but not in source");
                    continue;
                }
                orig = ChunkFinisher.joinExternal(orig, FileOps.readAllBytes(mcc));
            }
            Map<String, Long> savedValues;
            try {
                savedValues = finisher.volatileValues(coord);
            } catch (IOException e) {
                result.chunksInvalid.incrementAndGet();
                result.error(result.chunkErrors, key + ":" + coord + " - " + e.getMessage());
                continue;
            }
            if (savedValues != null) {
                // Re-saved: the source is the stored version with its saved LastUpdate/InhabitedTime.
                boolean ok;
                try {
                    byte[] origRaw = Compression.decompressChunk(orig);
                    byte[] storedRaw = Chains.chunkRaw(reader, rows, x, z, ref.version);
                    VolatileFields.Located located = storedRaw != null ? VolatileFields.locate(storedRaw) : null;
                    ok = origRaw != null && located != null
                            && Arrays.equals(origRaw, VolatileFields.patch(storedRaw, located, savedValues));
                } catch (Exception | StackOverflowError e) {
                    ok = false;
                }
                if (ok) {
                    result.chunksValid.incrementAndGet();
                } else {
                    result.chunksInvalid.incrementAndGet();
                    result.error(result.chunkErrors, key + ":" + coord + " - restored chunk differs");
                }
                continue;
            }
            // (One version looked up: the region's whole list grows with every backup.)
            BackupStore.VersionInfo info = full || ref.version == snapshotVersion ? null : reader.chunkInfo(rows, x, z, ref.version);
            if (!full && ref.version != snapshotVersion && info != null && info.blobHash != null
                    && Arrays.equals(XXHash.xxh3Digest(orig), info.blobHash)) {
                result.chunksValid.incrementAndGet();
                continue;
            }
            if (!full && ref.version != snapshotVersion && info != null && info.contentHash != null) {
                byte[] origRaw = Compression.decompressChunk(orig);
                if (origRaw != null && Arrays.equals(XXHash.xxh3Digest(origRaw), info.contentHash)) {
                    result.chunksValid.incrementAndGet();
                } else {
                    result.chunksInvalid.incrementAndGet();
                    result.error(result.chunkErrors, key + ":" + coord + " - content differs from snapshot");
                }
                continue;
            }
            // A stored full version must equal the source chunk; a diff chain must rebuild
            // its uncompressed NBT. (Comparing NBT avoids recompressing every rebuilt chunk;
            // a restore recompresses exactly as Minecraft does.)
            boolean ok;
            try {
                Chains.Chain chain = Chains.chunkChain(reader, rows, x, z, ref.version);
                if (chain == null) {
                    ok = false;
                } else if (chain.diffs.isEmpty() && Arrays.equals(orig, chain.baseBlob)) {
                    ok = true;
                } else {
                    byte[] origRaw = Compression.decompressChunk(orig);
                    byte[] restoredRaw = chain.diffs.isEmpty() ? Compression.decompressChunk(chain.baseBlob)
                            : ChunkDiffs.rebuildRaw(chain.baseBlob, chain.diffs);
                    ok = origRaw != null && restoredRaw != null && Arrays.equals(origRaw, restoredRaw);
                }
            } catch (Exception | StackOverflowError e) {
                result.chunksInvalid.incrementAndGet();
                result.error(result.chunkErrors, key + ":" + coord + " - Could not restore from store");
                continue;
            }
            if (ok) {
                result.chunksValid.incrementAndGet();
            } else {
                result.chunksInvalid.incrementAndGet();
                result.error(result.chunkErrors, key + ":" + coord + " - restored chunk differs");
            }
        }
    }

    /** Whether the region entry references any version created by this snapshot. */
    private static boolean createdHere(Map<String, Object> entry, int version) {
        for (Map.Entry<String, Object> c : entry.entrySet()) {
            if (c.getKey().startsWith("_")) {
                continue;
            }
            Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
            if (ref.version != null && ref.version == version) {
                return true;
            }
        }
        return false;
    }

    private void validateFile(int snapshotVersion, String key, Object info, Path source, Result result) throws IOException {
        if (info instanceof Map && ((Map<?, ?>) info).containsKey(Manifests.ERROR_KEY)) {
            return;
        }
        Manifests.Ref ref = Manifests.parseFileRef(info);
        if (ref.removed) {
            return;  // deleted before the snapshot: one there now was added since
        }
        Path orig = source.resolve(key);
        boolean leftOut = copySkipped.contains(key) && notReadAgain.contains(key) && !Files.exists(orig);
        if (!leftOut && !Files.exists(orig)) {
            if (!partial) {
                result.filesMissingInOriginal.add(key);
            }
            return;
        }
        if (ref.version == null) {
            return;
        }
        result.filesTotal.incrementAndGet();
        boolean nbtExt = ChunkDiffs.isNbtFile(key);
        if (leftOut || !full && ref.version != snapshotVersion && notReadAgain.contains(key)) {
            countFile(result, nbtExt, true, key);
            return;
        }
        byte[] origData;
        try {
            long size = Files.size(orig);
            result.sourcesRead.incrementAndGet();
            result.bytesRead.addAndGet(size);
            if (LargeFiles.isLarge(size)) {
                validateLargeFile(snapshotVersion, key, ref, orig, result);
                return;
            }
            origData = FileOps.readAllBytes(orig);
        } catch (IOException e) {
            countFile(result, nbtExt, false, key + " - Error reading original: " + e.getMessage());
            return;
        }
        boolean isNbt = nbtExt && ChunkDiffs.isNbtData(origData);
        BackupStore reader = reader();
        BackupStore.Row row = reader.getFileInfo(key, ref.version);
        if (row == null) {
            countFile(result, nbtExt, false, key + " - Not found in store");
            return;
        }
        if (!full && ref.version != snapshotVersion && row.contentHash != null) {
            boolean ok = Arrays.equals(XXHash.xxh3Digest(origData), row.contentHash);
            countFile(result, isNbt, ok, key + " - content differs from snapshot");
            return;
        }
        try (JarGroups.Hold hold = JarGroups.hold(reader, key, ref.version)) {
            if (!full && !ref.isDiff && sameJar(reader, key, ref.version, origData)) {
                countFile(result, isNbt, true, key + " - ");
                return;
            }
            byte[] stored;
            try {
                if (ref.isDiff) {
                    stored = Chains.fileData(reader, key, ref.version);
                } else {
                    BackupStore.Row whole = reader.getFile(key, ref.version);
                    stored = whole == null ? null : whole.data;
                }
            } catch (Exception | StackOverflowError e) {
                countFile(result, nbtExt, false, key + " - Error loading from store: " + e);
                return;
            }
            if (stored == null) {
                countFile(result, nbtExt, false, key + " - Not found in store");
                return;
            }
            boolean ok = Arrays.equals(origData, stored);
            countFile(result, isNbt, ok, key + " - " + (ok ? "" : (origData.length != stored.length
                    ? "Size mismatch: " + origData.length + " vs " + stored.length : "content differs")));
        } catch (IOException e) {
            countFile(result, nbtExt, false, key + " - Error loading from store: " + e);
        }
    }

    /**
     * Whether a jar stored by entries is these bytes, compared without compressing them again
     * (JarGroups.Reader.sameJar). False for any other file, and if unsure: the caller then
     * rebuilds it and compares.
     */
    private static boolean sameJar(BackupStore reader, String key, int version, byte[] data) {
        try {
            String stored = reader.storedFileKey(key, version);
            Object[] raw = stored == null ? null : reader.rawFileRow(stored, version);
            return raw != null && (Integer) raw[1] == FileEncoding.JAR && reader.jarReader().sameJar((byte[]) raw[0], data);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** A large file (see LargeFiles), compared part by part, never read whole. */
    private void validateLargeFile(int snapshotVersion, String key, Manifests.Ref ref, Path orig, Result result) throws IOException {
        BackupStore reader = reader();
        BackupStore.Row row = reader.getFile(key, ref.version);
        if (row == null) {
            countFile(result, false, false, key + " - Not found in store");
            return;
        }
        boolean ok;
        try {
            if (!LargeFiles.isLargeVersion(reader, key, ref.version, row)
                    || !full && ref.version != snapshotVersion && row.contentHash != null) {
                ok = row.contentHash != null && Arrays.equals(LargeFiles.fileHash(orig), row.contentHash);
            } else if (!full && row.jar && sameLargeJar(reader, key, ref.version, orig)) {
                ok = true;
            } else {
                try (InputStream a = Files.newInputStream(orig); InputStream b = LargeFiles.openVersion(reader, key, ref.version, true)) {
                    ok = LargeFiles.sameBytes(a, b);
                }
            }
        } catch (IOException e) {
            countFile(result, false, false, key + " - " + e.getMessage());
            return;
        }
        countFile(result, false, ok, key + " - content differs");
    }

    /** sameJar for a large jar, held whole while it is compared (within the jars' memory budget). */
    private static boolean sameLargeJar(BackupStore reader, String key, int version, Path orig) throws IOException {
        long size = Files.size(orig);
        if (size > Runtime.getRuntime().maxMemory() / 3) {
            return false;
        }
        try (JarGroups.Hold hold = JarGroups.holdBytes(size)) {
            return sameJar(reader, key, version, FileOps.readAllBytes(orig));
        }
    }

    private static void countFile(Result r, boolean nbt, boolean ok, String error) {
        if (nbt) {
            r.nbtTotal.incrementAndGet();
            (ok ? r.nbtValid : r.nbtInvalid).incrementAndGet();
            if (!ok) {
                r.error(r.nbtErrors, error);
            }
        } else {
            r.binTotal.incrementAndGet();
            (ok ? r.binValid : r.binInvalid).incrementAndGet();
            if (!ok) {
                r.error(r.binErrors, error);
            }
        }
        (ok ? r.filesValid : r.filesInvalid).incrementAndGet();
        if (!ok) {
            r.error(r.fileErrors, error);
        }
    }
}
