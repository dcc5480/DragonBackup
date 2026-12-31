package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.StoreSize;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.store.JarLayout;
import io.github.dcc5480.dragonbackup.core.util.ChunkMap;
import io.github.dcc5480.dragonbackup.core.util.FileAttrs;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Log;
import io.github.dcc5480.dragonbackup.core.util.SpaceGuard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Creates snapshots.
 *
 * <p>Region files and other files are processed by worker threads, each with its own
 * read connection to the store; the calling thread is the only writer and assembles
 * results in a fixed order, so snapshots are identical whatever the thread count.
 *
 * <p>Full chunk versions are stored as the region file's compressed bytes with a hash of
 * those bytes, so a new chunk is stored without decompressing it and a chunk whose bytes
 * did not change is recognised the same way. Only chunks whose bytes changed are
 * decompressed: they are unchanged if their uncompressed NBT matches the previous
 * version (Minecraft or a different zlib may compress the same data differently), and
 * otherwise stored as diffs verified through the exact restore chain.
 */
public final class SnapshotCreator {
    /** Snapshot options. */
    public static final class Options {
        public boolean enableDiffs = true;
        /** A diff is stored only if smaller than this fraction of the full version. */
        public double diffThreshold = 0.5;
        /**
         * "world" or "environment" (recorded as snapshot_kind): a game folder's snapshot reads
         * no Minecraft version and warns of a world in it the rules keep. Both store region
         * files by chunks.
         */
        public String snapshotKind = "world";
        public String name;
        public String worldName;
        /** When the world was saved, if not now (imported archives keep their own time). */
        public ZonedDateTime createdAt;
        public Map<String, Object> metadata = new LinkedHashMap<>();
        public ScanPolicy policy;
        /** Where to read level.dat for version info (defaults to the source). */
        public Path minecraftInfoPath;
        public int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        public Consumer<String> log = s -> { };
        /** Told the source length of each region file and other file as it is done (progress). */
        public LongConsumer onRegionProcessed;
        public LongConsumer onFileProcessed;
        /** Precomputed scan (else the source is scanned with the policy). */
        public SourceScan scan;
        /**
         * A chunk range backup: only the range's chunks are read from the source (which
         * may hold just those); everything else is listed as in the previous snapshot.
         */
        public ChunkRange range;
        /** This is the private section of a snapshot (see backUpPrivateFiles): nothing is split off. */
        public boolean privateSection;
        /** The snapshot's number, if not the store's next (a private section takes its snapshot's). */
        public Integer version;
        /** The snapshot it follows (a chunk range backup's listing), if not the one before it; -1 for none. */
        public Integer previous;
        /** Which paths go to the private section, if not as the policy's "?" rules say (several world folders: each one's). */
        public java.util.function.Predicate<String> privately;
        /**
         * Bytes kept free on the store's disk, checked before and while writing (SpaceGuard);
         * AUTO_KEEP_FREE: SpaceGuard.reserveFor what is backed up; null: none.
         */
        public Long keepFree;
        /** Files of the folder this source is a copy of that could not be read to copy them (key, why): recorded as unreadable. */
        public Map<String, IOException> unreadable = Collections.emptyMap();
        /** Store format 12: read every file, even those unchanged in size and time since the previous snapshot (see skipBefore). */
        public boolean readAll;
        /**
         * When the source's files were read or copied from where they change, in milliseconds
         * since 1970 (the mods' temporary copy: when it began); null: when this backup starts.
         */
        public Long readAt;
        /**
         * Store format 12: a partial snapshot (Manifests.PARTIAL_KEY), from a zip cut off before
         * its end: what the source lacks is listed as in the previous snapshot, as a chunk range
         * backup lists what is outside its range.
         */
        public boolean partial;
        /** Of a partial snapshot: the region file the zip was cut in, and its chunks cut off
         *  (x + 32 z), listed as in the previous snapshot. */
        public String partialRegion;
        public Set<Integer> lostChunks;
        /** A backup cut off before its snapshot was written: kept as a partial snapshot, not deleted (CutOffBackups). */
        public boolean keepCutOff;
        /**
         * Files the mods' copy of the source left out as unchanged since the previous snapshot
         * (CopyIndex): listed with the rest, their entries that snapshot's, each checked
         * against it (a mismatch fails the backup).
         */
        public CopyIndex.Carried carried;
        /**
         * The snapshot the world was restored from since the newest one was taken (CopyIndex): this
         * one goes on from it, comparing with what the world was as. What only the newest has is
         * known as removed, as if a backup had seen it go, so a chunk that comes back is stored as
         * a change to its last version, not whole (alsoKnow). Null: the newest itself.
         */
        public Integer restoredFrom;
    }

    /**
     * The rolling read (java-engine.md "Files not read again"): each backup marks for the next
     * one the files it would not read again that were read longest ago, about this fraction of
     * their bytes (1/24: with hourly backups, everything about once a day), so every file is
     * read whole at least once in this many backups, a little at each instead of all at once.
     * dragonbackup.rereadEvery: another number of backups (tests); 0 marks none.
     */
    static final int REREAD_EVERY = Integer.getInteger("dragonbackup.rereadEvery", 24);
    /** A file modified this little before the previous snapshot read it is read again (coarse
     *  file times: FAT's are 2 s, Java 8 on macOS reads whole seconds). */
    static final long SKIP_MARGIN_MS = 3000;
    /** Files this large or larger have a sample (Manifests.SAMPLE_KEY), checked before not reading them. */
    static final long SAMPLE_MIN = 1 << 20;
    private static final int SAMPLE_PIECE = 4096;
    /** store_meta: the next snapshot reads every file (a validation found a difference after one that did not). */
    public static final String READ_ALL_NEXT = "read_all_next";

    /** Manifest metadata: the private store's snapshot holding this snapshot's private files. */
    public static final String PRIVATE_SNAPSHOT_KEY = "private_snapshot";
    public static final long AUTO_KEEP_FREE = -1;

    /** The bytes create() kept free on the store's disk (Options.keepFree), or null if none. */
    public Long keptFree;

    private final BackupStore store;
    private final Options opt;
    private int version;
    private Map<String, Object> prevRegions = new LinkedHashMap<>();
    private Map<String, Object> prevFiles = new LinkedHashMap<>();
    /** Region files whose chunks are stored under another path (Manifests.ROWS_KEY), by key; see planRows. */
    private final Map<String, String> regionRows = new HashMap<>();
    /** Region files Minecraft moved since the previous snapshot: their old path, by key (see movedFrom). */
    private final Map<String, String> moved = new HashMap<>();
    /** Region files that start afresh under a path of their own, their previous entry left aside. */
    private final Set<String> freshRows = new HashSet<>();
    /** The full payload loading the previous snapshot read: the new payload's delta base, not read twice. */
    private final Manifests.FullPayload prevFull = new Manifests.FullPayload();
    /** The previous snapshot's files by folder, {path, version}, for otherPathAppend. */
    private final Map<String, List<Object[]>> sameFolder = new HashMap<>();
    private final ChunkDiffs.VerifyStats verifyStats = new ChunkDiffs.VerifyStats();
    private final Stats stats = new Stats();
    /** Files modified before this instant and unchanged in size and time since the previous
     *  snapshot are not read again (null: every file is read); see skipBefore. */
    private Long skipBefore;
    /** The previous snapshot as backUpPrivateFiles loaded it, for createLocked. */
    private Map<String, Object> loadedPrev;
    private Integer loadedPrevVersion;
    /** The files and region files the next backup may leave out of its copy (CopyIndex), as this one recorded them. */
    public final Map<String, CopyIndex.Entry> copyIndex = new java.util.concurrent.ConcurrentHashMap<>();
    /** Those of the private section, as its snapshot recorded them (CopyIndex.Entry.privateSection). */
    public final Map<String, CopyIndex.Entry> privateCopyIndex = new java.util.TreeMap<>();
    /** For CopyIndex.write: the next backup's skipBefore (0: it reads everything), and when it reads
     *  everything (never by time since the rolling read; the files it reads are left out of copyIndex). */
    public long nextSkipBefore;
    public long fullReadDue = Long.MAX_VALUE;
    /** The rolling read: the files (and their bytes) this snapshot marked for the next backup, and those it read as the one before marked them. */
    private long rereadNextFiles;
    private long rereadNextBytes;
    private final java.util.concurrent.atomic.AtomicLong rereadFiles = new java.util.concurrent.atomic.AtomicLong();
    /** The snapshot this one was made against (null: none), and for a chunk range backup the region files it merged. */
    public Integer previousVersion;
    public final Set<String> rangeRegions = new java.util.TreeSet<>();
    private final java.util.concurrent.atomic.AtomicLong skippedFiles = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong skippedBytes = new java.util.concurrent.atomic.AtomicLong();
    /**
     * The paths (regions and files) the validation after need not read (Validator.notReadAgain):
     * those not read again, and those read whole whose content is the previous snapshot's by
     * the hash the validation would compare too.
     */
    public final Set<String> notReadAgain = Collections.synchronizedSet(new HashSet<>());
    /** Those of the private section. */
    public Set<String> privateNotReadAgain = Collections.emptySet();

    private final List<BackupStore> readers = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<BackupStore> reader = new ThreadLocal<>();
    /** Stores this backup's changed jars by entries; null for a private section or a chunk range. */
    private JarWriter jars;
    /** Changed chunks so far, and whether one did not compress again to its own bytes (see checkCompression). */
    private final java.util.concurrent.atomic.AtomicLong changedChunks = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean compressedDifferently;
    /**
     * The zlib compression code tried first on a checked chunk and given to unchecked ones: the
     * one that last reproduced a chunk, Java's own zlib until one did (see checkCompression).
     */
    private volatile int zlibFirst = Compression.ZLIB_JVM;
    static final int REBUILD_CHECK_FIRST = 64;
    static final int REBUILD_CHECK_EVERY = 64;

    public SnapshotCreator(BackupStore store, Options options) {
        this.store = store;
        this.opt = options;
    }

    /** Counters written to the manifest "stats". */
    static final class Stats {
        long totalChunks, addedChunks, addedChunksSize, updatedChunks, updatedChunksSize, diffChunks, diffChunksSize, unchangedChunks;
        /** What the chunks and files stored as diffs would have taken stored whole (as with diffs off). */
        long diffChunksWholeSize, diffFilesWholeSize;
        long resavedChunks, resavedChunksSize;
        double chunksTime, addedChunksTime, updatedChunksTime, diffChunksTime, unchangedChunksTime;
        long totalFiles, addedFiles, addedFilesSize, updatedFiles, updatedFilesSize, diffFiles, diffFilesSize, unchangedFiles;
        double filesTime, addedFilesTime, updatedFilesTime, diffFilesTime, unchangedFilesTime;
        long nbtTotal, nbtAdded, nbtAddedSize, nbtUpdated, nbtUpdatedSize, nbtDiff, nbtDiffSize, nbtUnchanged;
        double nbtTime, nbtAddedTime, nbtUpdatedTime, nbtDiffTime, nbtUnchangedTime;
        long binTotal, binAdded, binAddedSize, binUpdated, binUpdatedSize, binDiff, binDiffSize, binUnchanged;
        double binTime, binAddedTime, binUpdatedTime, binDiffTime, binUnchangedTime;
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

    // ------------------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------------------

    /**
     * A remove or delete of this store that was cut short is finished before the backup
     * (UnfinishedEdit), so what it was to erase goes even if nobody noticed it stopped. One
     * that fails again is a warning: the backup goes on, and the next one tries again.
     */
    private void finishCutShortEdit() {
        try {
            // Snapshots whose manifests went missing: said at every backup until they are back
            // (or given up), and no edit runs meanwhile, so nothing of theirs is erased.
            String missing = opt.privateSection ? null : io.github.dcc5480.dragonbackup.core.edit.EditGuard.missing(store,
                    java.util.Collections.<Integer>emptySet());
            if (missing != null) {
                Map<String, Object> edit = io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.read(store.root);
                String line = missing + (edit == null ? "" : ". Finishing "
                        + io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.describe(edit) + ", which was cut short, waits until then");
                warnings.add(line);
                alerts.add(line);
                return;
            }
            String finished = io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.finishLocked(store);
            if (finished != null) {
                warnings.add(finished);
                alerts.add(finished);  // shown in chat: the edit someone asked for is done now
            }
        } catch (IOException | RuntimeException e) {
            Map<String, Object> edit = io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.read(store.root);
            warn("Could not finish " + (edit != null ? io.github.dcc5480.dragonbackup.core.edit.UnfinishedEdit.describe(edit)
                    : "an edit") + ", which was cut short: " + e.getMessage() + ". The next backup tries again");
        }
    }

    private java.io.Closeable writeLock() throws IOException {
        java.io.Closeable lock = store.writeLock(false);
        if (lock == null) {
            opt.log.accept("Another backup or an edit is writing to this store: waiting until it is done");
            lock = store.writeLock(true);
        }
        return lock;
    }

    /** Takes a snapshot of source (waiting while the store is being edited); returns its version. */
    public int create(Path source) throws IOException {
        try (java.io.Closeable lock = writeLock()) {
            finishCutShortEdit();
            if (opt.carried != null && !opt.carried.files.isEmpty()) {
                if (opt.scan == null) {
                    opt.scan = SourceScan.scan(source.toAbsolutePath().normalize(), true, opt.policy);
                }
                opt.scan.addCarried(opt.carried.files);
            }
            if (store.meta(io.github.dcc5480.dragonbackup.core.store.MirrorSync.OF_KEY) != null) {
                // Backed up into, a mirror becomes a store of its own: its store's syncs refuse it from now on.
                io.github.dcc5480.dragonbackup.core.store.MirrorSync.release(store);
                warnings.add("This store was a mirror; backed up into, it is now a store of its own, and the store it"
                        + " mirrored no longer syncs into it");
            }
            if (opt.keepFree != null) {
                long keep = opt.keepFree;
                if (keep == AUTO_KEEP_FREE) {
                    if (opt.scan == null && Files.isDirectory(source)) {
                        opt.scan = SourceScan.scan(source.toAbsolutePath().normalize(), true, opt.policy);
                    }
                    keep = SpaceGuard.reserveFor(opt.scan == null ? Files.size(source) : opt.scan.bytes());
                }
                keptFree = keep;
                SpaceGuard guard = new SpaceGuard(store.root, keep, opt.keepFree == AUTO_KEEP_FREE);
                guard.checkNow();
                store.guardSpace(guard);
            }
            if (opt.readAt == null) {
                opt.readAt = System.currentTimeMillis();
            }
            if (!opt.privateSection && "1".equals(store.meta(READ_ALL_NEXT))) {
                opt.readAll = true;
            }
            CutOffBackups.settle(store, opt.keepCutOff && !opt.privateSection);
            backUpPrivateFiles(source.toAbsolutePath().normalize());
            int created = createLocked(source);
            if (!opt.privateSection && opt.range == null && !opt.partial && store.meta(READ_ALL_NEXT) != null) {
                store.setMeta(READ_ALL_NEXT, null);
                store.flush();
            }
            return created;
        } finally {
            store.guardSpace(null);
        }
    }

    /**
     * The paths the rules mark private ("?") go to the store's private store (a store of its
     * own, in the same format, in {@code <store>/private/store}) as a snapshot of their own,
     * taken first, under this snapshot's number; this snapshot leaves them out and names
     * that one in its metadata. Their versions are diffed against their own earlier ones, as
     * here. A private snapshot under that number already (left by a backup that failed after
     * taking it) is deleted first.
     */
    private void backUpPrivateFiles(Path source) throws IOException {
        if (opt.privateSection || !Files.isDirectory(source)) {
            return;
        }
        if (opt.range != null) {
            backUpPrivateRange(source);
            return;
        }
        java.util.function.Predicate<String> rules = privateRule(source);
        SourceScan scan = opt.scan != null ? opt.scan : SourceScan.scan(source, true, opt.policy);
        Set<String> aliases = aliases(scan, rules);
        if (rules == null && aliases.isEmpty()) {
            return;
        }
        java.util.function.Predicate<String> privately = rules == null ? aliases::contains : p -> rules.test(p) || aliases.contains(p);
        SourceScan[] split = scan.split(privately);
        // Files the copy left out go to the section that recorded them, which takes them from
        // its snapshot before; the rules moving one to the other section need it read.
        Map<String, CopyIndex.Entry> privateCarried = new java.util.TreeMap<>();
        if (opt.carried != null) {
            for (int section = 0; section < 2; section++) {
                for (List<Path> list : java.util.Arrays.asList(split[section].regionFiles, split[section].otherFiles)) {
                    for (Path p : list) {
                        String key = SourceScan.relative(source, p);
                        CopyIndex.Entry carried = opt.carried.files.get(key);
                        if (carried == null) {
                            continue;
                        }
                        if (carried.privateSection != (section == 1)) {
                            throw new IOException(key + " was left out of the copy as unchanged, but the rules now keep it "
                                    + (section == 1 ? "in" : "out of") + " the private section, which needs it read");
                        }
                        if (section == 1) {
                            privateCarried.put(key, carried);
                        }
                    }
                }
            }
        }
        opt.scan = split[0];
        if (!split[1].isEmpty()) {
            createPrivateSection(source, split[1], null,
                    privateCarried.isEmpty() ? null : new CopyIndex.Carried(privatePart(opt.carried), privateCarried));
        }
    }

    /**
     * The private snapshot of the snapshot the files left out of the copy are taken from: the
     * same number, or an earlier one if that was a chunk range backup, which shares one.
     */
    private int privatePart(CopyIndex.Carried carried) {
        Integer before = opt.restoredFrom != null ? opt.restoredFrom
                : store.manifestFiles().lowerKey(opt.version != null ? opt.version : store.nextVersion());
        Integer named = before != null && before == carried.version ? privateSnapshotOf(before) : null;
        if (named == null) {
            throw new CarriedMismatch("Private file(s) the copy left out as unchanged cannot be taken from snapshot " + carried.version
                    + ": it is not the snapshot before this one, or has no private files");
        }
        return named;
    }

    /** The private store's snapshot a snapshot names, or null. */
    private Integer privateSnapshotOf(int snapshot) {
        try {
            Object meta = Manifests.loadMain(store, snapshot).get("metadata");
            Object named = meta instanceof Map ? ((Map<?, ?>) meta).get(PRIVATE_SNAPSHOT_KEY) : null;
            return named instanceof Number ? ((Number) named).intValue() : null;
        } catch (IOException e) {
            return null;  // it cannot be read, so nothing can be taken from it
        }
    }

    /**
     * A chunk range backup keeps the previous snapshot's private files: it names that
     * snapshot's private section, unless the range touches a private region file; then the
     * private store takes a chunk range backup of its own from that section. A region file
     * stays in the section that held it (the rules place only new ones), so a change of rules
     * waits for the next whole backup instead of splitting a region file's chunks.
     */
    @SuppressWarnings("unchecked")
    private void backUpPrivateRange(Path source) throws IOException {
        Integer prevVersion = opt.restoredFrom != null ? opt.restoredFrom : store.manifestFiles().lowerKey(store.nextVersion());
        Map<String, Object> prev = prevVersion == null ? null : Manifests.load(store, prevVersion);
        Object meta = prev == null ? null : prev.get("metadata");
        Object named = meta instanceof Map ? ((Map<?, ?>) meta).get(PRIVATE_SNAPSHOT_KEY) : null;
        Integer previousPart = named instanceof Number ? ((Number) named).intValue() : null;
        java.util.function.Predicate<String> privately = privateRule(source);
        if (previousPart == null && privately == null) {
            return;
        }
        Map<String, Object> privateRegions = Collections.emptyMap();
        if (previousPart != null) {
            Path path = PrivateData.store(store.root);
            if (!Files.isDirectory(path)) {
                throw new IOException("snapshot " + prevVersion + " has a private section, but the store's (" + PrivateData.DIR
                        + "/store) is missing; a chunk range backup lists the rest of the world as in that snapshot");
            }
            try (BackupStore priv = PrivateData.openReadOnly(store)) {
                privateRegions = (Map<String, Object>) Manifests.load(priv, previousPart).get("regions");
            }
        }
        Map<String, Object> mainRegions = prev == null ? Collections.emptyMap() : (Map<String, Object>) prev.get("regions");
        Map<String, Object> inPrivate = privateRegions;
        SourceScan scan = opt.scan != null ? opt.scan : SourceScan.scan(source, true, opt.policy);
        SourceScan[] split = scan.split(key -> inPrivate.containsKey(key)
                || (privately != null && !mainRegions.containsKey(key) && privately.test(key)));
        opt.scan = split[0];
        boolean touched = false;
        for (String key : privateRegions.keySet()) {
            touched |= opt.range.touches(key);
        }
        for (Path path : split[1].regionFiles) {
            touched |= opt.range.touches(SourceScan.relative(split[1].root, path));
        }
        if (touched) {
            createPrivateSection(source, split[1], previousPart == null ? -1 : previousPart, null);
        } else if (previousPart != null) {
            opt.metadata.put(PRIVATE_SNAPSHOT_KEY, (long) previousPart);
            try (BackupStore priv = PrivateData.open(store)) {
                deleteOrphan(priv, store.nextVersion());
            }
        }
    }

    /**
     * Store format 12: macOS Finder aliases (bookmark data, FileAttrs.isBookmark) among the files
     * the rules keep in the main section. An alias holds its target's full path, often with the
     * account's name, so it goes to the private section, as links' targets go to the private
     * data. Only on macOS, where aliases are made, and only small files, by their first bytes;
     * not those still as the previous snapshot listed them in the main section (checked then).
     */
    @SuppressWarnings("unchecked")
    private Set<String> aliases(SourceScan scan, java.util.function.Predicate<String> rules) throws IOException {
        Set<String> out = new HashSet<>();
        if (!FileAttrs.MAC) {
            return out;
        }
        Integer prevVersion = store.manifestFiles().lowerKey(opt.version != null ? opt.version : store.nextVersion());
        Map<String, Object> prev = null;
        if (prevVersion != null && opt.previous == null) {
            try {
                prev = Manifests.load(store, prevVersion, prevFull);
                loadedPrev = prev;
                loadedPrevVersion = prevVersion;
            } catch (IOException e) {
                prev = null;  // read again (and reported) by createLocked
            }
        }
        Long before = skipBefore(prev);
        Map<String, Object> prevFiles = prev == null ? Collections.emptyMap() : (Map<String, Object>) prev.get("other_files");
        for (Path file : scan.otherFiles) {
            String key = SourceScan.relative(scan.root, file);
            if (rules != null && rules.test(key)) {
                continue;
            }
            try {
                BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
                Long prevTime = Manifests.mtime(prevFiles.get(key), false);
                if (a.size() > FileAttrs.ALIAS_MAX || before != null && prevTime != null
                        && prevTime == a.lastModifiedTime().toMillis() && prevTime < before) {
                    continue;
                }
                if (FileAttrs.isBookmark(file)) {
                    out.add(key);
                }
            } catch (IOException e) {
                // unreadable: named by the backup that reads it
            }
        }
        if (!out.isEmpty()) {
            Log.info(out.size() + " macOS alias(es) backed up in the private section (they hold their targets' full paths): "
                    + some(out, 5));
        }
        return out;
    }

    /** Deletes the private snapshot under a number the store has not used yet (left by a backup that failed after taking it). */
    private static void deleteOrphan(BackupStore priv, int version) throws IOException {
        Path manifest = priv.manifestFiles().get(version);
        if (manifest == null) {
            return;
        }
        if (io.github.dcc5480.dragonbackup.core.edit.EditGuard.missing(priv, java.util.Collections.singleton(version)) != null) {
            // Private snapshots are missing (their manifests lost): only this one's files go, and
            // its rows stay, as a delete would erase theirs too; a delete takes them once they are back.
            priv.releaseSnapshots(java.util.Collections.singleton(version));
            priv.durable();  // before its manifest goes
            Files.deleteIfExists(io.github.dcc5480.dragonbackup.core.store.PrivateData.snapshotFile(priv.root, manifest));
            Files.delete(manifest);
            return;
        }
        new io.github.dcc5480.dragonbackup.core.edit.SnapshotDeleter(priv, java.util.Collections.singleton(version), true, false)
                .delete(false);
    }

    /** Which paths go to the private section (null: none). */
    private java.util.function.Predicate<String> privateRule(Path source) throws IOException {
        if (opt.privately != null || opt.policy == null) {
            return opt.privately;
        }
        ScanPolicy.Compiled rules = opt.policy.compile(source);
        return rules.hasPrivate() ? rules::isPrivate : null;
    }

    /**
     * Backs up scan in the private store under this snapshot's number (see backUpPrivateFiles);
     * carried: its files the copy left out, recorded by the private snapshot before (or null).
     */
    private void createPrivateSection(Path source, SourceScan scan, Integer previous, CopyIndex.Carried carried) throws IOException {
        Options p = new Options();
        p.enableDiffs = opt.enableDiffs;
        p.diffThreshold = opt.diffThreshold;
        p.snapshotKind = opt.snapshotKind;
        p.name = opt.name;
        p.worldName = opt.worldName;
        p.createdAt = opt.createdAt;
        p.minecraftInfoPath = opt.minecraftInfoPath;
        p.threads = opt.threads;
        p.log = opt.log;
        p.onRegionProcessed = opt.onRegionProcessed;
        p.onFileProcessed = opt.onFileProcessed;
        p.scan = scan;
        p.range = opt.range;
        p.previous = previous;
        p.privateSection = true;
        p.readAll = opt.readAll;
        p.readAt = opt.readAt;
        p.partial = opt.partial;
        p.partialRegion = opt.partialRegion;
        p.lostChunks = opt.lostChunks;
        p.version = store.nextVersion();
        p.carried = carried;
        try (BackupStore priv = PrivateData.open(store)) {
            deleteOrphan(priv, p.version);
            // The private snapshot of the one this goes on from. Not always the private section's
            // newest: after a restore, and after a chunk range backup made then, which names it.
            Integer before = opt.restoredFrom != null ? opt.restoredFrom : store.manifestFiles().lowerKey(p.version);
            Integer named = before == null || opt.previous != null ? null : privateSnapshotOf(before);
            if (named != null && !named.equals(priv.manifestFiles().lowerKey(p.version)) && priv.manifestFiles().containsKey(named)) {
                p.restoredFrom = named;
            }
            SnapshotCreator creator = new SnapshotCreator(priv, p);
            int privateVersion = creator.create(source);
            warnings.addAll(creator.warnings);
            alerts.addAll(creator.alerts);
            privateNotReadAgain = creator.notReadAgain;
            rangeRegions.addAll(creator.rangeRegions);
            for (Map.Entry<String, CopyIndex.Entry> e : creator.copyIndex.entrySet()) {
                privateCopyIndex.put(e.getKey(), e.getValue().inPrivateSection());
            }
            opt.metadata.put(PRIVATE_SNAPSHOT_KEY, (long) privateVersion);
        }
    }

    /** The versions of this store known to be damaged: not taken over, not built on, repaired where the world has them still. */
    private StoreDamage damage;
    private int repaired;
    private int storedAgain;
    /** Files stored again whole: the damaged version of each, made as the new one at the end if that has the same content. */
    private final Map<String, Integer> damagedFiles = new LinkedHashMap<>();

    /**
     * After a backup with known damage: what is still damaged stays listed. Says what became of
     * it, as the check that found it said a backup would repair what it can.
     */
    private void settleDamage() {
        store.repairParts(false);
        for (Map.Entry<String, Integer> e : damagedFiles.entrySet()) {
            store.repairFileFrom(e.getKey(), e.getValue(), version);  // (only now are the rows of jars written)
        }
        if (damage.isEmpty() || repaired + storedAgain == 0 && !opt.readAll) {
            return;
        }
        int before = damage.versions.size();
        Set<String> left = damage.remaining(store);
        StoreDamage.write(store, left);
        warn("Damage in the store: " + (before - left.size()) + " of " + before + " damaged version(s) repaired from what was backed up now"
                + (storedAgain > 0 ? "; " + storedAgain + " chunk(s) and file(s) stored again whole" : "")
                + ". This backup and later ones use no damaged data"
                + (left.isEmpty() ? "" : "; " + left.size() + " damaged version(s) remain in earlier backups, which cannot restore what uses them"));
    }

    @SuppressWarnings("unchecked")
    private int createLocked(Path source) throws IOException {
        long start = System.nanoTime();
        damage = StoreDamage.read(store);
        store.repairParts(!damage.isEmpty());
        source = source.toAbsolutePath().normalize();
        if (!Files.exists(source)) {
            throw new IOException("World path does not exist: " + source);
        }
        boolean world = opt.snapshotKind.equals("world");
        version = opt.version != null ? opt.version : store.nextVersion();
        // The snapshot before it (deleted snapshots leave gaps in the numbers).
        Integer newest = store.manifestFiles().lowerKey(version);
        Integer prevVersion = opt.previous != null ? (opt.previous < 0 ? null : opt.previous)
                : opt.restoredFrom != null ? opt.restoredFrom : newest;
        previousVersion = prevVersion;
        String mcVersion = null;
        Long dataVersion = null;
        if (world) {
            Object[] info = minecraftVersion(opt.minecraftInfoPath != null ? opt.minecraftInfoPath : source);
            mcVersion = (String) info[0];
            dataVersion = (Long) info[1];
        }
        // Game folders too: a world left in a server folder keeps chunk-level storage.
        SourceScan scan = opt.scan != null ? opt.scan : SourceScan.scan(source, true, opt.policy);
        if (opt.policy != null && !opt.privateSection && (opt.metadata == null || !opt.metadata.containsKey(Manifests.POLICY_RULES_KEY))) {
            if (opt.metadata == null) {
                opt.metadata = new LinkedHashMap<>();
            }
            Map<String, Object> rules = new LinkedHashMap<>();
            rules.put("", new ArrayList<Object>(opt.policy.rules(source)));
            opt.metadata.put(Manifests.POLICY_RULES_KEY, rules);
        }
        if (!scan.links.isEmpty()) {
            if (opt.metadata == null) {
                opt.metadata = new LinkedHashMap<>();
            }
            opt.metadata.put(Manifests.SYMLINKS_KEY, new java.util.TreeMap<String, Object>(scan.links));
            String warning = scan.links.size() + " symbolic link(s) kept as links, not followed (what they point to is not in this"
                    + " backup; a restore makes again those that point inside the folder): " + some(scan.links.entrySet(), 5);
            warnings.add(warning);
            Log.warning(warning);
            // Operators hear of a link when it first appears or changes, not at every backup.
            Map<String, Object> before = previousLinks(prevVersion);
            List<String> changed = new ArrayList<>();
            String changedPath = null;
            for (Map.Entry<String, String> e : scan.links.entrySet()) {
                if (!e.getValue().equals(before.get(e.getKey()))) {
                    changedPath = changedPath == null ? e.getKey() : changedPath;
                    changed.add(e.getKey() + " -> " + e.getValue());
                }
            }
            if (!changed.isEmpty()) {
                alerts.add(changed.size() + " new symbolic link(s) kept as links, not followed: what they point to is not in this"
                        + " backup (" + some(changed, 5) + "). To back that up too, add a rule such as \">"
                        + (changed.size() > 5 ? "*" : "/" + changedPath) + "\" to "
                        + (world ? "world-backup.txt" : "gamefolder-backup.txt"));
            }
        }
        if (!scan.followed.isEmpty()) {
            Log.info(scan.followed.size() + " symbolic link(s) backed up through, as rules say (a restore makes folders and files"
                    + " in their place): " + some(scan.followed, 5));
        }
        if (!scan.notFollowed.isEmpty()) {
            warn(scan.notFollowed.size() + " symbolic link(s) a rule says to back up through were kept as links: "
                    + some(scan.notFollowed, 5));
        }
        if (!scan.unreadable.isEmpty()) {
            warn(scan.unreadable.size() + " path(s) could not be read and are not in this backup: " + some(scan.unreadable, 5));
        }
        if (!scan.ignoredFollows.isEmpty()) {
            warn(scan.ignoredFollows.size() + " \">\" rule(s) in the folder's own rule file were ignored: only the shared rule"
                    + " files go through links, as a world from someone else brings its own rules: " + some(scan.ignoredFollows, 5));
        }
        if (!scan.invalidRules.isEmpty()) {
            warn(scan.invalidRules.size() + " rule(s) are not valid patterns and were ignored (a \"\\\" must be followed by"
                    + " the character it stands for): " + some(scan.invalidRules, 5));
        }
        Object prevEmptyDirs = null;
        Map<String, Object> prev = null;
        if (prevVersion != null) {
            try {
                prev = prevVersion.equals(loadedPrevVersion) ? loadedPrev : Manifests.load(store, prevVersion, prevFull);
                prevEmptyDirs = prev.get(Manifests.EMPTY_DIRS_KEY);
                prevRegions = (Map<String, Object>) prev.get("regions");
                prevFiles = (Map<String, Object>) prev.get("other_files");
                if (newest != null && !newest.equals(prevVersion) && opt.previous == null) {
                    alsoKnow(newest);
                }
                for (Map.Entry<String, Object> e : prevFiles.entrySet()) {
                    Manifests.Ref ref = Manifests.parseFileRef(e.getValue());
                    if (ref.version != null && !ref.removed) {
                        sameFolder.computeIfAbsent(folder(e.getKey()), k -> new ArrayList<>())
                                .add(new Object[]{e.getKey(), ref.version});
                    }
                }
            } catch (IOException e) {
                prev = null;
                warn("The snapshot before this one cannot be read, so this one stores everything whole: " + e.getMessage());
            }
        }
        skipBefore = skipBefore(prev);
        if (opt.carried != null && !opt.carried.files.isEmpty() && (skipBefore == null || opt.range != null || opt.partial
                || !Integer.valueOf(opt.carried.version).equals(prevVersion))) {
            throw new CarriedMismatch(opt.carried.files.size() + " file(s) the copy left out as unchanged cannot be taken from snapshot "
                    + opt.carried.version + (skipBefore == null ? ": this backup reads every file" : ": it is not the snapshot before this one"));
        }

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("version", (long) version);
        manifest.put("name", opt.name);
        manifest.put("snapshot_kind", opt.snapshotKind);
        manifest.put("minecraft_version", mcVersion);
        manifest.put("data_version", dataVersion);
        manifest.put("world_name", opt.worldName != null ? opt.worldName : source.getFileName().toString());
        manifest.put("created_at", (opt.createdAt != null ? opt.createdAt : ZonedDateTime.now(ZoneOffset.UTC))
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        manifest.put("enable_diffs", opt.enableDiffs);
        if (opt.range != null && prev != null) {
            // Outside its range a chunk range backup is the snapshot before it, read when that
            // one was: its region files in the range keep no _mtime, so the next backup reads them.
            manifest.put(Manifests.READ_AT_KEY, prev.get(Manifests.READ_AT_KEY));
            manifest.put(Manifests.FULL_READ_AT_KEY, prev.get(Manifests.FULL_READ_AT_KEY));
        } else {
            manifest.put(Manifests.READ_AT_KEY, iso(opt.readAt));
            manifest.put(Manifests.FULL_READ_AT_KEY, skipBefore != null ? prev.get(Manifests.FULL_READ_AT_KEY) : manifest.get("created_at"));
        }
        // As skipBefore will work them out from this snapshot's manifest (its times as written there).
        Long readAtWritten = isoMillis(manifest.get(Manifests.READ_AT_KEY));
        nextSkipBefore = readAtWritten == null ? 0 : readAtWritten - SKIP_MARGIN_MS;
        manifest.put("keys_exact", true);
        manifest.put("metadata", opt.metadata != null ? opt.metadata : new LinkedHashMap<>());
        manifest.put("engine", "java");
        Manifests.putWriter(manifest);

        ChunkRange range = opt.range;
        if (range != null) {
            manifest.put("chunk_range", range.toManifest(prevVersion));
        }
        // A chunk range backup lists the rest as in the previous snapshot, its empty folders too.
        Object emptyDirs = range != null ? prevEmptyDirs : scan.emptyDirs.isEmpty() ? null : new ArrayList<Object>(scan.emptyDirs);
        if (opt.partial && prevEmptyDirs instanceof List) {
            Set<Object> both = new java.util.TreeSet<>((List<Object>) prevEmptyDirs);
            both.addAll(scan.emptyDirs);
            emptyDirs = both.isEmpty() ? null : new ArrayList<Object>(both);
        }
        if (emptyDirs != null) {
            manifest.put(Manifests.EMPTY_DIRS_KEY, emptyDirs);
        }
        writingMarker = CutOffBackups.marker(manifest);
        // A chunk range backup starts from the previous snapshot's listing.
        Map<String, Object> regions = range != null ? new LinkedHashMap<>(prevRegions) : new LinkedHashMap<>();
        Map<String, Object> otherFiles = range != null ? new LinkedHashMap<>(prevFiles) : new LinkedHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, opt.threads), r -> {
            Thread t = new Thread(r, "dragonbackup-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            final Path src = source;
            List<Path> files = new ArrayList<>();
            List<Path> regionFiles = scan.regionFiles;
            Set<String> rangeKeys = new java.util.TreeSet<>();
            if (range != null) {
                regionFiles = new ArrayList<>();
                for (Path path : scan.regionFiles) {
                    if (range.touches(SourceScan.relative(src, path))) {
                        regionFiles.add(path);
                    }
                }
                for (String key : prevRegions.keySet()) {
                    if (range.touches(key)) {
                        rangeKeys.add(key);
                    }
                }
            }
            List<String> regionKeys = new ArrayList<>();
            for (Path path : regionFiles) {
                regionKeys.add(SourceScan.relative(src, path));
            }
            if (range != null) {
                rangeRegions.addAll(regionKeys);
                rangeRegions.addAll(rangeKeys);
            }
            planRows(regionKeys, rangeKeys);
            List<String> newlyDamaged = new ArrayList<>();
            runOrdered(pool, regionFiles, path -> processRegion(src, path), result -> {
                RegionResult rr = (RegionResult) result;
                if (rr.unreadable != null && range != null) {
                    throw new IllegalStateException(rr.key + " could not be read as a region file: " + rr.unreadableReason);
                }
                if (rr.unreadable != null) {
                    // Damaged (e.g. a chunk cut off by a crash): keep its exact bytes. Minecraft
                    // skips chunks it cannot read, so the world loads the same after a restore.
                    String warning = rr.key + " could not be read as a region file (" + rr.unreadableReason
                            + "); backed up as an ordinary file";
                    warnings.add(warning);
                    Log.warning(warning);
                    Manifests.Ref before = Manifests.parseFileRef(prevFiles.get(rr.key));
                    if (before.version == null || before.removed) {
                        newlyDamaged.add(rr.key);  // else it was damaged in the snapshot before, and told of then
                    }
                    files.add(rr.unreadable);
                } else {
                    if (range != null) {
                        try {
                            mergeRange(rr, range);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                        rangeKeys.remove(rr.key);
                    }
                    writeRegion(rr);
                    rr.entry.remove(Manifests.REGION_REREAD_KEY);  // marks are the next backup's, set below
                    if (range != null) {
                        rr.entry.remove(Manifests.REGION_MTIME_KEY);  // chunks from two times
                        rr.entry.remove(Manifests.REGION_SAMPLE_KEY);
                        rr.entry.remove(Manifests.REGION_READ_IN_KEY);
                    } else if (rr.marked || !rr.notRead && !rr.entry.containsKey(Manifests.REGION_READ_IN_KEY)) {
                        // Read in its turn, or stored anew. A file read again for another reason
                        // (modified just before) and found unchanged keeps its entry as it was,
                        // so a snapshot where nothing changed is the one before.
                        rr.entry.put(Manifests.REGION_READ_IN_KEY, (long) version);
                    }
                    if (range == null && rr.mtime != null) {
                        rr.entry.put(Manifests.REGION_MTIME_KEY, rr.mtime);
                        if (rr.sample != null) {
                            rr.entry.put(Manifests.REGION_SAMPLE_KEY, rr.sample);
                            if (!opt.partial && !rr.entry.containsKey(Manifests.ERROR_KEY) && !rr.entry.containsKey(Manifests.EXTERNAL_KEY)) {
                                copyIndex.put(rr.key, new CopyIndex.Entry(rr.sourceBytes, rr.mtime, rr.sample, null, true)
                                        .onDiskAs(rr.notRead ? carried(rr.key) : null));
                            }
                        }
                    }
                    regions.put(rr.key, rr.entry instanceof ChunkMap ? ((ChunkMap) rr.entry).trim() : rr.entry);
                }
                if (opt.onRegionProcessed != null) {
                    opt.onRegionProcessed.accept(carried(rr.key) != null ? 0 : rr.sourceBytes);  // left out of the copy: not read
                }
            });
            if (range != null) {
                // Region files of the range the source no longer has: their chunks in the range are gone.
                for (String key : rangeKeys) {
                    RegionResult rr = new RegionResult();
                    rr.key = key;
                    rr.storedAs = Manifests.rowsRegion(key, prevRegions.get(key));
                    mergeRange(rr, range);
                    writeRegion(rr);
                    rr.entry.remove(Manifests.REGION_MTIME_KEY);
                    rr.entry.remove(Manifests.REGION_SAMPLE_KEY);
                    regions.put(key, rr.entry);
                }
            } else {
                if (opt.partial) {
                    carryMissingRegions(regions);
                }
                addRemovedChunks(regions);
            }
            Set<String> consumed = new HashSet<>(consumedMcc);
            List<String> unreadFiles = new ArrayList<>();
            for (Path f : range != null ? Collections.<Path>emptyList() : scan.otherFiles) {
                if (!consumed.contains(SourceScan.relative(src, f))) {  // stored with their chunks
                    files.add(f);
                }
            }
            files.sort(SourceScan::compareParts);
            if (!newlyDamaged.isEmpty()) {
                alerts.add(newlyDamaged.size() + " damaged region file(s) backed up as they are: " + some(newlyDamaged, 5)
                        + (world ? ". The game makes chunks it cannot read anew; /dragonbackup restore chunks can bring them back from a"
                        + " backup made before the damage" : ""));
            }
            jars = opt.privateSection || range != null ? null : new JarWriter(store, opt.enableDiffs, prevFiles, opt.threads);
            if (jars != null) {
                jars.checkGroups = damage.jars;
            }
            runOrdered(pool, files, path -> processFile(src, path), result -> {
                FileResult fr = (FileResult) result;
                writeFile(fr);
                if ("unchanged".equals(fr.result)) {
                    notReadAgain.add(fr.key);
                }
                Object entry = Manifests.withFileMeta(fr.entry, fr.mtime, fr.attrs, fr.sample);
                if (entry instanceof Map && !((Map<?, ?>) entry).containsKey(Manifests.ERROR_KEY)) {
                    // When it was last read in its turn, if not when it was stored (the rolling
                    // read); a file read again for another reason and found unchanged keeps it.
                    Integer stored = Manifests.parseFileRef(fr.entry).version;
                    Long readIn = stored != null && stored == version ? null
                            : fr.marked ? Long.valueOf(version) : Manifests.readIn(prevFiles.get(fr.key), false);
                    if (readIn != null) {
                        ((Map<String, Object>) entry).put(Manifests.READ_IN_KEY, readIn);
                    }
                }
                otherFiles.put(fr.key, fr.readAlways ? Manifests.withReadAlways(entry) : entry);
                if (range == null && !opt.partial && fr.mtime != null && !fr.readAlways && !fr.key.endsWith(".mcc")) {
                    // (.mcc files: a region file that changed reads its chunks' from the source)
                    Manifests.Ref ref = Manifests.parseFileRef(fr.entry);
                    if (ref.version != null && !ref.removed) {
                        copyIndex.put(fr.key, new CopyIndex.Entry(fr.sourceBytes, fr.mtime, fr.sample, ref.mode, false));
                    }
                }
                if (fr.entry instanceof Map && ((Map<?, ?>) fr.entry).get(Manifests.ERROR_KEY) != null) {
                    unreadFiles.add(fr.key + " (" + ((Map<?, ?>) fr.entry).get(Manifests.ERROR_KEY) + ")");
                }
                if (!world && fr.key.endsWith("level.dat") && (fr.key.equals("level.dat") || fr.key.endsWith("/level.dat"))
                        && !prevFiles.containsKey(fr.key)) {
                    String dir = fr.key.equals("level.dat") ? "the game folder" : fr.key.substring(0, fr.key.length() - "level.dat".length());
                    warn(dir + " holds a world (it has a level.dat) that the ignore rules do not leave out; it is backed up"
                            + " with the game folder");
                }
                if (opt.onFileProcessed != null) {
                    opt.onFileProcessed.accept(carried(fr.key) != null ? 0 : fr.sourceBytes);  // left out of the copy: not read
                }
            });
            if (jars != null) {
                // The groups, then the rows naming them. Their compressed size counts as the jars'.
                long[] written = jars.finish();
                stats.addedFilesSize += written[1];
                stats.binAddedSize += written[1];
                stats.updatedFilesSize += written[0] - written[1];
                stats.binUpdatedSize += written[0] - written[1];
            }
            if (!unreadFiles.isEmpty()) {
                warn(unreadFiles.size() + " file(s) could not be read and are not in this backup: " + some(unreadFiles, 5));
            }
            if (range == null) {
                if (opt.partial) {
                    carryMissingFiles(otherFiles);
                }
                addRemovedFiles(otherFiles);
                markRollingRead(regions, otherFiles);
            }
        } finally {
            pool.shutdownNow();
            if (jars != null) {
                jars.close();
            }
            synchronized (readers) {
                for (BackupStore r : readers) {
                    try {
                        r.close();
                    } catch (RuntimeException ignored) {
                        // closing a reader cannot lose data
                    }
                }
                readers.clear();
            }
        }
        store.flush();

        Map<String, Object> statsMap = statsMap();
        manifest.put("stats", statsMap);
        if (opt.partial && opt.metadata != null && opt.metadata.get(Manifests.PARTIAL_KEY) instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> partial = (Map<String, Object>) opt.metadata.get(Manifests.PARTIAL_KEY);
            partial.put("listed_as_before_from", prevVersion == null ? null : (long) (int) prevVersion);
            partial.put("region_files_as_before", carriedRegions);
            partial.put("chunks_as_before", carriedChunks);
            partial.put("files_as_before", carriedFiles);
        }
        Path manifestPath = store.newManifestPath(version);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("regions", regions);
        payload.put("other_files", otherFiles);
        Map<String, Object> prevMain = prev == null ? null : Manifests.loadMain(store, prevVersion);
        String payloadFile;
        String payloadDeltaOf;
        long payloadSize;
        if (prevMain != null && prevMain.get("payload_file") instanceof String && newestRegions.isEmpty()  // (alsoKnow added to it)
                && Manifests.jsonEquals(regions, prevRegions) && Manifests.jsonEquals(otherFiles, prevFiles)) {
            // Nothing changed since the previous snapshot: share its payload file.
            unchanged = true;
            payloadFile = (String) prevMain.get("payload_file");
            payloadDeltaOf = prevMain.get("payload_delta_of") instanceof String ? (String) prevMain.get("payload_delta_of") : null;
            payloadSize = 0;
        } else {
            Path payloadPath = store.payloadPath(manifestPath);
            String payloadBase = prev == null ? null : Manifests.payloadBaseForNext(store, prevVersion);
            payloadDeltaOf = Manifests.writePayload(store, payloadPath, payload, payloadBase, prevFull);
            payloadSize = Files.size(payloadPath);
            payloadFile = store.snapshotsDir.relativize(payloadPath).toString().replace('\\', '/');
        }
        manifest.put("payload_file", payloadFile);
        manifest.put("payload_format", "json.gz");
        if (payloadDeltaOf != null) {
            manifest.put("payload_delta_of", payloadDeltaOf);
        }
        manifest.put("regions_count", (long) regions.size());
        manifest.put("other_files_count", (long) otherFiles.size());
        statsMap.put("manifest_payload_size", payloadSize);
        statsMap.put("snapshot_total_time_sec", (System.nanoTime() - start) / 1e9);
        // The manifest records its own size: settled in memory (a few tries, as the number's
        // own digits count), then written once. Each write waits for the disk, which on a hard
        // drive takes most of a small backup's time.
        // The store's size with this snapshot in it (StoreSize): all but this main manifest
        // now, which is added as it settles.
        long storeBefore = StoreSize.total(store);
        long previous = -1;
        for (int i = 0; i < 6; i++) {
            long mainSize = Manifests.mainSize(store, manifest);
            statsMap.put("manifest_main_size", mainSize);
            statsMap.put("manifest_size", mainSize + payloadSize);
            statsMap.put(StoreSize.KEY, storeBefore + mainSize);
            if (mainSize == previous) {
                break;
            }
            previous = mainSize;
        }
        store.guardSpace(null);  // from here on it is a backup, whatever space is left
        Manifests.writeMain(store, manifestPath, manifest);
        // Held from now on: if its manifest goes missing, its rows are kept (BackupStore.missingSnapshots).
        store.holdSnapshots(java.util.Collections.singleton(version));
        store.flush();
        int errors = 0;
        for (Object entry : regions.values()) {
            if (entry instanceof Map && ((Map<?, ?>) entry).containsKey(Manifests.ERROR_KEY)) {
                errors++;
            }
        }
        if (errors > 0) {
            opt.log.accept("WARNING: Backup has " + errors + " region(s) with errors; snapshot " + version + " is incomplete.");
        }
        settleDamage();
        return version;
    }

    /**
     * A file that cannot be read now, though it is there (FileOps.Unavailable: a sync tool's
     * online-only file that does not download): the backup stops, naming it, rather than leave
     * it out or store a region file whole; the next backup reads it again.
     */
    private static IOException unavailable(String key, FileOps.Unavailable e) {
        return new IOException(key + " could not be read: " + e.getMessage() + "; nothing was backed up", e);
    }

    /** Runs tasks on the pool with a bounded window, handing results to the consumer in order. */
    private interface Task {
        Object run(Path path) throws Exception;
    }

    private void runOrdered(ExecutorService pool, List<Path> items, Task task, Consumer<Object> consumer) throws IOException {
        int window = Math.max(2, opt.threads * 3);
        Deque<Future<Object>> pending = new ArrayDeque<>();
        int next = 0;
        try {
            while (next < items.size() || !pending.isEmpty()) {
                while (next < items.size() && pending.size() < window) {
                    final Path item = items.get(next++);
                    pending.add(pool.submit(() -> task.run(item)));
                }
                Future<Object> f = pending.poll();
                consumer.accept(f.get());
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Backup interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("Backup failed: " + cause, cause);
        } finally {
            for (Future<Object> f : pending) {
                f.cancel(true);
            }
        }
    }

    /**
     * The Minecraft version of a Forge world from before 1.9, whose level.dat names none:
     * FML 4.x-8.x numbers itself after it (FML 7.10.99.99 is Minecraft 1.7.10).
     */
    static String fmlMinecraftVersion(Map<String, Object> root) {
        Object fml = root.get("FML");
        Object mods = fml instanceof Map ? ((Map<?, ?>) fml).get("ModList") : null;
        if (mods instanceof List) {
            for (Object m : (List<?>) mods) {
                if (m instanceof Map && "FML".equals(((Map<?, ?>) m).get("ModId"))) {
                    String[] parts = String.valueOf(((Map<?, ?>) m).get("ModVersion")).split("\\.");
                    if (parts.length >= 2 && parts[0].matches("[4-8]") && parts[1].matches("\\d+")) {
                        return "1." + parts[0] + "." + parts[1];
                    }
                }
            }
        }
        return null;
    }

    static Object[] minecraftVersion(Path worldPath) {
        Path levelDat = worldPath.resolve("level.dat");
        if (!Files.exists(levelDat)) {
            levelDat = worldPath.resolve("level.dat_old");  // copied while the game wrote level.dat again
        }
        if (!Files.exists(levelDat)) {
            return new Object[]{null, null};
        }
        try {
            Compression.Container c = Compression.decompressNbtContainer(FileOps.readAllBytes(levelDat));
            Map<String, Object> root = Nbt.parse(c.raw).value;
            Object dataObj = root.containsKey("Data") ? root.get("Data") : root;
            if (!(dataObj instanceof Map)) {
                return new Object[]{null, null};
            }
            Map<?, ?> data = (Map<?, ?>) dataObj;
            String name = null;
            Object ver = data.get("Version");
            if (ver instanceof Map && ((Map<?, ?>) ver).get("Name") instanceof String) {
                name = (String) ((Map<?, ?>) ver).get("Name");
            }
            if (name == null) {
                name = fmlMinecraftVersion(root);
            }
            Object dv = data.get("DataVersion");
            Long dataVersion = dv instanceof Number ? ((Number) dv).longValue() : null;
            return new Object[]{name, dataVersion};
        } catch (Exception e) {
            return new Object[]{null, null};
        }
    }

    // ------------------------------------------------------------------------------
    // Regions
    // ------------------------------------------------------------------------------

    static final class ChunkRow {
        final int x;
        final int z;
        final byte[] data;
        final boolean isDiff;
        final byte[] contentHash;
        final byte[] blobHash;
        /** A diff's compression type: what a restore compresses the chunk with. */
        Integer compression;

        /** A diff version, identified by the hash of the chunk's uncompressed NBT. */
        static ChunkRow diff(int x, int z, byte[] data, byte[] contentHash, int compression) {
            ChunkRow row = new ChunkRow(x, z, data, true, contentHash, null);
            row.compression = compression;
            return row;
        }

        /** A full version (the region file's bytes), identified by the hash of those bytes. */
        static ChunkRow full(int x, int z, byte[] blob, byte[] blobHash) {
            return new ChunkRow(x, z, blob, false, null, blobHash);
        }

        private ChunkRow(int x, int z, byte[] data, boolean isDiff, byte[] contentHash, byte[] blobHash) {
            this.x = x;
            this.z = z;
            this.data = data;
            this.isDiff = isDiff;
            this.contentHash = contentHash;
            this.blobHash = blobHash;
        }
    }

    static final class RegionResult {
        String key;
        /** Not read again: its entry is the previous snapshot's. */
        boolean notRead;
        /** Read as the snapshot before marked it (the rolling read). */
        boolean marked;
        /** The region its chunks are stored under: key, unless Manifests.ROWS_KEY says otherwise. */
        String storedAs;
        /** The source file's length. */
        long sourceBytes;
        /** Set when the file could not be read as a region file: it is backed up as an ordinary file instead. */
        Path unreadable;
        String unreadableReason;
        Map<String, Object> entry = new ChunkMap();
        List<ChunkRow> rows = new ArrayList<>();
        /** Damaged full versions this chunk has the bytes of still: {row, version}. */
        List<Object[]> repairs = new ArrayList<>();
        int storedAgain;
        byte[] timestamps;
        /** The source file's timestamp table (chunk range backups merge it with the previous one). */
        byte[] sourceTable;
        /** The source file's modification time, read before its bytes, and its sample (Manifests.REGION_SAMPLE_KEY). */
        Long mtime;
        String sample;
        /** This snapshot's chunk_volatile row for the region, if any chunk was re-saved. */
        byte[] volatileRow;
        Map<Integer, Map<String, Long>> newVolatile = new TreeMap<>();
        Map<String, Object> volatileMap = new HashMap<>();
        Map<Long, Map<Integer, Map<String, Long>>> prevVolatileRows = new HashMap<>();
        List<String> external = new ArrayList<>();
        List<String> consumedMcc = new ArrayList<>();
        long total, added, addedSize, updated, updatedSize, diff, diffSize, diffWholeSize, unchanged, resaved;
        double time, addedTime, updatedTime, diffTime, unchangedTime;
        ChunkDiffs.VerifyStats verify = new ChunkDiffs.VerifyStats();
    }

    /** True when the snapshot is identical to the previous one (it shares its payload file). */
    public boolean unchanged;

    /** Warnings about this backup, also written to the store log (region files kept as ordinary files). */
    public final List<String> warnings = new ArrayList<>();

    /**
     * The warnings for operators in game (the mods show them in chat): all of them, except
     * that links are named only when they are new or changed since the snapshot before.
     */
    public final List<String> alerts = new ArrayList<>();

    /** .mcc files stored with their oversized chunks, so not again as files. */
    private final List<String> consumedMcc = new ArrayList<>();

    /** What this backup records with its first rows, so a backup after it knows if it was cut off (CutOffBackups). */
    private String writingMarker;

    private void markWriting() {
        if (writingMarker != null) {
            store.setMeta(CutOffBackups.WRITING_KEY, writingMarker);
            writingMarker = null;
        }
    }

    private void writeRegion(RegionResult rr) {
        if (rr.timestamps != null || rr.volatileRow != null || !rr.rows.isEmpty()) {
            markWriting();
        }
        if (!rr.storedAs.equals(rr.key)) {
            rr.entry.put(Manifests.ROWS_KEY, rr.storedAs);
        }
        if (rr.timestamps != null) {
            store.putTimestamps(rr.storedAs, version, rr.timestamps);
        }
        if (rr.volatileRow != null) {
            store.putVolatile(rr.storedAs, version, rr.volatileRow);
            stats.resavedChunksSize += rr.volatileRow.length;
        }
        stats.resavedChunks += rr.resaved;
        consumedMcc.addAll(rr.consumedMcc);
        for (Object[] r : rr.repairs) {
            ChunkRow row = (ChunkRow) r[0];
            store.repairChunk(rr.storedAs, row.x, row.z, (Integer) r[1], row.data);
            repaired++;
        }
        storedAgain += rr.storedAgain;
        for (ChunkRow row : rr.rows) {
            store.putChunk(rr.storedAs, row.x, row.z, version, row.data, row.isDiff, row.contentHash, row.blobHash, row.compression);
        }
        stats.totalChunks += rr.total;
        stats.addedChunks += rr.added;
        stats.addedChunksSize += rr.addedSize;
        stats.updatedChunks += rr.updated;
        stats.updatedChunksSize += rr.updatedSize;
        stats.diffChunks += rr.diff;
        stats.diffChunksSize += rr.diffSize;
        stats.diffChunksWholeSize += rr.diffWholeSize;
        stats.unchangedChunks += rr.unchanged;
        stats.chunksTime += rr.time;
        stats.addedChunksTime += rr.addedTime;
        stats.updatedChunksTime += rr.updatedTime;
        stats.diffChunksTime += rr.diffTime;
        stats.unchangedChunksTime += rr.unchangedTime;
        verifyStats.add(rr.verify);
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** The chunks a region file entry names as there (as a read of the file counts them: not those marked removed). */
    private static int countChunkRefs(Map<?, ?> entry) {
        int n = 0;
        for (Map.Entry<?, ?> c : entry.entrySet()) {
            if (!((String) c.getKey()).startsWith("_") && !Manifests.parseChunkRef(c.getValue()).removed) {
                n++;
            }
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    private RegionResult processRegion(Path source, Path path) throws IOException {
        long regionStart = System.nanoTime();
        RegionResult rr = new RegionResult();
        rr.key = SourceScan.relative(source, path);
        rr.storedAs = regionRows.getOrDefault(rr.key, rr.key);
        try {
            CopyIndex.Entry carried = carried(rr.key);
            long regionSize;
            if (carried != null) {
                rr.mtime = carried.mtime;
                regionSize = carried.size;
            } else {
                BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class);
                rr.mtime = basic.lastModifiedTime().toMillis();
                regionSize = basic.size();
            }
            // A region file Minecraft moved goes on from its old path's entry.
            Object prevEntryObj = freshRows.contains(rr.key) ? null : prevRegions.get(moved.getOrDefault(rr.key, rr.key));
            Map<String, Object> prevEntry = prevEntryObj instanceof Map ? (Map<String, Object>) prevEntryObj : null;
            boolean reusable = prevEntry != null && !prevEntry.containsKey(Manifests.ERROR_KEY)
                    && !prevEntry.containsKey(Manifests.EXTERNAL_KEY);  // its .mcc files may have changed
            boolean marked = reusable && skipBefore != null && Manifests.reread(prevEntry, true);
            if (marked) {
                rereadFiles.incrementAndGet();
                rr.marked = true;
            }
            if (reusable && !marked && opt.range == null && unchanged(rr.mtime, regionSize, Manifests.mtime(prevEntry, true), prevEntry.get(Manifests.FILE_SIZE_KEY))
                    && (carried != null ? carried.sample : sample(path, regionSize)).equals(Manifests.sample(prevEntry, true))) {
                // Not read again: as in the previous snapshot.
                rr.entry = new ChunkMap(prevEntry);
                rr.sample = Manifests.sample(prevEntry, true);
                rr.sourceBytes = regionSize;
                rr.notRead = true;
                skipped(rr.key, regionSize);
                int n = countChunkRefs(prevEntry);
                double t = (System.nanoTime() - regionStart) / 1e9;
                rr.total = n;
                rr.unchanged = n;
                rr.time = t;
                rr.unchangedTime = t;
                return rr;
            }
            if (carried != null) {
                throw new CarriedMismatch(carriedMismatch(rr.key));
            }
            byte[] bytes = FileOps.readAllBytes(path);
            long size = bytes.length;
            rr.sourceBytes = size;
            rr.sample = sample(bytes);
            String fileHash = hex(XXHash.xxh3Digest(bytes));
            if (reusable && !damage.region(rr.storedAs) && fileHash.equals(prevEntry.get(Manifests.FILE_XXH3_KEY))
                    && Long.valueOf(size).equals(prevEntry.get(Manifests.FILE_SIZE_KEY))) {
                rr.entry = new ChunkMap(prevEntry);
                rr.sourceTable = bytes.length >= 2 * RegionFile.SECTOR ? Arrays.copyOfRange(bytes, RegionFile.SECTOR, 2 * RegionFile.SECTOR) : null;
                notReadAgain.add(rr.key);
                int n = countChunkRefs(prevEntry);
                double t = (System.nanoTime() - regionStart) / 1e9;
                rr.total = n;
                rr.unchanged = n;
                rr.time = t;
                rr.unchangedTime = t;
                return rr;
            }
            RegionFile region = new RegionFile(path, bytes);
            BackupStore reader = reader();
            Long timestampsRef = null;
            byte[] table = region.timestampTable();
            rr.sourceTable = table;
            if (table != null) {
                Object prevTs = prevEntry != null ? prevEntry.get(Manifests.TIMESTAMPS_KEY) : null;
                if (prevTs instanceof Long && Arrays.equals(reader.getTimestamps(rr.storedAs, (int) (long) (Long) prevTs), table)) {
                    timestampsRef = (Long) prevTs;
                } else {
                    rr.timestamps = table;
                    timestampsRef = (long) version;
                }
            }
            if (region.isEmpty) {
                rr.entry.put(Manifests.EMPTY_KEY, Boolean.TRUE);
                rr.entry.put(Manifests.FILE_XXH3_KEY, fileHash);
                rr.entry.put(Manifests.FILE_SIZE_KEY, size);
                if (timestampsRef != null) {
                    rr.entry.put(Manifests.TIMESTAMPS_KEY, timestampsRef);
                }
                return rr;
            }
            Map<String, Manifests.Ref> prevRefs = new LinkedHashMap<>();
            if (prevEntry != null) {
                for (Map.Entry<String, Object> e : prevEntry.entrySet()) {
                    if (e.getKey().startsWith("_")) {
                        continue;
                    }
                    Manifests.Ref ref = Manifests.parseChunkRef(e.getValue());
                    if (ref.version != null) {
                        prevRefs.put(e.getKey(), ref);
                    }
                }
            }
            Object prevVolatileObj = prevEntry != null ? prevEntry.get(Manifests.VOLATILE_KEY) : null;
            Map<String, Object> prevVolatile = prevVolatileObj instanceof Map ? (Map<String, Object>) prevVolatileObj : Collections.emptyMap();
            for (RegionFile.Chunk chunk : region.chunks()) {
                // A chunk range backup of a whole world reads only the range's chunks.
                if (opt.range == null || opt.range.contains(rr.key, chunk.x, chunk.z)) {
                    processChunk(rr, reader, prevRefs, prevVolatile, source, path, chunk);
                }
            }
            if (rr.entry.isEmpty()) {
                rr.entry.put(Manifests.EMPTY_KEY, Boolean.TRUE);
            }
            rr.entry.put(Manifests.FILE_XXH3_KEY, fileHash);
            rr.entry.put(Manifests.FILE_SIZE_KEY, size);
            if (timestampsRef != null) {
                rr.entry.put(Manifests.TIMESTAMPS_KEY, timestampsRef);
            }
            if (!rr.newVolatile.isEmpty()) {
                rr.volatileRow = VolatileFields.encodeRow(rr.newVolatile);
            }
            if (!rr.volatileMap.isEmpty()) {
                rr.entry.put(Manifests.VOLATILE_KEY, new ChunkMap(rr.volatileMap).trim());
            }
            if (!rr.external.isEmpty()) {
                Map<String, Object> ext = new HashMap<>();
                for (String c : rr.external) {
                    ext.put(c, Boolean.TRUE);
                }
                rr.entry.put(Manifests.EXTERNAL_KEY, new ArrayList<>(byChunkIndex(ext).keySet()));
            }
            return rr;
        } catch (FileOps.Unavailable e) {
            throw unavailable(rr.key, e);
        } catch (CarriedMismatch e) {
            throw e;
        } catch (Exception | StackOverflowError e) {
            RegionResult failed = new RegionResult();
            failed.key = rr.key;
            failed.unreadable = path;
            failed.unreadableReason = e.getMessage() != null ? e.getMessage() : e.toString();
            return failed;
        }
    }

    /** entries ordered by chunk index (x + 32 z), as manifests list them. */
    static Map<String, Object> byChunkIndex(Map<String, Object> entries) {
        List<String> coords = new ArrayList<>(entries.keySet());
        coords.sort(java.util.Comparator.comparingInt(VolatileFields::chunkIndex));
        Map<String, Object> out = new LinkedHashMap<>();
        for (String c : coords) {
            out.put(c, entries.get(c));
        }
        return out;
    }

    private void processChunk(RegionResult rr, BackupStore reader, Map<String, Manifests.Ref> prevRefs, Map<String, Object> prevVolatile, Path source, Path regionPath,
                              RegionFile.Chunk chunk) throws IOException {
        long t0 = System.nanoTime();
        int x = chunk.x;
        int z = chunk.z;
        String coord = x + "," + z;
        byte[] blob = chunk.blob;
        if (ChunkRestorer.isExternal(blob) && blob.length == 5) {
            // Oversized: stored like any chunk, with the contents of its .mcc file.
            Path mcc = ChunkRestorer.externalChunkPath(regionPath, x, z);
            if (mcc != null && Files.isRegularFile(mcc)) {
                blob = ChunkFinisher.joinExternal(blob, FileOps.readAllBytes(mcc));
                rr.external.add(coord);
                rr.consumedMcc.add(SourceScan.relative(source, mcc));
            }
        }
        byte[] blobHash = XXHash.xxh3Digest(blob);
        Manifests.Ref prev = prevRefs.get(coord);
        String result;
        if (prev == null) {
            rr.rows.add(ChunkRow.full(x, z, blob, blobHash));
            rr.entry.put(coord, (long) version);
            rr.added++;
            rr.addedSize += blob.length;
            result = "added";
        } else {
            BackupStore.VersionInfo prevInfo = reader.chunkInfo(rr.storedAs, x, z, prev.version);
            byte[] raw = null;
            byte[] rawHash = null;
            Replayed prevReplayed = null;
            boolean identical;
            boolean damaged = damage.chunk(rr.storedAs, x, z, prev.version);
            if (prevInfo != null && prevInfo.blobHash != null && Arrays.equals(blobHash, prevInfo.blobHash)) {
                if (damaged) {
                    rr.repairs.add(new Object[]{ChunkRow.full(x, z, blob, blobHash), prev.version});
                    damaged = false;
                }
                identical = true;
            } else if (damaged) {
                identical = false;  // stored whole, whatever it is: nothing leads back to the damage from here
            } else {
                raw = Compression.decompressChunk(blob);
                if (prevInfo != null && prevInfo.contentHash != null) {
                    rawHash = raw != null ? XXHash.xxh3Digest(raw) : null;
                    identical = rawHash != null && Arrays.equals(rawHash, prevInfo.contentHash);
                } else if (prevInfo != null && prevInfo.blobHash != null) {
                    // A full version known only by its bytes: compare uncompressed NBT. Its
                    // replay is the diff base below (a full previous version is always the base).
                    prevReplayed = raw != null ? replayOrNull(reader, rr.storedAs, x, z, prev.version) : null;
                    identical = prevReplayed != null && Arrays.equals(raw, prevReplayed.state.raw());
                } else {
                    // A version with neither hash (a placeholder diff of the store editing tools,
                    // Collector.chunkPlaceholder): compare contents.
                    byte[] prevBlob = Chains.chunkBlob(reader, rr.storedAs, x, z, prev.version);
                    identical = prevBlob != null && (Arrays.equals(prevBlob, blob)
                            || (raw != null && Arrays.equals(raw, Compression.decompressChunk(prevBlob))));
                }
            }
            int compression = blob[4] & 0x7F;
            if (damaged) {
                rr.storedAgain++;
            }
            if (!identical && raw != null) {
                compression = checkCompression(rr, raw, blob);
            }
            Map<String, Long> resaved = null;
            if (!identical && raw != null && !prev.removed
                    && (storedType(reader, rr.storedAs, x, z, prevInfo) & 0xFF) == (blob[4] & 0x7F)) {
                resaved = resavedValues(reader, rr.storedAs, x, z, prev.version, raw);
            }
            Manifests.Ref back = identical || damaged || resaved != null ? null : asInNewest(reader, rr.storedAs, x, z, blobHash, raw, rawHash);
            if (identical || back != null) {
                rr.entry.put(coord, Manifests.sameVersionRef(back != null ? back : prev));
                rr.unchanged++;
                result = "unchanged";
            } else if (resaved != null) {
                // Saved again with only LastUpdate/InhabitedTime changed: keep the stored
                // version and record the two values (unless the previous snapshot has them).
                int chunkIndex = VolatileFields.chunkIndex(coord);
                Object prevRow = prevVolatile.get(coord);
                Map<Integer, Map<String, Long>> prevValues = null;
                if (prevRow instanceof Long) {
                    prevValues = rr.prevVolatileRows.get(prevRow);
                    if (prevValues == null) {
                        byte[] row = reader.getVolatile(rr.storedAs, (int) (long) (Long) prevRow);
                        try {
                            prevValues = row != null ? VolatileFields.decodeRow(row) : Collections.emptyMap();
                        } catch (IOException | RuntimeException e) {
                            prevValues = Collections.emptyMap();  // damaged: written again
                        }
                        rr.prevVolatileRows.put((Long) prevRow, prevValues);
                    }
                }
                if (prevValues != null && resaved.equals(prevValues.get(chunkIndex))) {
                    rr.volatileMap.put(coord, prevRow);
                    rr.unchanged++;
                    result = "unchanged";
                } else {
                    rr.newVolatile.put(chunkIndex, resaved);
                    rr.volatileMap.put(coord, (long) version);
                    rr.resaved++;
                    result = "resaved";
                }
                rr.entry.put(coord, Manifests.sameVersionRef(prev));
            } else {
                Diff diff = null;
                int base = prev.version;
                if (opt.enableDiffs && raw != null) {
                    base = Chains.jumpBase(reader.chunkVersionsSinceFull(rr.storedAs, x, z, prev.version), prev.version);
                    if (damage.chunk(rr.storedAs, x, z, base)) {
                        base = prev.version;  // sound, or this chunk is stored whole
                    }
                    Replayed replayed = base == prev.version && prevReplayed != null ? prevReplayed
                            : replayOrNull(reader, rr.storedAs, x, z, base);
                    if (replayed == null && base != prev.version) {
                        base = prev.version;
                        replayed = replayOrNull(reader, rr.storedAs, x, z, base);
                    }
                    if (replayed != null) {
                        int mismatches = rr.verify.mismatch;
                        diff = ChunkDiffs.computeChunkDiff(replayed.state, replayed.chain.baseBlob, blob, raw,
                                ":" + base, rr.verify, (long) Math.ceil(blob.length * opt.diffThreshold));
                        if (rr.verify.mismatch > mismatches) {
                            rr.verify.sampleMismatch(rr.key + ":" + coord + " (base v" + base + ")");
                        }
                    }
                }
                if (diff != null && diff.serialized.length < blob.length * opt.diffThreshold) {
                    rr.rows.add(ChunkRow.diff(x, z, diff.serialized, rawHash != null ? rawHash : XXHash.xxh3Digest(raw), compression));
                    rr.entry.put(coord, "D:" + version + ":" + base);
                    rr.diff++;
                    rr.diffSize += diff.serialized.length;
                    rr.diffWholeSize += blob.length;
                    result = "diff";
                } else {
                    rr.rows.add(ChunkRow.full(x, z, blob, blobHash));
                    rr.entry.put(coord, (long) version);
                    rr.updated++;
                    rr.updatedSize += blob.length;
                    result = "updated";
                }
            }
        }
        rr.total++;
        double t = (System.nanoTime() - t0) / 1e9;
        rr.time += t;
        switch (result) {
            case "added":
                rr.addedTime += t;
                break;
            case "updated":
                rr.updatedTime += t;
                break;
            case "diff":
                rr.diffTime += t;
                break;
            default:
                rr.unchangedTime += t;
        }
    }

    /**
     * Notes whether a changed chunk compresses again to its own bytes. A restore rebuilds a
     * chunk stored as a diff or as re-saved values and compresses it with Java's zlib, as
     * Minecraft does; a world written with another library (zlib-ng, libdeflate) gets the
     * same data back in other, equally valid bytes. That is the server's doing, not each
     * chunk's, so it is checked on a backup's first changed chunks and then on a sample
     * (recompressing a chunk costs more than diffing it), until one does not; the backup
     * then warns once.
     *
     * <p>An LZ4 chunk is checked every time (LZ4 compresses quickly): lz4-java writes it with
     * its Java compressor on a server and maybe its native library on a client, and the one
     * that reproduces it is the compression code returned, which its diff records.
     *
     * <p>A zlib chunk where Java's zlib is standard is simply checked against it. Where it is
     * not (zlib-ng), the game on this JVM most likely wrote the chunks with it, so it is tried
     * first ({@link Compression#ZLIB_JVM}, restored with that zlib), and the port of standard
     * zlib (code 2) only when it misses, as for a world from another machine; whichever last
     * matched is tried first after that and given to the chunks not checked, so a backup
     * deflates a checked chunk twice only where the writer changes. A chunk neither rebuilds
     * is given ZLIB_JVM, the faster, and ends the checks.
     */
    private int checkCompression(RegionResult rr, byte[] raw, byte[] blob) {
        int type = blob[4] & 0x7F;
        if (type == Compression.LZ4) {
            int compressor = Compression.lz4Compressor(raw, blob);
            if (compressor >= 0) {
                return compressor;
            }
            if (!compressedDifferently) {
                compressedDifferently = true;
                rr.verify.compressedDifferently++;
            }
            return type;
        }
        long n = changedChunks.getAndIncrement();
        int zlib = type == 2 && Compression.usesPortedDeflate() ? zlibFirst : type;
        if (compressedDifferently || (n >= REBUILD_CHECK_FIRST && n % REBUILD_CHECK_EVERY != 0)) {
            return zlib;
        }
        if (type == 2) {
            int compressor = Compression.zlibCompressor(raw, blob, zlib);
            if (compressor >= 0) {
                zlibFirst = compressor;
                return compressor;
            }
            compressedDifferently = true;
            rr.verify.compressedDifferently++;
            return Compression.usesPortedDeflate() ? Compression.ZLIB_JVM : type;
        }
        if (!Compression.reproducesChunk(raw, blob)) {
            compressedDifferently = true;
            rr.verify.compressedDifferently++;
        }
        return type;
    }

    /**
     * The compression type a stored chunk version is restored with: its diff row's, or a full
     * version's own; -1 if unknown.
     */
    private static int storedType(BackupStore reader, String region, int x, int z, BackupStore.VersionInfo v) {
        return v == null ? -1 : v.isDiff ? (v.compression != null ? v.compression : -1) : reader.chunkType(region, x, z, v.version);
    }

    /**
     * The chunk's LastUpdate/InhabitedTime if it differs from stored version `version` in
     * nothing else, else null. The stored version's two values come from its diffs (or its
     * full version); with them written in, the chunk must hash exactly to the stored version.
     */
    private static Map<String, Long> resavedValues(BackupStore reader, String region, int x, int z, int version, byte[] raw) {
        try {
            VolatileFields.Located located = VolatileFields.locate(raw);
            if (located == null) {
                return null;
            }
            VolatileFields.Stored stored = VolatileFields.storedValues(reader, region, x, z, version, located.prefix);
            if (stored == null || !stored.values.keySet().equals(located.values.keySet())) {
                return null;
            }
            byte[] patched = VolatileFields.patch(raw, located, stored.values);
            boolean same;
            if (stored.fullRaw != null) {
                same = Arrays.equals(patched, stored.fullRaw);
            } else {
                BackupStore.Row row = reader.getChunk(region, x, z, version);
                same = row != null && row.contentHash != null && Arrays.equals(XXHash.xxh3Digest(patched), row.contentHash);
            }
            return same ? new LinkedHashMap<>(located.values) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** A chunk version's chain and its replayed (canonicalized) state. */
    private static final class Replayed {
        final Chains.Chain chain;
        final ChunkDiffs.ChainState state;

        Replayed(Chains.Chain chain, ChunkDiffs.ChainState state) {
            this.chain = chain;
            this.state = state;
        }
    }

    private static Replayed replayOrNull(BackupStore reader, String region, int x, int z, int version) {
        try {
            Chains.Chain chain = Chains.chunkChain(reader, region, x, z, version);
            if (chain == null) {
                return null;
            }
            return new Replayed(chain, ChunkDiffs.replay(chain.baseBlob, chain.diffs));
        } catch (Exception | StackOverflowError e) {
            return null;
        }
    }

    /**
     * Chunk range backup: turns a region's entry (from the source, which may hold only the
     * range's chunks) into the previous snapshot's entry with the range's chunks replaced.
     * In-range chunks the source lacks are marked removed; timestamps, re-saved values and
     * oversized-chunk markers are merged the same way. The file hash and size are dropped,
     * since no file has exactly these chunks.
     */
    @SuppressWarnings("unchecked")
    private void mergeRange(RegionResult rr, ChunkRange range) throws IOException {
        Object prevObj = prevRegions.get(rr.key);
        Map<String, Object> prev = prevObj instanceof Map ? (Map<String, Object>) prevObj : Collections.emptyMap();
        Map<String, Object> merged = new ChunkMap();
        for (Map.Entry<String, Object> e : prev.entrySet()) {
            if (!e.getKey().startsWith("_") && !range.contains(rr.key, e.getKey())) {
                merged.put(e.getKey(), e.getValue());
            }
        }
        for (Map.Entry<String, Object> e : prev.entrySet()) {
            if (!e.getKey().startsWith("_") && range.contains(rr.key, e.getKey()) && !rr.entry.containsKey(e.getKey())) {
                Object marker = Manifests.removedRef(e.getValue());
                if (marker != null) {
                    merged.put(e.getKey(), marker);
                }
            }
        }
        for (Map.Entry<String, Object> e : rr.entry.entrySet()) {
            if (!e.getKey().startsWith("_") && range.contains(rr.key, e.getKey())) {
                merged.put(e.getKey(), e.getValue());
            }
        }
        Map<String, Object> volatileRefs = new HashMap<>();
        Object prevVol = prev.get(Manifests.VOLATILE_KEY);
        if (prevVol instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) prevVol).entrySet()) {
                if (!range.contains(rr.key, e.getKey())) {
                    volatileRefs.put(e.getKey(), e.getValue());
                }
            }
        }
        volatileRefs.putAll(rr.volatileMap);
        Set<String> external = new java.util.TreeSet<>(rr.external);
        if (prev.get(Manifests.EXTERNAL_KEY) instanceof List) {
            for (Object c : (List<Object>) prev.get(Manifests.EXTERNAL_KEY)) {
                if (!range.contains(rr.key, String.valueOf(c))) {
                    external.add(String.valueOf(c));
                }
            }
        }
        byte[] prevTable = prev.get(Manifests.TIMESTAMPS_KEY) instanceof Long
                ? reader().getTimestamps(rr.storedAs, (int) (long) (Long) prev.get(Manifests.TIMESTAMPS_KEY)) : null;
        byte[] table = prevTable != null ? prevTable.clone() : new byte[RegionFile.SECTOR];
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                if (range.contains(rr.key, x, z)) {
                    int i = (x + z * 32) * 4;
                    for (int b = 0; b < 4; b++) {
                        table[i + b] = rr.sourceTable != null && rr.sourceTable.length >= i + 4 ? rr.sourceTable[i + b] : 0;
                    }
                }
            }
        }
        if (prevTable != null && Arrays.equals(prevTable, table)) {
            merged.put(Manifests.TIMESTAMPS_KEY, prev.get(Manifests.TIMESTAMPS_KEY));
            rr.timestamps = null;
        } else {
            merged.put(Manifests.TIMESTAMPS_KEY, (long) version);
            rr.timestamps = table;
        }
        if (!volatileRefs.isEmpty()) {
            merged.put(Manifests.VOLATILE_KEY, new ChunkMap(volatileRefs).trim());
        }
        if (!external.isEmpty()) {
            Map<String, Object> ext = new HashMap<>();
            for (String c : external) {
                ext.put(c, Boolean.TRUE);
            }
            merged.put(Manifests.EXTERNAL_KEY, new ArrayList<>(byChunkIndex(ext).keySet()));
        }
        boolean anyChunk = false;
        for (String k : merged.keySet()) {
            anyChunk |= !k.startsWith("_");
        }
        if (!anyChunk) {
            merged.put(Manifests.EMPTY_KEY, Boolean.TRUE);
        }
        rr.entry = merged;
    }

    /** A dimension's folder from 1.16 on, and in it a region file (region, entities, poi). */
    private static final Pattern DIMENSION_REGION = Pattern.compile(
            "(|.*/)dimensions/([^/]+)/([^/]+)/((?:region|entities|poi)/r\\.-?\\d+\\.-?\\d+\\.mca)");

    /**
     * The path a region file had before Minecraft moved it, or null. 26.1 moved each vanilla
     * dimension's region, entities and poi folders under dimensions/minecraft/&lt;dimension&gt;/:
     * the overworld's from the world's top, the nether's from DIM-1/ and the end's from DIM1/.
     * 1.16 put dimensions added by mods under dimensions/&lt;namespace&gt;/&lt;name&gt;/, where Forge
     * 1.13-1.15 had them at the world's top, &lt;namespace&gt;/&lt;name&gt;/ (before, DIM&lt;number&gt;/,
     * which no name maps to). In any folder, as a server's world_nether/ holds DIM-1/.
     */
    public static String movedFrom(String key) {
        Matcher m = DIMENSION_REGION.matcher(key);
        if (!m.matches()) {
            return null;
        }
        String namespace = m.group(2);
        String dimension = m.group(3);
        if (!namespace.equals("minecraft")) {
            return m.group(1) + namespace + "/" + dimension + "/" + m.group(4);
        }
        String old = dimension.equals("overworld") ? "" : dimension.equals("the_nether") ? "DIM-1/"
                : dimension.equals("the_end") ? "DIM1/" : null;
        return old == null ? null : m.group(1) + old + m.group(4);
    }

    /**
     * Where each region file's chunks are stored (Manifests.ROWS_KEY), before any is read: as
     * the previous snapshot had them; for one Minecraft moved (movedFrom) from a path the source
     * no longer has, with that path's versions, so its chunks diff against them and unchanged
     * ones name them, as if it had not moved. Two region files of a snapshot never share where
     * their chunks are stored: one that would (an old path back beside its moved copy) starts
     * afresh under a name of its own. Chunk range backups move none (they read only some chunks).
     */
    private void planRows(List<String> keys, Set<String> rangeKeys) {
        regionRows.clear();
        moved.clear();
        freshRows.clear();
        Set<String> present = new HashSet<>(keys);
        present.addAll(rangeKeys);
        Map<String, String> claimed = new HashMap<>();
        List<String> movedKeys = new ArrayList<>();
        List<String> others = new ArrayList<>();
        // Those going on from the previous snapshot with chunks first, then those moved.
        for (String key : keys) {
            Object prev = prevRegions.get(key);
            String from = movedFrom(key);
            if (holdsChunks(prev)) {
                String rows = Manifests.rowsRegion(key, prev);
                claimed.put(rows, key);
                if (!rows.equals(key)) {
                    regionRows.put(key, rows);
                }
            } else if (opt.range == null && !(prev instanceof Map) && from != null && !present.contains(from)
                    && holdsChunks(prevRegions.get(from))) {
                movedKeys.add(key);
            } else {
                others.add(key);
            }
        }
        for (String key : rangeKeys) {
            claimed.putIfAbsent(Manifests.rowsRegion(key, prevRegions.get(key)), key);
        }
        for (String key : movedKeys) {
            String from = movedFrom(key);
            String rows = Manifests.rowsRegion(from, prevRegions.get(from));
            if (claimed.putIfAbsent(rows, key) == null) {
                moved.put(key, from);
                if (!rows.equals(key)) {
                    regionRows.put(key, rows);
                }
            } else {
                others.add(key);
            }
        }
        for (String key : others) {
            String rows = Manifests.rowsRegion(key, prevRegions.get(key));
            if (claimed.containsKey(rows)) {
                freshRows.add(key);
                rows = key + "#" + version;
                for (int n = 2; claimed.containsKey(rows); n++) {
                    rows = key + "#" + version + "." + n;
                }
            }
            claimed.put(rows, key);
            if (!rows.equals(key)) {
                regionRows.put(key, rows);
            }
        }
    }

    /** Whether a region file entry names a chunk that is there (not only removed ones). */
    public static boolean holdsChunks(Object entry) {
        if (!(entry instanceof Map) || ((Map<?, ?>) entry).containsKey(Manifests.ERROR_KEY)) {
            return false;
        }
        for (Map.Entry<?, ?> c : ((Map<?, ?>) entry).entrySet()) {
            if (!String.valueOf(c.getKey()).startsWith("_")) {
                Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
                if (ref.version != null && !ref.removed) {
                    return true;
                }
            }
        }
        return false;
    }

    /** What a partial snapshot lists as before (Options.partial): region files, chunks, files. */
    private long carriedRegions;
    private long carriedChunks;
    private long carriedFiles;

    /**
     * A partial snapshot (Options.partial): the region files the source lacks, as in the
     * previous snapshot (not those Minecraft moved: their new path goes on from them), and the
     * chunks cut off of the region file the zip was cut in. No file has exactly what the
     * latter's entry lists, so its whole-file hash, size, time and sample go, as for a chunk
     * range backup.
     */
    @SuppressWarnings("unchecked")
    private void carryMissingRegions(Map<String, Object> regions) {
        Set<String> movedFrom = new HashSet<>(moved.values());
        for (Map.Entry<String, Object> e : prevRegions.entrySet()) {
            if (!regions.containsKey(e.getKey()) && !movedFrom.contains(e.getKey()) && e.getValue() instanceof Map) {
                regions.put(e.getKey(), e.getValue());
                carriedRegions++;
            }
        }
        if (opt.partialRegion == null || opt.lostChunks == null || !(regions.get(opt.partialRegion) instanceof Map)) {
            return;
        }
        String prevKey = moved.getOrDefault(opt.partialRegion, opt.partialRegion);
        Object prevObj = prevRegions.get(prevKey);
        Map<String, Object> entry = (Map<String, Object>) regions.get(opt.partialRegion);
        if (!(prevObj instanceof Map) || !Manifests.rowsRegion(prevKey, prevObj).equals(Manifests.rowsRegion(opt.partialRegion, entry))) {
            return;
        }
        Map<String, Object> prev = (Map<String, Object>) prevObj;
        Object prevVolObj = prev.get(Manifests.VOLATILE_KEY);
        Map<String, Object> prevVol = prevVolObj instanceof Map ? (Map<String, Object>) prevVolObj : Collections.emptyMap();
        Map<String, Object> vol = new HashMap<>();
        if (entry.get(Manifests.VOLATILE_KEY) instanceof Map) {
            vol.putAll((Map<String, Object>) entry.get(Manifests.VOLATILE_KEY));
        }
        Set<String> external = new java.util.TreeSet<>();
        if (entry.get(Manifests.EXTERNAL_KEY) instanceof List) {
            for (Object c : (List<Object>) entry.get(Manifests.EXTERNAL_KEY)) {
                external.add(String.valueOf(c));
            }
        }
        Set<String> prevExternal = new HashSet<>();
        if (prev.get(Manifests.EXTERNAL_KEY) instanceof List) {
            for (Object c : (List<Object>) prev.get(Manifests.EXTERNAL_KEY)) {
                prevExternal.add(String.valueOf(c));
            }
        }
        for (int i : opt.lostChunks) {
            String coord = (i & 31) + "," + (i >> 5);
            Object ref = prev.get(coord);
            if (ref == null || entry.containsKey(coord) || Manifests.parseChunkRef(ref).removed) {
                continue;
            }
            entry.put(coord, ref);
            carriedChunks++;
            if (prevVol.containsKey(coord)) {
                vol.put(coord, prevVol.get(coord));
            }
            if (prevExternal.contains(coord)) {
                external.add(coord);
            }
        }
        if (!vol.isEmpty()) {
            entry.put(Manifests.VOLATILE_KEY, new ChunkMap(vol).trim());
        }
        if (!external.isEmpty()) {
            Map<String, Object> ext = new HashMap<>();
            for (String c : external) {
                ext.put(c, Boolean.TRUE);
            }
            entry.put(Manifests.EXTERNAL_KEY, new ArrayList<>(byChunkIndex(ext).keySet()));
        }
        if (carriedChunks > 0) {
            entry.remove(Manifests.EMPTY_KEY);
        }
        for (String k : new String[]{Manifests.FILE_XXH3_KEY, Manifests.FILE_SIZE_KEY, Manifests.FILE_HASH_KEY,
                Manifests.REGION_MTIME_KEY, Manifests.REGION_SAMPLE_KEY}) {
            entry.remove(k);
        }
    }

    /** A partial snapshot (Options.partial): the files the source lacks, as in the previous snapshot. */
    private void carryMissingFiles(Map<String, Object> otherFiles) {
        for (Map.Entry<String, Object> e : prevFiles.entrySet()) {
            if (!otherFiles.containsKey(e.getKey()) && !e.getKey().startsWith(Manifests.PARTIAL_FOLDER)) {
                otherFiles.put(e.getKey(), e.getValue());
                carriedFiles++;
            }
        }
    }

    /** With restoredFrom: the newest snapshot's region file entries, by the region their chunks are stored under. */
    private final Map<String, Map<String, Object>> newestRegions = new HashMap<>();

    /**
     * With restoredFrom: adds to the previous listing what only the newest snapshot has, as
     * removed. Were it left out, chunks and files that come back would be stored whole again.
     */
    @SuppressWarnings("unchecked")
    private void alsoKnow(int newestVersion) {
        Map<String, Object> newest;
        try {
            newest = Manifests.load(store, newestVersion);
        } catch (IOException e) {
            warn("The newest snapshot cannot be read, so what only it holds is stored again if it comes back: " + e.getMessage());
            return;
        }
        prevRegions = new LinkedHashMap<>(prevRegions);
        prevFiles = new LinkedHashMap<>(prevFiles);
        Map<String, String> byRows = new HashMap<>();
        for (Map.Entry<String, Object> e : prevRegions.entrySet()) {
            byRows.putIfAbsent(Manifests.rowsRegion(e.getKey(), e.getValue()), e.getKey());
        }
        for (Map.Entry<String, Object> e : ((Map<String, Object>) newest.get("regions")).entrySet()) {
            if (!(e.getValue() instanceof Map) || ((Map<?, ?>) e.getValue()).containsKey(Manifests.ERROR_KEY)) {
                continue;
            }
            Map<String, Object> theirs = (Map<String, Object>) e.getValue();
            String rows = Manifests.rowsRegion(e.getKey(), theirs);
            newestRegions.put(rows, theirs);
            String key = byRows.getOrDefault(rows, e.getKey());  // the region file may have moved since (an update)
            Object ours = prevRegions.get(key);
            if (ours != null && (!(ours instanceof Map) || !rows.equals(Manifests.rowsRegion(key, ours)))) {
                continue;
            }
            Map<String, Object> merged = ours == null ? new ChunkMap() : new ChunkMap((Map<String, Object>) ours);
            for (Map.Entry<String, Object> c : theirs.entrySet()) {
                Object marker = c.getKey().startsWith("_") || merged.containsKey(c.getKey()) ? null : Manifests.removedRef(c.getValue());
                if (marker != null) {
                    merged.put(c.getKey(), marker);
                }
            }
            if (merged.isEmpty()) {
                continue;
            }
            if (ours == null && !rows.equals(key)) {
                merged.put(Manifests.ROWS_KEY, rows);
            }
            prevRegions.put(key, merged);
        }
        for (Map.Entry<String, Object> e : ((Map<String, Object>) newest.get("other_files")).entrySet()) {
            String marker = prevFiles.containsKey(e.getKey()) ? null : removedFile(e.getValue());
            if (marker != null) {
                prevFiles.put(e.getKey(), marker);
            }
        }
    }

    /** With restoredFrom: the newest snapshot's version of a chunk that is as that one again, else null. */
    private Manifests.Ref asInNewest(BackupStore reader, String rows, int x, int z, byte[] blobHash, byte[] raw, byte[] rawHash) {
        Map<String, Object> theirs = newestRegions.get(rows);
        Object value = theirs == null ? null : theirs.get(x + "," + z);
        Manifests.Ref ref = value == null ? null : Manifests.parseChunkRef(value);
        BackupStore.VersionInfo info = ref == null || ref.version == null || damage.chunk(rows, x, z, ref.version) ? null
                : reader.chunkInfo(rows, x, z, ref.version);
        if (info == null) {
            return null;
        }
        if (info.blobHash != null && Arrays.equals(info.blobHash, blobHash)) {
            return ref;
        }
        return raw != null && info.contentHash != null
                && Arrays.equals(info.contentHash, rawHash != null ? rawHash : XXHash.xxh3Digest(raw)) ? ref : null;
    }

    private void addRemovedChunks(Map<String, Object> regions) {
        for (Map.Entry<String, Object> e : prevRegions.entrySet()) {
            markRemoved(regions, e.getKey(), e.getKey(), e.getValue());
        }
        // A moved region file's entry goes on from its old path's: its chunks not there now too.
        for (Map.Entry<String, String> e : moved.entrySet()) {
            if (regions.get(e.getKey()) instanceof Map) {
                markRemoved(regions, e.getKey(), e.getValue(), prevRegions.get(e.getValue()));
            }
        }
    }

    /** Marks removed in the region file's entry the chunks its previous entry (prevKey's) has and it lacks. */
    @SuppressWarnings("unchecked")
    private static void markRemoved(Map<String, Object> regions, String key, String prevKey, Object prev) {
        if (!(prev instanceof Map)) {
            return;
        }
        Map<String, Object> prevChunks = (Map<String, Object>) prev;
        Object currentObj = regions.get(key);
        if (currentObj != null && !(currentObj instanceof Map)) {
            return;
        }
        Map<String, Object> current = currentObj instanceof Map ? (Map<String, Object>) currentObj : new ChunkMap();
        if (current.containsKey(Manifests.ERROR_KEY)) {
            return;
        }
        // Removed chunks are marked with the versions they had, where those are stored.
        String prevRows = Manifests.rowsRegion(prevKey, prevChunks);
        if (currentObj == null && !prevRows.equals(key)) {
            current.put(Manifests.ROWS_KEY, prevRows);
        } else if (!prevRows.equals(Manifests.rowsRegion(key, current))) {
            return;
        }
        for (Map.Entry<String, Object> c : prevChunks.entrySet()) {
            if (c.getKey().startsWith("_") || current.containsKey(c.getKey())) {
                continue;
            }
            Object marker = Manifests.removedRef(c.getValue());
            if (marker != null) {
                current.put(c.getKey(), marker);
            }
        }
        if (!current.isEmpty()) {
            regions.put(key, current);
        }
    }

    // ------------------------------------------------------------------------------
    // Other files
    // ------------------------------------------------------------------------------

    static final class FileResult {
        String key;
        /** Not read again: its entry is the previous snapshot's. */
        boolean notRead;
        /** Read as the snapshot before marked it (the rolling read). */
        boolean marked;
        /** The source file's length. */
        long sourceBytes;
        Object entry;
        byte[] data;
        /** The damaged full version this file has the bytes of still, and those: written again if that is a row of its own. */
        int repair;
        byte[] repairData;
        /** The version before is damaged: stored again whole, unless it can be repaired. */
        boolean again;
        /** That version, if it is not repaired by its own bytes: made as the new one, should that have the same content. */
        Integer damaged;
        /** A large file to store in parts (see LargeFiles), read again when it is written. */
        Path large;
        boolean isDiff;
        byte[] hash;
        /** How data is kept (FileEncoding), the file's length, and its mode. */
        int encoding = FileEncoding.RAW;
        Long size;
        Integer mode;
        /** The file's modification time (read before its bytes), the attributes kept (FileAttrs) and its sample (Manifests.SAMPLE_KEY). */
        Long mtime;
        Map<String, String> attrs;
        String sample;
        /** To be read whole by every backup (Manifests.READ_ALWAYS_KEY). */
        boolean readAlways;
        /** The file's bytes, while the writer may still find a stored version with the same content. */
        byte[] raw;
        /** A jar stored by entries, prepared; or its bytes, if it is for the writer to prepare (a large one). */
        JarWriter.Prepared jar;
        byte[] jarBytes;
        /** A large jar for the writer to read and split (its bytes are read once, there), and where it is. */
        Path largeJar;
        Path largeJarPath;
        /** A jar of LargeFiles.THRESHOLD bytes or more that changed: split as writeFile reads it. */
        Path streamedJar;
        String result = "";
        boolean nbt;
        long storedSize;
        /** A diff's size stored whole. */
        long wholeSize;
        double time;
        ChunkDiffs.VerifyStats verify = new ChunkDiffs.VerifyStats();
    }

    private void writeFile(FileResult fr) {
        if (fr.repairData != null) {
            byte[] data = fr.repairData;
            fr.repairData = null;
            if (store.repairFile(fr.key, fr.repair, FileEncoding.encodeFull(data))) {
                repaired++;
                fr.jar = null;
                fr.data = null;
                fr.again = false;
                fr.damaged = null;
                fr.entry = Manifests.fileEntry((long) fr.repair, fr.mode);
                fr.result = "unchanged";
            }
        }
        if (fr.largeJar != null) {
            readLargeJar(fr);
        }
        if (fr.again) {
            storedAgain++;
        }
        byte[] recipe = null;
        if (fr.streamedJar != null) {
            recipe = addJarStreamed(fr);
            if (recipe == null) {
                fr.large = fr.streamedJar;  // not split: stored in parts
            }
            fr.streamedJar = null;
        }
        if (fr.jarBytes != null) {
            recipe = addJarDirectly(fr.jarBytes, "added".equals(fr.result));
            if (recipe == null && fr.largeJarPath != null) {
                fr.large = fr.largeJarPath;  // not split: stored in parts
            } else if (recipe == null) {
                FileEncoding.Encoded encoded = FileEncoding.encodeFull(fr.jarBytes);
                fr.data = encoded.data;
                fr.encoding = encoded.encoding;
                fr.storedSize = encoded.data.length;
                fr.raw = fr.jarBytes;
            }
            fr.jarBytes = null;
        }
        if (fr.large != null || fr.data != null || fr.jar != null || recipe != null) {
            markWriting();
        }
        if (fr.jar != null || recipe != null) {
            try {
                if (recipe == null) {
                    recipe = jars.add(fr.jar, "added".equals(fr.result));
                }
                jars.row(fr.key, version, recipe, fr.hash, fr.size);
                fr.storedSize = recipe.length;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            fr.jar = null;
        } else if (fr.large != null) {
            try {
                LargeFiles.PartWriter parts = new LargeFiles.PartWriter(store);
                byte[] keys = LargeFiles.read(fr.large, parts);
                fr.hash = LargeFiles.contentHash(keys);  // of the bytes stored, should the file have changed since
                store.putFile(fr.key, version, keys, false, fr.hash, true, FileEncoding.RAW, parts.size);
                warn(String.format("%s (%.2f GB) is backed up in parts; if it is a backup or an archive that need not be kept,"
                        + " an ignore rule can leave it out", fr.key, fr.storedSize / 1e9));
            } catch (FileOps.Unavailable e) {
                throw new java.io.UncheckedIOException(unavailable(fr.key, e));
            } catch (SpaceGuard.LowSpace | BackupStore.StoreException e) {
                throw e;  // the store's trouble, not the file's: the backup stops
            } catch (IOException | RuntimeException e) {
                fr.entry = errorEntry(e, fr.large, fr.key);
                fr.result = "";
            }
        } else if (fr.data != null) {
            // Here, in the order snapshots record files, so a file can share the content of
            // one stored earlier in the same snapshot.
            FileEncoding.SameAs same = fr.raw == null ? null : store.findSameContent(fr.key, fr.hash, fr.raw);
            if (same != null && !damage.file(same.path, same.version)) {
                fr.data = FileEncoding.encodeSameAs(same.path, same.version);
                fr.encoding = FileEncoding.SAME_AS;
                fr.isDiff = false;
                fr.entry = Manifests.fileEntry((long) version, fr.mode);
                if (fr.result.equals("diff")) {
                    fr.result = "updated";
                }
                fr.storedSize = fr.data.length;
            }
            fr.raw = null;
            store.putFile(fr.key, version, fr.data, fr.isDiff, fr.hash, false, fr.encoding, fr.size);
        }
        if (fr.damaged != null) {
            damagedFiles.put(fr.key, fr.damaged);
        }
        verifyStats.add(fr.verify);
        if (fr.result.isEmpty()) {
            return;
        }
        Stats s = stats;
        s.totalFiles++;
        s.filesTime += fr.time;
        switch (fr.result) {
            case "added":
                s.addedFiles++;
                s.addedFilesSize += fr.storedSize;
                s.addedFilesTime += fr.time;
                break;
            case "updated":
                s.updatedFiles++;
                s.updatedFilesSize += fr.storedSize;
                s.updatedFilesTime += fr.time;
                break;
            case "diff":
                s.diffFiles++;
                s.diffFilesSize += fr.storedSize;
                s.diffFilesWholeSize += fr.wholeSize;
                s.diffFilesTime += fr.time;
                break;
            default:
                s.unchangedFiles++;
                s.unchangedFilesTime += fr.time;
        }
        if (fr.nbt) {
            s.nbtTotal++;
            s.nbtTime += fr.time;
            switch (fr.result) {
                case "added":
                    s.nbtAdded++;
                    s.nbtAddedSize += fr.storedSize;
                    s.nbtAddedTime += fr.time;
                    break;
                case "updated":
                    s.nbtUpdated++;
                    s.nbtUpdatedSize += fr.storedSize;
                    s.nbtUpdatedTime += fr.time;
                    break;
                case "diff":
                    s.nbtDiff++;
                    s.nbtDiffSize += fr.storedSize;
                    s.nbtDiffTime += fr.time;
                    break;
                default:
                    s.nbtUnchanged++;
                    s.nbtUnchangedTime += fr.time;
            }
        } else {
            s.binTotal++;
            s.binTime += fr.time;
            switch (fr.result) {
                case "added":
                    s.binAdded++;
                    s.binAddedSize += fr.storedSize;
                    s.binAddedTime += fr.time;
                    break;
                case "updated":
                    s.binUpdated++;
                    s.binUpdatedSize += fr.storedSize;
                    s.binUpdatedTime += fr.time;
                    break;
                case "diff":
                    s.binDiff++;
                    s.binDiffSize += fr.storedSize;
                    s.binDiffTime += fr.time;
                    break;
                default:
                    s.binUnchanged++;
                    s.binUnchangedTime += fr.time;
            }
        }
    }

    // ------------------------------------------------------------------------------
    // Files not read again (store format 12)
    // ------------------------------------------------------------------------------

    /**
     * Files whose size and modification time are those the previous snapshot recorded, and
     * modified before the instant this returns, are not read again (files of SAMPLE_MIN bytes
     * or more must also have the same sample): the instant the previous snapshot read its
     * files, less SKIP_MARGIN_MS, as a file changed later has a later time. Null (every file
     * read): with readAll, for a chunk range backup or without a previous snapshot of this
     * format. The rolling read (REREAD_EVERY) reads the rest a little at each backup.
     */
    private Long skipBefore(Map<String, Object> prev) {
        if (opt.readAll || opt.range != null || prev == null) {
            return null;
        }
        Long fullAt = isoMillis(prev.get(Manifests.FULL_READ_AT_KEY));
        long now = opt.createdAt != null ? opt.createdAt.toInstant().toEpochMilli() : System.currentTimeMillis();
        return fullAt == null || now < fullAt ? null : skipBeforeRecorded(prev);
    }

    /** skipBefore by the times a snapshot records (null: it records none). */
    static Long skipBeforeRecorded(Map<String, Object> snapshot) {
        Long readAt = isoMillis(snapshot.get(Manifests.READ_AT_KEY));
        return isoMillis(snapshot.get(Manifests.FULL_READ_AT_KEY)) == null || readAt == null ? null : readAt - SKIP_MARGIN_MS;
    }

    /**
     * The rolling read: marks for the next backup (Manifests.REREAD_KEY) the files and region
     * files it would not read again (copyIndex: unchanged in size and time) that were read
     * longest ago, about a REREAD_EVERY-th of their bytes, and leaves them out of copyIndex,
     * so the mods' copy takes them. By bytes and by when each was last read, so the share stays
     * even as files are added, grow or change (a file read because it changed goes to the back);
     * a file larger than the share is read alone when its turn comes.
     */
    @SuppressWarnings("unchecked")
    private void markRollingRead(Map<String, Object> regions, Map<String, Object> otherFiles) {
        if (REREAD_EVERY <= 0 || opt.partial || copyIndex.isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>(copyIndex.keySet());
        Map<String, Long> lastRead = new HashMap<>();
        long total = 0;
        for (String key : keys) {
            CopyIndex.Entry e = copyIndex.get(key);
            total += e.size;
            Object entry = e.region ? regions.get(key) : otherFiles.get(key);
            Long readIn = Manifests.readIn(entry, e.region);
            if (readIn == null && !e.region && entry != null) {
                Integer stored = Manifests.parseFileRef(entry).version;
                readIn = stored == null ? null : stored.longValue();
            }
            lastRead.put(key, readIn == null ? -1L : readIn);
        }
        keys.sort(java.util.Comparator.comparing((String k) -> lastRead.get(k)).thenComparing(k -> k));
        long share = (total + REREAD_EVERY - 1) / REREAD_EVERY;
        for (String key : keys) {
            if (rereadNextBytes >= share) {
                break;
            }
            CopyIndex.Entry e = copyIndex.get(key);
            Object entry = e.region ? regions.get(key) : otherFiles.get(key);
            if (!(entry instanceof Map)) {
                continue;
            }
            ((Map<String, Object>) entry).put(e.region ? Manifests.REGION_REREAD_KEY : Manifests.REREAD_KEY, Boolean.TRUE);
            copyIndex.remove(key);
            rereadNextFiles++;
            rereadNextBytes += e.size;
        }
    }

    private boolean unchanged(long mtime, long size, Long prevMtime, Object prevSize) {
        return skipBefore != null && prevMtime != null && prevMtime == mtime && mtime < skipBefore
                && prevSize instanceof Long && (Long) prevSize == size;
    }

    /** The files the copy left out as unchanged (Options.carried), for the validation after. */
    public Set<String> carriedKeys() {
        return opt.carried == null ? Collections.<String>emptySet() : opt.carried.files.keySet();
    }

    /** A file the copy left out as unchanged (Options.carried), or null. */
    private CopyIndex.Entry carried(String key) {
        return opt.carried == null ? null : opt.carried.files.get(key);
    }

    private String carriedMismatch(String key) {
        return key + " was left out of the copy as unchanged since snapshot " + opt.carried.version
                + ", but that snapshot does not list it so; the next backup copies every file";
    }

    /** A file the copy left out cannot be taken from the previous snapshot: the backup fails (CopyIndex). */
    public static final class CarriedMismatch extends RuntimeException {
        CarriedMismatch(String message) {
            super(message);
        }
    }

    /**
     * Whether a file unchanged in size and time is not read again, by its sample (java-engine.md
     * "Files not read again"): files under SAMPLE_MIN have none; the rest must have the previous
     * sample. A change that keeps the size, the time and the sample (a file written through a
     * memory map on Windows, as Applied Energistics 2 writes its 1 MiB compass files) is found
     * when the rolling read takes the file, which is then read always (Manifests.READ_ALWAYS_KEY).
     */
    static boolean sampleRuleHolds(long size, String prevSample, String sample) {
        return size < SAMPLE_MIN ? prevSample == null : sample != null && sample.equals(prevSample);
    }

    /** sampleRuleHolds, reading the sample from the file only when it is needed. */
    static boolean fileSkippable(Path path, long size, String prevSample) throws IOException {
        return size < SAMPLE_MIN ? prevSample == null : sample(path, size).equals(prevSample);
    }

    private void skipped(String key, long size) {
        notReadAgain.add(key);
        skippedFiles.incrementAndGet();
        skippedBytes.addAndGet(size);
    }

    /** How many files (and region files) this snapshot did not read again, its private section's not counted. */
    public long filesNotReadAgain() {
        return skippedFiles.get();
    }

    /** Offsets and lengths a sample reads: the first 8 KiB (a region file's header), 4 KiB from the middle, the last 4 KiB. */
    private static long[][] samplePieces(long size) {
        long mid = Math.max(0, size / 2 - SAMPLE_PIECE / 2);
        long tail = Math.max(0, size - SAMPLE_PIECE);
        return new long[][]{{0, Math.min(2L * SAMPLE_PIECE, size)}, {mid, Math.min(SAMPLE_PIECE, size - mid)}, {tail, size - tail}};
    }

    static String sample(byte[] data) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(4 * SAMPLE_PIECE);
        for (long[] piece : samplePieces(data.length)) {
            out.write(data, (int) piece[0], (int) piece[1]);
        }
        return hex(XXHash.xxh3Digest(out.toByteArray()));
    }

    /** As sample(byte[]), reading only the pieces (a file shorter than size has another sample). */
    static String sample(Path path, long size) throws IOException {
        return FileOps.readWithRetries(() -> {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(4 * SAMPLE_PIECE);
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ)) {
                for (long[] piece : samplePieces(size)) {
                    java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate((int) piece[1]);
                    while (buf.hasRemaining() && ch.read(buf, piece[0] + buf.position()) > 0) {
                        // read on
                    }
                    out.write(buf.array(), 0, buf.position());
                }
            }
            return hex(XXHash.xxh3Digest(out.toByteArray()));
        });
    }

    private static String iso(long millis) {
        return java.time.Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static Long isoMillis(Object value) {
        try {
            return value instanceof String ? java.time.OffsetDateTime.parse((String) value).toInstant().toEpochMilli() : null;
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /**
     * The file's permission bits (st_mode & 07777); on Windows 0444 or 0666 by its read-only
     * flag; null if neither can be read.
     */
    static Integer fileMode(Path path) {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path);
            int mode = 0;
            for (PosixFilePermission p : perms) {
                switch (p) {
                    case OWNER_READ:
                        mode |= 0400;
                        break;
                    case OWNER_WRITE:
                        mode |= 0200;
                        break;
                    case OWNER_EXECUTE:
                        mode |= 0100;
                        break;
                    case GROUP_READ:
                        mode |= 040;
                        break;
                    case GROUP_WRITE:
                        mode |= 020;
                        break;
                    case GROUP_EXECUTE:
                        mode |= 010;
                        break;
                    case OTHERS_READ:
                        mode |= 04;
                        break;
                    case OTHERS_WRITE:
                        mode |= 02;
                        break;
                    case OTHERS_EXECUTE:
                        mode |= 01;
                        break;
                    default:
                        break;
                }
            }
            return mode;
        } catch (UnsupportedOperationException e) {
            try {
                DosFileAttributes dos = Files.readAttributes(path, DosFileAttributes.class);
                return dos.isReadOnly() ? 0444 : 0666;
            } catch (IOException | UnsupportedOperationException e2) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
    }

    private FileResult processFile(Path source, Path path) throws IOException {
        FileResult fr = readFile(source, path);
        Object prevInfo = prevFiles.get(fr.key);
        if (prevInfo != null && fr.mtime != null) {
            if (Manifests.readAlways(prevInfo)) {
                fr.readAlways = true;
            } else if (("updated".equals(fr.result) || "diff".equals(fr.result)) && fr.mtime.equals(Manifests.mtime(prevInfo, false))) {
                // Changed, its time not: its times cannot tell it changed (a memory map on
                // Windows writes so), so every backup reads it from now on.
                fr.readAlways = true;
                Log.info("Changed without a new modification time, so read by every backup from now on: " + fr.key);
            }
        }
        return fr;
    }

    private FileResult readFile(Path source, Path path) throws IOException {
        long t0 = System.nanoTime();
        FileResult fr = new FileResult();
        fr.key = SourceScan.relative(source, path);
        try {
            CopyIndex.Entry carried = carried(fr.key);
            Integer mode;
            long size;
            IOException notCopied = opt.unreadable.get(fr.key);
            if (notCopied != null) {
                throw notCopied;
            }
            if (carried != null) {
                mode = carried.mode;
                size = carried.size;
                fr.mtime = carried.mtime;
            } else {
                mode = fileMode(path);
                BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class);
                size = basic.size();
                fr.mtime = basic.lastModifiedTime().toMillis();
            }
            fr.sourceBytes = size;
            Object prevInfo = prevFiles.get(fr.key);
            Manifests.Ref prev = prevInfo == null ? null : Manifests.parseFileRef(prevInfo);
            if (prev != null && prev.version == null) {
                prev = null;
            }
            BackupStore reader = reader();
            boolean marked = prev != null && !prev.removed && skipBefore != null && Manifests.reread(prevInfo, false);
            if (marked) {
                rereadFiles.incrementAndGet();
                fr.marked = true;
            }
            if (prev != null && !prev.removed && skipBefore != null && !Manifests.readAlways(prevInfo) && !marked
                    && unchanged(fr.mtime, size, Manifests.mtime(prevInfo, false), reader.getFileSize(fr.key, prev.version))) {
                String prevSample = Manifests.sample(prevInfo, false);
                if (carried != null ? sampleRuleHolds(size, prevSample, carried.sample)
                        && java.util.Objects.equals(mode, Manifests.parseFileRef(prevInfo).mode)
                        : fileSkippable(path, size, prevSample)) {
                    // Not read again: as in the previous snapshot.
                    fr.entry = Manifests.fileEntry(Manifests.sameVersionRef(prev), mode);
                    fr.attrs = Manifests.attrs(prevInfo);
                    fr.sample = prevSample;
                    fr.result = "unchanged";
                    fr.nbt = ChunkDiffs.isNbtFile(fr.key);
                    fr.notRead = true;
                    skipped(fr.key, size);
                    fr.time = (System.nanoTime() - t0) / 1e9;
                    return fr;
                }
            }
            if (carried != null) {
                throw new CarriedMismatch(carriedMismatch(fr.key));
            }
            if (jars != null && JarLayout.isJarName(fr.key) && size >= JarWriter.PARALLEL_LIMIT
                    && size <= Integer.MAX_VALUE) {
                // By the writer: only one jar this large is in memory at a time, and one of
                // LargeFiles.THRESHOLD or more is not held at all.
                fr.largeJar = path;
                fr.mode = mode;
                fr.time = (System.nanoTime() - t0) / 1e9;
                return fr;
            }
            if (LargeFiles.isLarge(size)) {
                processLargeFile(fr, path, size, mode);
                fr.sample = sample(path, size);
                fr.time = (System.nanoTime() - t0) / 1e9;
                return fr;
            }
            byte[] data = FileOps.readAllBytes(path);
            fr.attrs = FileAttrs.read(path, data);
            fr.sample = data.length >= SAMPLE_MIN ? sample(data) : null;
            byte[] hash = XXHash.xxh3Digest(data);
            boolean identical = false;
            byte[] prevData = null;
            if (prev != null && !prev.removed && damage.file(fr.key, prev.version)) {
                if (Arrays.equals(reader.getFileHash(fr.key, prev.version), hash)) {
                    fr.repair = prev.version;  // the writer writes its bytes again, if they are a row of its own
                    fr.repairData = data;
                }
                fr.again = true;
                fr.damaged = prev.version;
                prev = null;
            }
            boolean prevResolved = false;
            if (prev != null) {
                byte[] storedHash = reader.getFileHash(fr.key, prev.version);
                if (storedHash != null) {
                    identical = Arrays.equals(storedHash, hash);
                } else {
                    prevData = resolveOrNull(reader, fr.key, prev.version);
                    prevResolved = true;
                    identical = prevData != null && Arrays.equals(prevData, data);
                }
            }
            boolean nbtFile = ChunkDiffs.isNbtFile(fr.key) && ChunkDiffs.isNbtData(data);
            fr.nbt = nbtFile;
            fr.hash = hash;
            if (identical) {
                fr.entry = Manifests.fileEntry(Manifests.sameVersionRef(prev), mode);
                fr.result = "unchanged";
            } else if (prev != null && opt.enableDiffs && nbtFile) {
                if (!prevResolved) {
                    prevData = resolveOrNull(reader, fr.key, prev.version);
                }
                Diff diff = null;
                int base = prev.version;
                if (prevData != null) {
                    base = Chains.jumpBase(reader.fileVersions(fr.key, prev.version), prev.version);
                    byte[] baseData;
                    if (base == prev.version) {
                        baseData = prevData;
                    } else {
                        baseData = resolveOrNull(reader, fr.key, base);
                        if (baseData == null) {
                            baseData = prevData;
                            base = prev.version;
                        }
                    }
                    diff = ChunkDiffs.computeFileDiff(baseData, data, ":" + base, fr.verify);
                    if (diff != null && diff.serialized.length < data.length * opt.diffThreshold) {
                        fr.data = diff.serialized;
                        fr.isDiff = true;
                        fr.entry = Manifests.fileEntry("D:" + version + ":" + base, mode);
                        fr.result = "diff";
                        fr.storedSize = diff.serialized.length;
                    }
                }
            } else if (prev != null && opt.enableDiffs && !FileEncoding.alreadyCompressed(data)
                    && Chains.fileChainLength(reader, fr.key, prev.version) < Chains.MAX_FILE_CHAIN) {
                // Append diffs are based on the previous version: a restore of one only joins
                // the bytes each added, so a long chain costs little.
                int base = prev.version;
                byte[] diff = appendDiff(reader, fr.key, base, data);
                if (diff != null) {
                    fr.data = diff;
                    fr.isDiff = true;
                    fr.entry = Manifests.fileEntry("D:" + version + ":" + base, mode);
                    fr.result = "diff";
                    fr.storedSize = diff.length;
                }
            }
            if (!identical && fr.data == null && opt.enableDiffs && !nbtFile
                    && data.length >= FileEncoding.MIN_OTHER_APPEND_SIZE && !FileEncoding.alreadyCompressed(data)) {
                otherPathAppend(reader, fr, data, mode);
            }
            if (!identical && fr.data == null && jars != null && JarLayout.isJarName(fr.key)) {
                fr.jar = prepareJar(data, reader);
            }
            boolean byEntries = fr.jar != null;
            if (!identical && byEntries) {
                fr.entry = Manifests.fileEntry((long) version, mode);
                fr.result = prev != null ? "updated" : "added";
            } else if (!identical && fr.data == null) {
                FileEncoding.Encoded encoded = FileEncoding.encodeFull(data);
                fr.data = encoded.data;
                fr.encoding = encoded.encoding;
                fr.entry = Manifests.fileEntry((long) version, mode);
                fr.result = prev != null ? "updated" : "added";
                fr.storedSize = encoded.data.length;
            }
            if (!identical) {
                fr.size = (long) data.length;
                fr.mode = mode;
                fr.raw = !byEntries && data.length >= FileEncoding.MIN_DEDUP_SIZE ? data : null;
                if (fr.isDiff) {
                    fr.wholeSize = FileEncoding.encodeFull(data).data.length;
                }
            }
        } catch (FileOps.Unavailable e) {
            throw unavailable(fr.key, e);
        } catch (CarriedMismatch e) {
            throw e;
        } catch (Exception | StackOverflowError e) {
            fr.data = null;
            fr.result = "";
            fr.entry = errorEntry(e, path, fr.key);
        }
        fr.time = (System.nanoTime() - t0) / 1e9;
        return fr;
    }

    /** As prepareJar, for the writer thread: a large jar's recipe, or null to store it as a plain file. */
    private byte[] addJarDirectly(byte[] data, boolean newFile) {
        for (int attempt = 0; ; attempt++) {
            try {
                return jars.addDirect(data, newFile);
            } catch (OutOfMemoryError e) {
                // What it stored so far stays, found by the next try. A large array can also fail
                // for a moment while other threads hold off the garbage collector (Java before 22).
                if (attempt >= JAR_MEMORY_RETRIES || !waitForMemory(attempt)) {
                    Log.warning("A jar is stored whole, as splitting it takes more memory than the engine has (engineMemoryMB)");
                    return null;
                }
            } catch (JarWriter.GroupLost | SpaceGuard.LowSpace | BackupStore.StoreException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                Log.warning("A jar is stored whole: " + e);
                return null;
            }
        }
    }

    private static final int JAR_MEMORY_RETRIES = 3;

    private static boolean waitForMemory(int attempt) {
        try {
            Thread.sleep(200L << attempt);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * A jar of LargeFiles.THRESHOLD bytes or more, split as it is read (JarWriter.addStreamed),
     * its hash that of the bytes read; null to store it in parts, as any large file.
     */
    private byte[] addJarStreamed(FileResult fr) {
        for (int attempt = 0; ; attempt++) {
            try {
                LargeFiles.PartOutputStream read = new LargeFiles.PartOutputStream(null);
                byte[] recipe = jars.addStreamed(fr.streamedJar, "added".equals(fr.result), read);
                if (recipe != null) {
                    read.close();
                    fr.hash = LargeFiles.contentHash(read.keys());
                    fr.size = read.size();
                }
                return recipe;
            } catch (OutOfMemoryError e) {
                if (attempt >= JAR_MEMORY_RETRIES || !waitForMemory(attempt)) {
                    Log.warning("A jar is stored whole, as splitting it takes more memory than the engine has (engineMemoryMB)");
                    return null;
                }
            } catch (JarWriter.GroupLost | SpaceGuard.LowSpace | BackupStore.StoreException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                Log.warning("A jar is stored whole: " + e);
                return null;
            }
        }
    }

    /** A jar's bytes, read again if memory ran out for a moment; null if there is not enough. */
    private static byte[] readJar(Path path) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                return FileOps.readAllBytes(path);
            } catch (OutOfMemoryError e) {
                if (attempt >= JAR_MEMORY_RETRIES || !waitForMemory(attempt)) {
                    return null;
                }
            }
        }
    }

    /**
     * A jar of JarWriter.PARALLEL_LIMIT bytes or more, read once here, in the writer, where only
     * one is in memory at a time: unchanged if its hash is the previous version's, else split
     * (writeFile), or stored as any other file if it cannot be.
     */
    private void readLargeJar(FileResult fr) {
        Path path = fr.largeJar;
        fr.largeJar = null;
        Object prevInfo = prevFiles.get(fr.key);
        Manifests.Ref prev = prevInfo == null ? null : Manifests.parseFileRef(prevInfo);
        if (prev != null && (prev.version == null || !prev.removed && damage.file(fr.key, prev.version))) {
            fr.again = prev.version != null;
            fr.damaged = prev.version;
            prev = null;
        }
        try {
            long fileSize = Files.size(path);
            if (LargeFiles.isLarge(fileSize) && fileSize <= Integer.MAX_VALUE) {
                // Hashed first, so an unchanged one is not split; split by writeFile otherwise.
                fr.hash = LargeFiles.contentHash(LargeFiles.read(path, null));
                fr.sample = sample(path, fileSize);
                if (prev != null && Arrays.equals(store.getFileHash(fr.key, prev.version), fr.hash)) {
                    fr.entry = Manifests.fileEntry(Manifests.sameVersionRef(prev), fr.mode);
                    fr.result = "unchanged";
                    return;
                }
                fr.entry = Manifests.fileEntry((long) version, fr.mode);
                fr.result = prev != null ? "updated" : "added";
                fr.size = fileSize;
                fr.storedSize = fileSize;
                fr.streamedJar = path;
                return;
            }
            byte[] data = readJar(path);
            if (data == null) {
                // Too large to hold now: a large file goes in parts as it is read, without splitting.
                long size = Files.size(path);
                if (!LargeFiles.isLarge(size)) {
                    throw new IOException("not enough memory to read it: raise engineMemoryMB");
                }
                Log.warning("A large jar is stored whole, as splitting it takes more memory than the engine has (engineMemoryMB)");
                processLargeFile(fr, path, size, fr.mode);
                fr.sample = sample(path, size);
                return;
            }
            boolean large = LargeFiles.isLarge(data.length);
            fr.hash = large ? LargeFiles.contentHash(LargeFiles.read(new java.io.ByteArrayInputStream(data), null)) : XXHash.xxh3Digest(data);
            fr.sample = sample(data);
            if (!large) {
                fr.attrs = FileAttrs.read(path, data);
            }
            if (prev != null && Arrays.equals(store.getFileHash(fr.key, prev.version), fr.hash)) {
                fr.entry = Manifests.fileEntry(Manifests.sameVersionRef(prev), fr.mode);
                fr.result = "unchanged";
                return;
            }
            fr.entry = Manifests.fileEntry((long) version, fr.mode);
            fr.result = prev != null ? "updated" : "added";
            fr.size = (long) data.length;
            fr.storedSize = data.length;
            fr.jarBytes = data;
            fr.largeJarPath = large ? path : null;
        } catch (FileOps.Unavailable e) {
            throw new java.io.UncheckedIOException(unavailable(fr.key, e));
        } catch (IOException | RuntimeException e) {
            fr.entry = errorEntry(e, path, fr.key);
            fr.result = "";
        }
    }

    /** A jar's entries, or null to store it as a plain file (it cannot be read as a zip, or an older version cannot be read). */
    private JarWriter.Prepared prepareJar(byte[] data, BackupStore from) {
        try {
            return jars.prepare(data, from);
        } catch (OutOfMemoryError e) {
            Log.warning("A jar is stored whole, as splitting it takes more memory than the engine has (engineMemoryMB)");
            return null;
        } catch (IOException | RuntimeException e) {
            Log.warning("A jar is stored whole: " + e);
            return null;
        }
    }

    /**
     * A large file: hashed part by part here. If it changed, it is stored part by part by
     * writeFile, or as an append diff if it grew by at most a part since its previous
     * version, a large file's too (see LargeFiles).
     */
    private void processLargeFile(FileResult fr, Path path, long size, Integer mode) throws IOException {
        Object prevInfo = prevFiles.get(fr.key);
        Manifests.Ref prev = prevInfo == null ? null : Manifests.parseFileRef(prevInfo);
        if (prev != null && (prev.version == null || !prev.removed && damage.file(fr.key, prev.version))) {
            fr.again = prev.version != null;
            fr.damaged = prev.version;
            prev = null;
        }
        BackupStore reader = reader();
        Integer base = null;
        Long baseSize = null;
        byte[] baseHash = null;
        if (prev != null && opt.enableDiffs && Chains.fileChainLength(reader, fr.key, prev.version) < Chains.MAX_FILE_CHAIN) {
            base = prev.version;
            baseSize = reader.getFileSize(fr.key, base);
            baseHash = reader.getFileHash(fr.key, base);
            if (baseSize == null || baseHash == null || !LargeFiles.isLarge(baseSize)
                    || size <= baseSize || size - baseSize > LargeFiles.PART_SIZE) {
                baseSize = null;
            }
        }
        LargeFiles.Scan scan = LargeFiles.scan(path, baseSize);
        fr.hash = LargeFiles.contentHash(scan.keys);
        if (prev != null && Arrays.equals(reader.getFileHash(fr.key, prev.version), fr.hash)) {
            fr.entry = Manifests.fileEntry(Manifests.sameVersionRef(prev), mode);
            fr.result = "unchanged";
            return;
        }
        if (scan.prefixHash != null && Arrays.equals(scan.prefixHash, baseHash)) {
            byte[] diff = FileEncoding.encodeAppend(base, scan.appended, 0);
            if (diff.length < size * opt.diffThreshold) {
                fr.data = diff;
                fr.isDiff = true;
                fr.size = size;
                fr.entry = Manifests.fileEntry("D:" + version + ":" + base, mode);
                fr.result = "diff";
                fr.storedSize = diff.length;
                fr.wholeSize = size;
                return;
            }
        }
        fr.large = path;
        fr.entry = Manifests.fileEntry((long) version, mode);
        fr.result = prev != null ? "updated" : "added";
        fr.storedSize = size;
    }

    /** The first n items, joined ("a -> b" for map entries), with "..." if there are more. */
    private static String some(java.util.Collection<?> items, int n) {
        List<String> out = new ArrayList<>();
        for (Object o : items) {
            if (out.size() == n) {
                out.add("...");
                break;
            }
            out.add(o instanceof Map.Entry ? ((Map.Entry<?, ?>) o).getKey() + " -> " + ((Map.Entry<?, ?>) o).getValue() : String.valueOf(o));
        }
        return String.join(", ", out);
    }

    private void warn(String warning) {
        warnings.add(warning);
        alerts.add(warning);
        Log.warning(warning);
    }

    /** The symbolic links the snapshot before recorded (none if there is none, or it cannot be read). */
    @SuppressWarnings("unchecked")
    private Map<String, Object> previousLinks(Integer prevVersion) {
        if (prevVersion == null || opt.privateSection) {
            return java.util.Collections.emptyMap();
        }
        try {
            Object meta = Manifests.loadMain(store, prevVersion).get("metadata");
            Object links = meta instanceof Map ? ((Map<String, Object>) meta).get(Manifests.SYMLINKS_KEY) : null;
            return links instanceof Map ? (Map<String, Object>) links : java.util.Collections.emptyMap();
        } catch (IOException | RuntimeException e) {
            return java.util.Collections.emptyMap();
        }
    }

    /**
     * An append diff of data against a stored version of the same file, if data is that
     * version with bytes added at the end (a growing log) and the diff is small enough.
     */
    private byte[] appendDiff(BackupStore reader, String key, int base, byte[] data) {
        // The base's recorded length and hash, without reading it.
        Long baseSize = reader.getFileSize(key, base);
        int length;
        if (baseSize == null) {
            // No recorded length: compare its bytes.
            byte[] baseData = resolveOrNull(reader, key, base);
            if (baseData == null || data.length <= baseData.length || !startsWith(data, baseData)) {
                return null;
            }
            length = baseData.length;
        } else {
            byte[] baseHash;
            if (data.length <= baseSize || (baseHash = reader.getFileHash(key, base)) == null
                    || !Arrays.equals(XXHash.xxh3Digest(data, 0, (int) (long) baseSize), baseHash)) {
                return null;
            }
            length = (int) (long) baseSize;
        }
        byte[] diff = FileEncoding.encodeAppend(base, data, length);
        return diff.length < data.length * opt.diffThreshold ? diff : null;
    }

    /**
     * An append diff of data against another file's version (the previous snapshot's files
     * in the same folder), if data is that version with bytes added: a log renamed on a
     * restart. The longest such version is chosen; its hash must match the first bytes of
     * data, then its bytes.
     */
    private void otherPathAppend(BackupStore reader, FileResult fr, byte[] data, Integer mode) {
        List<Object[]> candidates = sameFolder.get(folder(fr.key));
        if (candidates == null) {
            return;
        }
        List<Object[]> found = new ArrayList<>();  // {size, path, version}
        for (Object[] c : candidates) {
            if (c[0].equals(fr.key)) {
                continue;
            }
            Long size = reader.getFileSize((String) c[0], (Integer) c[1]);
            if (size != null && size >= FileEncoding.MIN_OTHER_APPEND_SIZE && size <= data.length) {
                found.add(new Object[]{size, c[0], c[1]});
            }
        }
        found.sort((a, b) -> {
            int c = Long.compare((Long) b[0], (Long) a[0]);
            if (c == 0) {
                c = ((String) a[1]).compareTo((String) b[1]);
            }
            return c != 0 ? c : Integer.compare((Integer) a[2], (Integer) b[2]);
        });
        for (Object[] c : found) {
            int size = (int) (long) (Long) c[0];
            String other = (String) c[1];
            int otherVersion = (Integer) c[2];
            byte[] hash = reader.getFileHash(other, otherVersion);
            if (hash == null || !Arrays.equals(XXHash.xxh3Digest(data, 0, size), hash)
                    || Chains.fileChainLength(reader, other, otherVersion) >= Chains.MAX_FILE_CHAIN) {
                continue;
            }
            byte[] base = resolveOrNull(reader, other, otherVersion);
            if (base == null || base.length != size || !startsWith(data, base)) {
                continue;
            }
            byte[] diff = FileEncoding.encodeAppendOther(other, otherVersion, data, size);
            if (diff.length < data.length * opt.diffThreshold) {
                fr.data = diff;
                fr.isDiff = true;
                fr.entry = Manifests.fileEntry("D:" + version + ":" + otherVersion, mode);
                fr.result = "diff";
                fr.storedSize = diff.length;
            }
            return;
        }
    }

    /**
     * The entry of a file that could not be read: {"_error": why}, in words a player can act on
     * (the warning and the store's log name the file with it). The payload is not private, so
     * the file's absolute path, which an exception's message often is or holds, becomes its
     * path in the snapshot.
     */
    static Map<String, Object> errorEntry(Throwable e, Path path, String key) {
        String text;
        if (e instanceof java.nio.file.AccessDeniedException) {
            text = "permission denied: this account may not read it";
        } else if (e instanceof java.nio.file.NoSuchFileException) {
            text = "gone while the backup read it";
        } else if (e instanceof java.nio.file.FileSystemException) {
            // Its reason is the system's own words (on Windows: in use by another program, ...).
            String reason = ((java.nio.file.FileSystemException) e).getReason();
            text = reason != null ? reason : "the system refused to read it";
        } else {
            text = e.getMessage() != null ? e.getMessage() : e.toString();
        }
        if (path != null) {
            text = text.replace(path.toAbsolutePath().toString(), key).replace(path.toString(), key);
        }
        Map<String, Object> err = new LinkedHashMap<>();
        err.put(Manifests.ERROR_KEY, text);
        return err;
    }

    private static String folder(String key) {
        int slash = key.lastIndexOf('/');
        return slash < 0 ? "" : key.substring(0, slash);
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] resolveOrNull(BackupStore reader, String key, int version) {
        try {
            return Chains.fileData(reader, key, version);
        } catch (Exception | StackOverflowError e) {
            return null;
        }
    }

    private void addRemovedFiles(Map<String, Object> otherFiles) {
        for (Map.Entry<String, Object> e : prevFiles.entrySet()) {
            String marker = otherFiles.containsKey(e.getKey()) ? null : removedFile(e.getValue());
            if (marker != null) {
                otherFiles.put(e.getKey(), marker);
            }
        }
    }

    /** What names a file gone since the snapshot whose entry this is, or null (it was not stored). */
    private static String removedFile(Object info) {
        if (info instanceof Map && ((Map<?, ?>) info).containsKey(Manifests.ERROR_KEY)) {
            return null;
        }
        Manifests.Ref ref = Manifests.parseFileRef(info);
        if (ref.version == null) {
            return null;
        }
        return ref.isDiff ? "RD:" + (ref.diffPayload != null ? ref.diffPayload : String.valueOf(ref.version)) : "R:" + ref.version;
    }

    // ------------------------------------------------------------------------------
    // Stats
    // ------------------------------------------------------------------------------

    private Map<String, Object> statsMap() {
        Stats s = stats;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total_chunks", s.totalChunks);
        m.put("added_chunks", s.addedChunks);
        m.put("added_chunks_size", s.addedChunksSize);
        m.put("updated_chunks", s.updatedChunks);
        m.put("updated_chunks_size", s.updatedChunksSize);
        m.put("diff_chunks", s.diffChunks);
        m.put("diff_chunks_size", s.diffChunksSize);
        m.put("diff_chunks_whole_size", s.diffChunksWholeSize);
        m.put("unchanged_chunks", s.unchangedChunks);
        m.put("files_not_read_again", skippedFiles.get());
        m.put("bytes_not_read_again", skippedBytes.get());
        m.put("files_reread", rereadFiles.get());
        m.put("files_reread_next", rereadNextFiles);
        m.put("bytes_reread_next", rereadNextBytes);
        m.put("total_chunks_time_sec", s.chunksTime);
        m.put("added_chunks_time_sec", s.addedChunksTime);
        m.put("updated_chunks_time_sec", s.updatedChunksTime);
        m.put("diff_chunks_time_sec", s.diffChunksTime);
        m.put("unchanged_chunks_time_sec", s.unchangedChunksTime);
        Map<String, Object> verify = new LinkedHashMap<>();
        synchronized (verifyStats) {
            verify.put("verified", (long) verifyStats.verified);
            verify.put("mismatch", (long) verifyStats.mismatch);
            verify.put("error", (long) verifyStats.error);
            verify.put("unsupported", (long) verifyStats.unsupported);
            if (verifyStats.compressedDifferently > 0) {
                verify.put("compressed_differently", Boolean.TRUE);
            }
        }
        m.put("diff_verify", verify);
        if (verifyStats.compressedDifferently > 0) {
            Log.warning("This world's chunks are compressed differently from Java's zlib (another library, such as"
                    + " zlib-ng or libdeflate) or from lz4-java. Restores give back the same chunk data, compressed by"
                    + " Java's zlib or lz4-java as Minecraft does; the compressed bytes differ from the original.");
        }
        if (!verifyStats.mismatchSamples.isEmpty()) {
            Log.warning("Verify-on-write: " + verifyStats.mismatch + " chunk(s) or file(s) stored whole because their diff"
                    + " did not rebuild them exactly, for example " + String.join(", ", verifyStats.mismatchSamples));
        }
        m.put("total_files", s.totalFiles);
        m.put("added_files", s.addedFiles);
        m.put("added_files_size", s.addedFilesSize);
        m.put("updated_files", s.updatedFiles);
        m.put("updated_files_size", s.updatedFilesSize);
        m.put("diff_files", s.diffFiles);
        m.put("diff_files_size", s.diffFilesSize);
        m.put("diff_files_whole_size", s.diffFilesWholeSize);
        m.put("unchanged_files", s.unchangedFiles);
        m.put("total_files_time_sec", s.filesTime);
        m.put("added_files_time_sec", s.addedFilesTime);
        m.put("updated_files_time_sec", s.updatedFilesTime);
        m.put("diff_files_time_sec", s.diffFilesTime);
        m.put("unchanged_files_time_sec", s.unchangedFilesTime);
        m.put("nbt_files_total", s.nbtTotal);
        m.put("nbt_files_added", s.nbtAdded);
        m.put("nbt_files_added_size", s.nbtAddedSize);
        m.put("nbt_files_updated", s.nbtUpdated);
        m.put("nbt_files_updated_size", s.nbtUpdatedSize);
        m.put("nbt_files_diff", s.nbtDiff);
        m.put("nbt_files_diff_size", s.nbtDiffSize);
        m.put("nbt_files_unchanged", s.nbtUnchanged);
        m.put("nbt_files_added_time_sec", s.nbtAddedTime);
        m.put("nbt_files_updated_time_sec", s.nbtUpdatedTime);
        m.put("nbt_files_diff_time_sec", s.nbtDiffTime);
        m.put("nbt_files_unchanged_time_sec", s.nbtUnchangedTime);
        m.put("nbt_files_time_sec", s.nbtTime);
        m.put("binary_files_total", s.binTotal);
        m.put("binary_files_added", s.binAdded);
        m.put("binary_files_added_size", s.binAddedSize);
        m.put("binary_files_updated", s.binUpdated);
        m.put("binary_files_updated_size", s.binUpdatedSize);
        m.put("binary_files_diff", s.binDiff);
        m.put("binary_files_diff_size", s.binDiffSize);
        m.put("binary_files_unchanged", s.binUnchanged);
        m.put("binary_files_added_time_sec", s.binAddedTime);
        m.put("binary_files_updated_time_sec", s.binUpdatedTime);
        m.put("binary_files_diff_time_sec", s.binDiffTime);
        m.put("binary_files_unchanged_time_sec", s.binUnchangedTime);
        m.put("binary_files_time_sec", s.binTime);
        if (s.resavedChunks > 0) {  // (only then, to keep every manifest small)
            m.put("resaved_chunks", s.resavedChunks);
            m.put("resaved_chunks_size", s.resavedChunksSize);
        }
        return m;
    }
}
