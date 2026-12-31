package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.io.RegionWriter;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.JarGroups;
import io.github.dcc5480.dragonbackup.core.store.PortableNames;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileAttrs;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.SpaceGuard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Restores a snapshot into a directory. */
public final class Restorer {
    /** Outcome counts. */
    public static final class Result {
        public final AtomicLong chunksRestored = new AtomicLong();
        public final AtomicLong chunksFailed = new AtomicLong();
        public final AtomicLong filesRestored = new AtomicLong();
        public final AtomicLong filesFailed = new AtomicLong();
        public final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        /** Region and file keys left out because they equal the earlier snapshot's (restoreTo). */
        public final List<String> skipped = Collections.synchronizedList(new ArrayList<>());
        /** Regions and files not written because the swap replaces or removes them (see leaveOut). */
        public final AtomicLong leftOut = new AtomicLong();
        /** Regions and files there already as in the snapshot, not written again (see compare). */
        public final AtomicLong alreadyThere = new AtomicLong();
        /** Problems that do not fail the restore (the private store missing). */
        public final List<String> warnings = Collections.synchronizedList(new ArrayList<>());

        void add(Result other) {
            chunksRestored.addAndGet(other.chunksRestored.get());
            chunksFailed.addAndGet(other.chunksFailed.get());
            filesRestored.addAndGet(other.filesRestored.get());
            filesFailed.addAndGet(other.filesFailed.get());
            leftOut.addAndGet(other.leftOut.get());
            alreadyThere.addAndGet(other.alreadyThere.get());
            errors.addAll(other.errors);
            skipped.addAll(other.skipped);
            warnings.addAll(other.warnings);
        }

        public boolean ok() {
            return chunksFailed.get() == 0 && filesFailed.get() == 0;
        }
    }

    /** Receives restored files instead of a directory: the path in the world ('/'-separated) and the bytes. */
    public interface Sink {
        void accept(String key, byte[] data) throws IOException;

        /** A large file (see LargeFiles), read part by part; the stream is closed afterwards. */
        void accept(String key, java.io.InputStream data) throws IOException;
    }

    private final BackupStore store;
    private final int threads;
    /** Set while restoreTo runs: nothing is written to disk. */
    private Sink sink;
    private Path output;
    private final Consumer<String> log;
    private final List<BackupStore> readers = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<BackupStore> reader = new ThreadLocal<>();
    /** Told the stored length of each region file and other file as it is done (progress; see {@link #entryBytes}). */
    public java.util.function.LongConsumer onRegionProcessed;
    public java.util.function.LongConsumer onFileProcessed;
    /** Looked at before each region file and other file is written: stops the restore (LowSpace) once too little is free. */
    public SpaceGuard spaceGuard;
    /**
     * Keys not to write to the output folder: what the swap that follows the restore will
     * replace with the current copy or remove (Preserve.replacedOnSwap), so writing it would
     * only cost time and space.
     */
    public java.util.function.Predicate<String> leaveOut;
    /** What the world being replaced has already, which stays there for the swap to move (a restore for a swap), or null. */
    public KeptFiles keep;
    /**
     * The folder restored into has files already (a restore from the command line): those that are
     * as the snapshot has them, by size and hash, are not written again.
     */
    public boolean compare;
    /** This restores a snapshot's private section (restorePrivateSection). */
    private boolean privateSection;
    /** What a full restore does with links that point outside the restored folder (see OutsideLinks). */
    public OutsideLinks outsideLinks = OutsideLinks.REFUSE;

    /**
     * Symbolic links pointing outside the restored folder (--outside-links, the mods'
     * restoreOutsideLinks): links of your own, to folders elsewhere on this computer, or from
     * a store made by someone else, pointing the game at a file it would then write into.
     */
    public enum OutsideLinks {
        /** "off": refuse the restore before writing anything, naming the links (the default). */
        REFUSE,
        /** "ignore": restore without them, naming them in a warning. */
        IGNORE,
        /** "on": make them again too, named in a warning. */
        MAKE;

        /** off, ignore or on (null: off). */
        public static OutsideLinks parse(String value) {
            if (value == null || value.equalsIgnoreCase("off")) {
                return REFUSE;
            }
            if (value.equalsIgnoreCase("ignore")) {
                return IGNORE;
            }
            if (value.equalsIgnoreCase("on")) {
                return MAKE;
            }
            throw new IllegalArgumentException("not off, ignore or on: " + value);
        }
    }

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

    public Result restore(int version, Path output, List<String> onlyRegions) throws IOException {
        Files.createDirectories(output);
        return run(version, output, onlyRegions, null, null, null);
    }

    /** Restores only the given region files and other files (restore-files). */
    public Result restoreSelected(int version, Path output, List<String> regions, List<String> files) throws IOException {
        Files.createDirectories(output);
        return run(version, output, regions, files, null, null);
    }

    /**
     * Restores a snapshot into the sink instead of a directory (restore checks). Regions and
     * files whose entries equal those of skipLike (another snapshot's manifest, may be null)
     * are left out and listed in Result.skipped; regions with .mcc files are always restored.
     */
    public Result restoreTo(int version, Sink sink, Map<String, Object> skipLike) throws IOException {
        return run(version, Paths.get(System.getProperty("java.io.tmpdir"), "dragonbackup-restore-to").toAbsolutePath(),
                null, null, sink, skipLike);
    }

    @SuppressWarnings("unchecked")
    private Result run(int version, Path output, List<String> onlyRegions, List<String> onlyFiles, Sink sink,
                       Map<String, Object> skipLike) throws IOException {
        Map<String, Object> manifest = Manifests.load(store, version);
        this.sink = sink;
        this.output = output;
        Map<String, Object> regions = new TreeMap<>((Map<String, Object>) manifest.get("regions"));
        if (onlyRegions != null) {
            regions.keySet().retainAll(onlyRegions);
        }
        Map<String, Object> files = new TreeMap<>((Map<String, Object>) manifest.get("other_files"));
        for (String key : regions.keySet()) {
            Manifests.checkSafeKey(key);
        }
        for (String key : files.keySet()) {
            Manifests.checkSafeKey(key);
        }
        if (onlyFiles != null) {
            files.keySet().retainAll(onlyFiles);
        } else {
            // A partial snapshot's start of the file its zip was cut in: only when named.
            files.keySet().removeIf(k -> k.startsWith(Manifests.PARTIAL_FOLDER));
        }
        Result result = new Result();
        if (skipLike != null) {
            Map<String, Object> earlierRegions = (Map<String, Object>) skipLike.get("regions");
            Map<String, Object> earlierFiles = (Map<String, Object>) skipLike.get("other_files");
            regions.entrySet().removeIf(e -> {
                boolean same = !(e.getValue() instanceof Map && ((Map<?, ?>) e.getValue()).containsKey(Manifests.EXTERNAL_KEY))
                        && earlierRegions.containsKey(e.getKey()) && Manifests.jsonEquals(e.getValue(), earlierRegions.get(e.getKey()));
                if (same) {
                    result.skipped.add(e.getKey());
                }
                return same;
            });
            files.entrySet().removeIf(e -> {
                boolean same = earlierFiles.containsKey(e.getKey()) && Manifests.jsonEquals(e.getValue(), earlierFiles.get(e.getKey()));
                if (same) {
                    result.skipped.add(e.getKey());
                }
                return same;
            });
        }
        if (sink == null && leaveOut != null) {
            for (Map<String, Object> entries : java.util.Arrays.asList(regions, files)) {
                boolean regionEntries = entries == regions;
                java.util.function.LongConsumer processed = regionEntries ? onRegionProcessed : onFileProcessed;
                entries.entrySet().removeIf(e -> {
                    if (!leaveOut.test(e.getKey())) {
                        return false;
                    }
                    result.leftOut.incrementAndGet();
                    if (processed != null) {
                        processed.accept(entryBytes(store, e.getKey(), e.getValue(), regionEntries));
                    }
                    return true;
                });
            }
        }
        if (sink == null && onlyRegions == null && onlyFiles == null && outsideLinks == OutsideLinks.REFUSE) {
            List<String> outside = outsideLinks(manifest, output.toAbsolutePath().normalize());
            if (!outside.isEmpty()) {
                throw new IOException("Nothing was restored: snapshot " + version + " has " + outside.size() + " symbolic link(s)"
                        + " pointing outside the restored folder: " + String.join(", ", outside) + ". Restore without them with"
                        + " --outside-links ignore (the mods' restoreOutsideLinks: \"ignore\"), or, if they are your own, make them"
                        + " again with --outside-links on (\"on\")");
            }
        }
        if (sink == null && PortableNames.WINDOWS) {
            refuseWindowsNames(regions, result, true);
            refuseWindowsNames(files, result, false);
        }
        if (sink == null && !PortableNames.caseSensitive(output)) {
            refuseCaseClashes(regions, files, result);
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "dragonbackup-restore");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Map.Entry<String, Object> e : regions.entrySet()) {
                futures.add(pool.submit(() -> {
                    checkSpace();
                    KeptFiles.Look now = keep == null || writesNothing(e.getValue(), true) ? null
                            : keep.look(reader(), privateSection, e.getKey(), e.getValue(), true);
                    if (now == null && alreadyThere(e.getKey(), e.getValue(), true)) {
                        result.alreadyThere.incrementAndGet();
                    } else if (now == null || !now.keep) {
                        restoreRegion(e.getKey(), e.getValue(), output, result, now);
                    }
                    if (onRegionProcessed != null) {
                        onRegionProcessed.accept(entryBytes(null, e.getKey(), e.getValue(), true));
                    }
                    return null;
                }));
            }
            for (Map.Entry<String, Object> e : files.entrySet()) {
                futures.add(pool.submit(() -> {
                    checkSpace();
                    Object info = e.getValue();
                    KeptFiles.Look now = keep == null || writesNothing(info, false) ? null
                            : keep.look(reader(), privateSection, e.getKey(), info, false);
                    if (now == null && alreadyThere(e.getKey(), info, false)) {
                        result.alreadyThere.incrementAndGet();
                    } else if (now == null && !(info instanceof Map && ((Map<?, ?>) info).containsKey(Manifests.ERROR_KEY))) {
                        // a deleted file is resolved to no path: its name may not be one this system can hold
                        if (writesNothing(info, false) || restoreFile(reader(), e.getKey(), info, output.resolve(e.getKey()), result, sink)) {
                            result.filesRestored.incrementAndGet();
                            if (keep != null && !writesNothing(info, false)) {
                                keep.written(reader(), privateSection, e.getKey(), info, false, null);
                            }
                        } else {
                            result.filesFailed.incrementAndGet();
                        }
                    }
                    if (onFileProcessed != null) {
                        onFileProcessed.accept(entryBytes(reader(), e.getKey(), info, false));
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
            if (e.getCause() instanceof SpaceGuard.LowSpace) {
                throw (SpaceGuard.LowSpace) e.getCause();
            }
            throw new IOException("Restore failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
            closeReaders();
        }
        if (sink == null && onlyRegions == null && onlyFiles == null) {
            restoreEmptyDirs(manifest, output, result);
        }
        restorePrivateSection(manifest, output, onlyRegions, onlyFiles, sink, result);
        if (sink == null && onlyRegions == null && onlyFiles == null) {
            restoreLinks(manifest, output, result);
        }
        return result;
    }

    /** Store format 12: makes the snapshot's empty folders again (Manifests.EMPTY_DIRS_KEY). */
    private void restoreEmptyDirs(Map<String, Object> manifest, Path output, Result result) {
        Object dirs = manifest.get(Manifests.EMPTY_DIRS_KEY);
        if (!(dirs instanceof List)) {
            return;
        }
        for (Object d : (List<?>) dirs) {
            String key = String.valueOf(d);
            if (leaveOut != null && leaveOut.test(key + "/")) {
                continue;  // the swap keeps what is in its place now
            }
            try {
                Manifests.checkSafeKey(key);
                String problem = PortableNames.WINDOWS ? PortableNames.windowsProblem(key) : null;
                if (problem != null) {
                    result.errors.add("folder " + key + ": not restored, " + problem);
                    continue;
                }
                Files.createDirectories(output.resolve(key));
            } catch (IOException | RuntimeException e) {
                result.errors.add("folder " + key + ": " + message(e));
            }
        }
    }

    private void checkSpace() {
        if (spaceGuard != null && sink == null) {
            spaceGuard.check();
        }
    }

    /**
     * Makes the snapshot's symbolic links again (Manifests.SYMLINKS_KEY; only a store with
     * its private/ folder has them), after everything else is written, and only those that
     * cannot lead outside the restored folder: a relative target whose ".." steps all come
     * first and stay inside it, in a folder that is not itself a link. A store from someone
     * else could otherwise aim a link at any file the game would then write into; the others
     * are listed in a warning, to be made again by hand. With outsideLinks those are made
     * too, still only in a place inside the folder, and named in a warning.
     */
    @SuppressWarnings("unchecked")
    void restoreLinks(Map<String, Object> manifest, Path output, Result result) {
        Object meta = manifest.get("metadata");
        Object links = meta instanceof Map ? ((Map<String, Object>) meta).get(Manifests.SYMLINKS_KEY) : null;
        if (!(links instanceof Map)) {
            return;
        }
        Path root = output.toAbsolutePath().normalize();
        List<String> outside = new ArrayList<>();
        List<String> madeOutside = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Map.Entry<String, Object> e : ((Map<String, Object>) links).entrySet()) {
            String key = e.getKey();
            String target = String.valueOf(e.getValue());
            if (leaveOut != null && leaveOut.test(key)) {
                continue;  // the swap keeps what is in its place now
            }
            Path link;
            try {
                Manifests.checkSafeKey(key);
                link = root.resolve(key).normalize();
            } catch (IOException | RuntimeException ex) {
                failed.add(key + " (not a path inside the folder)");
                continue;
            }
            boolean inside = linkStaysInside(root, link, target);
            if (!inside && !(outsideLinks == OutsideLinks.MAKE && linkPlaceInside(root, link))) {
                outside.add(key + " -> " + target);
                continue;
            }
            try {
                if (Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    failed.add(key + " (something else is in its place)");
                    continue;
                }
                Files.createDirectories(link.getParent());
                Files.createSymbolicLink(link, Paths.get(target));
                if (!inside) {
                    madeOutside.add(key + " -> " + target);
                }
            } catch (IOException | UnsupportedOperationException | SecurityException ex) {
                // Windows makes links only in developer mode or for an administrator.
                failed.add(key + " -> " + target + " (" + ex.getClass().getSimpleName() + ")");
            }
        }
        if (!outside.isEmpty()) {
            result.warnings.add(outside.size() + " symbolic link(s) pointing outside the folder were not made again (make them by hand"
                    + " if they are yours, or allow them with " + (outsideLinks == OutsideLinks.MAKE ? "a place inside the folder"
                    : "--outside-links on or the mods' restoreOutsideLinks") + "): " + String.join(", ", outside));
        }
        if (!madeOutside.isEmpty()) {
            result.warnings.add(madeOutside.size() + " symbolic link(s) pointing outside the folder were made again, as allowed: "
                    + String.join(", ", madeOutside));
        }
        if (!failed.isEmpty()) {
            result.warnings.add(failed.size() + " symbolic link(s) could not be made again: " + String.join(", ", failed));
        }
    }

    /** The snapshot's links (as "path -> target") that restoreLinks would not count as staying inside root. */
    @SuppressWarnings("unchecked")
    private List<String> outsideLinks(Map<String, Object> manifest, Path root) {
        List<String> outside = new ArrayList<>();
        Object meta = manifest.get("metadata");
        Object links = meta instanceof Map ? ((Map<String, Object>) meta).get(Manifests.SYMLINKS_KEY) : null;
        if (links instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) links).entrySet()) {
                String key = e.getKey();
                if (leaveOut != null && leaveOut.test(key)) {
                    continue;
                }
                Path link = root.resolve(key).normalize();
                if (!linkStaysInside(root, link, String.valueOf(e.getValue()))) {
                    outside.add(key + " -> " + e.getValue());
                }
            }
        }
        return outside;
    }

    /** See restoreLinks: whether a link at link (inside root) to target cannot lead outside root. */
    static boolean linkStaysInside(Path root, Path link, String target) {
        if (!linkPlaceInside(root, link)) {
            return false;
        }
        String t = target.replace('\\', '/');
        if (t.isEmpty() || t.startsWith("/") || (t.length() > 1 && t.charAt(1) == ':')) {
            return false;
        }
        boolean climbing = true;
        for (String part : t.split("/")) {
            if (part.equals("..")) {
                if (!climbing) {
                    return false;  // ".." after a name could climb out of what a link inside leads to
                }
            } else if (!part.isEmpty() && !part.equals(".")) {
                climbing = false;
            }
        }
        Path resolved = link.getParent().resolve(t).normalize();
        return resolved.startsWith(root);
    }

    /** Whether link is a place inside root, not root itself, in no folder that is a link. */
    static boolean linkPlaceInside(Path root, Path link) {
        if (!link.startsWith(root) || link.equals(root)) {
            return false;
        }
        for (Path p = link.getParent(); p != null && p.startsWith(root) && !p.equals(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p) || !FileOps.isRealDirectory(p) && Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The length an entry restores to, for progress: a region file's source length as its
     * entry records it, an other file's stored length (0 when unknown, as for a removed file).
     */
    public static long entryBytes(BackupStore store, String key, Object info, boolean region) {
        if (region) {
            Object size = info instanceof Map ? ((Map<?, ?>) info).get(Manifests.FILE_SIZE_KEY) : null;
            return size instanceof Number ? ((Number) size).longValue() : 0;
        }
        Manifests.Ref ref = Manifests.parseFileRef(info);
        if (store == null || ref.version == null || ref.removed) {
            return 0;
        }
        Long size = store.getFileSize(key, ref.version);
        return size != null ? size : 0;
    }

    /**
     * What restoring a snapshot involves, for progress: {region files, other files, their
     * lengths in all}, its private section's included (as {@link #restore} restores it).
     */
    @SuppressWarnings("unchecked")
    public static long[] restoreSize(BackupStore store, Map<String, Object> manifest) throws IOException {
        long[] size = new long[3];
        addSize(store, manifest, size);
        Object meta = manifest.get("metadata");
        Object version = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
        Path privateStore = PrivateData.store(store.root);
        if (version instanceof Number && Files.isDirectory(privateStore)) {
            try (BackupStore priv = PrivateData.openReadOnly(store)) {
                addSize(priv, Manifests.load(priv, ((Number) version).intValue()), size);
            }
        }
        return size;
    }

    @SuppressWarnings("unchecked")
    private static void addSize(BackupStore store, Map<String, Object> manifest, long[] size) {
        Object regions = manifest.get("regions");
        Object files = manifest.get("other_files");
        for (Map.Entry<String, Object> e : regions instanceof Map ? ((Map<String, Object>) regions).entrySet()
                : Collections.<String, Object>emptyMap().entrySet()) {
            if (!(e.getValue() instanceof Map && ((Map<?, ?>) e.getValue()).containsKey(Manifests.ERROR_KEY))) {
                size[0]++;
                size[2] += entryBytes(store, e.getKey(), e.getValue(), true);
            }
        }
        for (Map.Entry<String, Object> e : files instanceof Map ? ((Map<String, Object>) files).entrySet()
                : Collections.<String, Object>emptyMap().entrySet()) {
            if (!(e.getValue() instanceof Map && ((Map<?, ?>) e.getValue()).containsKey(Manifests.ERROR_KEY))) {
                size[1]++;
                size[2] += entryBytes(store, e.getKey(), e.getValue(), false);
            }
        }
    }

    /**
     * The manifest of the private store's snapshot holding a snapshot's private files, or
     * null (none, or the store has no private section).
     */
    public static Map<String, Object> privateManifest(BackupStore store, Map<String, Object> manifest) throws IOException {
        Object meta = manifest.get("metadata");
        Object version = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
        Path privateStore = PrivateData.store(store.root);
        if (!(version instanceof Number) || !Files.isDirectory(privateStore)) {
            return null;
        }
        try (BackupStore priv = PrivateData.openReadOnly(store)) {
            return Manifests.load(priv, ((Number) version).intValue());
        }
    }

    /** The snapshot's private files, from the private store's snapshot it names (see SnapshotCreator.backUpPrivateFiles). */
    private void restorePrivateSection(Map<String, Object> manifest, Path output, List<String> onlyRegions, List<String> onlyFiles,
                                    Sink sink, Result result) throws IOException {
        Object meta = manifest.get("metadata");
        Object version = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
        if (!(version instanceof Number)) {
            return;
        }
        Path privateStore = PrivateData.store(store.root);
        if (!Files.isDirectory(privateStore)) {
            result.warnings.add("this snapshot's private files were not restored: the store has no private section ("
                    + PrivateData.DIR + "/store), as when it was copied without " + PrivateData.DIR + "/");
            return;
        }
        try (BackupStore priv = PrivateData.openReadOnly(store)) {
            Restorer part = new Restorer(priv, threads, log);
            part.onRegionProcessed = onRegionProcessed;
            part.onFileProcessed = onFileProcessed;
            part.spaceGuard = spaceGuard;
            part.leaveOut = leaveOut;
            part.keep = keep;
            part.compare = compare;
            part.privateSection = true;
            part.outsideLinks = outsideLinks;
            result.add(part.run(((Number) version).intValue(), output, onlyRegions, onlyFiles, sink, null));
        }
    }

    /** Leaves out (as failures, by name) entries whose path Windows cannot hold; see PortableNames. */
    private static void refuseWindowsNames(Map<String, Object> entries, Result result, boolean regions) {
        entries.entrySet().removeIf(e -> {
            String problem = PortableNames.windowsProblem(e.getKey());
            if (problem == null || (e.getValue() instanceof Map && ((Map<?, ?>) e.getValue()).containsKey(Manifests.ERROR_KEY))
                    || writesNothing(e.getValue(), regions)) {
                return false;
            }
            result.errors.add((regions ? "region " : "file ") + e.getKey() + ": not restored, " + problem
                    + " (the store was made on another system; restore it on Linux or macOS to get this file)");
            (regions ? result.chunksFailed : result.filesFailed).incrementAndGet();
            return true;
        });
    }

    /**
     * On a disk that does not tell names apart by case, two entries whose paths differ only
     * in case (from a store made on Linux or a case-sensitive disk) would be written to one
     * file, the second silently replacing the first: the first in path order is restored, the
     * others are left out as failures, by name.
     */
    private static void refuseCaseClashes(Map<String, Object> regions, Map<String, Object> files, Result result) {
        Map<String, String> seen = new HashMap<>();
        for (boolean isRegion : new boolean[] {true, false}) {
            Map<String, Object> entries = isRegion ? regions : files;
            for (String key : new TreeSet<>(entries.keySet())) {
                if (writesNothing(entries.get(key), isRegion)) {
                    continue;
                }
                String first = seen.putIfAbsent(PortableNames.folded(key), key);
                if (first == null) {
                    continue;
                }
                entries.remove(key);
                result.errors.add((isRegion ? "region " : "file ") + key + ": not restored, its name differs from " + first
                        + " only in case, which the disk restored to does not tell apart (the store was made on one that does;"
                        + " restore it on such a disk to get both)");
                (isRegion ? result.chunksFailed : result.filesFailed).incrementAndGet();
            }
        }
    }

    /** A file deleted in this snapshot, or a region (not kept as an empty file) whose chunks all were: nothing to write. */
    static boolean writesNothing(Object entry, boolean region) {
        if (!region) {
            return Manifests.parseFileRef(entry).removed;
        }
        if (!(entry instanceof Map)) {
            return true;
        }
        if (Boolean.TRUE.equals(((Map<?, ?>) entry).get(Manifests.EMPTY_KEY))) {
            return false;
        }
        for (Map.Entry<?, ?> c : ((Map<?, ?>) entry).entrySet()) {
            if (!String.valueOf(c.getKey()).startsWith("_") && !Manifests.parseChunkRef(c.getValue()).removed) {
                return false;
            }
        }
        return true;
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
    /** now: the file on the disk whose chunks can be used where they are the same (KeptFiles), or null. */
    private void restoreRegion(String key, Object entryObj, Path output, Result result, KeptFiles.Look now) {
        if (!(entryObj instanceof Map)) {
            return;
        }
        Map<String, Object> entry = (Map<String, Object>) entryObj;
        if (entry.containsKey(Manifests.ERROR_KEY)) {
            log.accept("Skipping " + key + " (error in snapshot)");
            return;
        }
        if (writesNothing(entry, true)) {
            return;
        }
        Path regionPath = output.resolve(key);
        try {
            BackupStore reader = reader();
            String rows = Manifests.rowsRegion(key, entry);
            RegionWriter writer = new RegionWriter();
            ChunkFinisher finisher = new ChunkFinisher(reader, key, entry);
            byte[] table = null;
            Object tsRef = entry.get(Manifests.TIMESTAMPS_KEY);
            if (tsRef instanceof Long) {
                table = reader.getTimestamps(rows, (int) (long) (Long) tsRef);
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
                    blob = now == null ? null : now.chunk(entry, coord, x, z);
                    boolean reused = blob != null;
                    if (reused) {
                        keep.chunksReused.incrementAndGet();
                    } else {
                        blob = Chains.chunkBlob(reader, rows, x, z, ref.version);
                    }
                    if (reused) {
                        // As it is in the world: neither rebuilt nor compressed again.
                    } else if (blob == null) {
                        result.errors.add("chunk " + key + ":" + coord + " v" + ref.version + ": missing from the store or its diff chain is broken");
                    } else {
                        ChunkFinisher.Finished finished = finisher.finish(coord, blob);
                        blob = finished.blob;
                        if (finished.mcc != null) {
                            put(ChunkRestorer.externalChunkPath(regionPath, x, z), finished.mcc);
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
                    Object size = entry.get(Manifests.FILE_SIZE_KEY);
                    if (size instanceof Long && (Long) size == 0) {
                        put(regionPath, new byte[0]);
                    } else {
                        if (table != null) {
                            writer.setTimestampTable(table);
                        }
                        put(regionPath, writer);
                    }
                    applyMeta(regionPath, entry, true);
                }
                return;
            }
            if (table != null) {
                writer.setTimestampTable(table);
            }
            if (keep != null) {
                byte[] bytes = writer.toBytes();
                put(regionPath, bytes);
                keep.written(reader, privateSection, key, entry, true, bytes);
            } else if (compare && Files.isRegularFile(regionPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                // Laid out another way than the original (restored before), it may still be the same.
                byte[] bytes = writer.toBytes();
                if (Files.size(regionPath) != bytes.length || !java.util.Arrays.equals(Files.readAllBytes(regionPath), bytes)) {
                    put(regionPath, bytes);
                }
            } else {
                put(regionPath, writer);
            }
            applyMeta(regionPath, entry, true);
        } catch (Exception e) {
            result.chunksFailed.addAndGet(Math.max(1, entry.size()));
            result.errors.add("region " + key + ": " + message(e));
        }
    }

    /** With compare: whether the file is there as the snapshot has it; its time and mode are then set too. */
    private boolean alreadyThere(String key, Object entry, boolean region) {
        if (!compare || sink != null || keep != null || writesNothing(entry, region)
                || entry instanceof Map && (((Map<?, ?>) entry).containsKey(Manifests.ERROR_KEY) || ((Map<?, ?>) entry).containsKey(Manifests.EXTERNAL_KEY))) {
            return false;
        }
        Path file = output.resolve(key);
        try {
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            Manifests.Ref ref = region ? null : Manifests.parseFileRef(entry);
            Object size = region ? ((Map<?, ?>) entry).get(Manifests.FILE_SIZE_KEY) : ref.version == null ? null : reader().getFileSize(key, ref.version);
            if (!(size instanceof Long) || Files.size(file) != (Long) size) {
                return false;
            }
            Object hash = region ? ((Map<?, ?>) entry).get(Manifests.FILE_XXH3_KEY) : reader().getFileHash(key, ref.version);
            byte[] now = region ? io.github.dcc5480.dragonbackup.core.hash.XXHash.xxh3Digest(Files.readAllBytes(file)) : LargeFiles.fileHash(file);
            if (hash == null || !(hash instanceof byte[] ? java.util.Arrays.equals((byte[]) hash, now) : hash.equals(SnapshotCreator.hex(now)))) {
                return false;
            }
            Long mtime = Manifests.mtime(entry, region);
            if (mtime != null && Files.getLastModifiedTime(file).toMillis() != mtime
                    || !region && entry instanceof Map && ((Map<?, ?>) entry).containsKey(Manifests.ATTRS_KEY)) {
                applyMeta(file, entry, region);
            }
            if (!region && !java.util.Objects.equals(SnapshotCreator.fileMode(file), ref.mode)) {
                applyMode(file, ref.mode);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return false;  // written, which says what is wrong if that fails too
        }
    }

    private void put(Path path, byte[] data) throws IOException {
        if (sink != null) {
            sink.accept(SourceScan.relative(output, path), data);
        } else {
            Files.createDirectories(path.toAbsolutePath().getParent());
            Files.write(path, data);
        }
    }

    private void put(Path path, RegionWriter writer) throws IOException {
        if (sink != null) {
            sink.accept(SourceScan.relative(output, path), writer.toBytes());
        } else {
            writer.write(path);
        }
    }

    private static final String FAT32_LIMIT = " (the disk restored to cannot hold a file this large: FAT32 drives hold"
            + " files up to 4 GB; restore to another disk, or reformat this one as exFAT or NTFS)";

    /** An exception's message without the class name when it has one. */
    static String message(Throwable e) {
        String m = e.getMessage() != null && e instanceof java.io.IOException ? e.getMessage() : e.toString();
        // EFBIG: what a FAT32 drive (4 GB at most per file) says, in any system's words.
        if (m.contains("File too large") || m.contains("file size exceeds the limit")) {
            m += FAT32_LIMIT;
        }
        return m;
    }

    /** Windows says a FAT32 drive is full when a file reaches the 4 GB limit: a file that
     * stopped just short of it on a FAT drive (not exFAT) met that limit. */
    private static boolean atFat32Limit(Path path) {
        try {
            String type = Files.getFileStore(path).type().toUpperCase(java.util.Locale.ROOT);
            return Files.size(path) > 0xFFFFFFFFL - (1 << 20)
                    && (type.equals("FAT") || type.equals("FAT32") || type.equals("VFAT") || type.equals("MSDOS"));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Restores one file entry; true on success (removed entries count as success). */
    public static boolean restoreFile(BackupStore reader, String key, Object info, Path dest, Result result) {
        return restoreFile(reader, key, info, dest, result, null);
    }

    private static boolean restoreFile(BackupStore reader, String key, Object info, Path dest, Result result, Sink sink) {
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
        try (JarGroups.Hold hold = JarGroups.hold(reader, key, ref.version)) {
            BackupStore.Row row = ref.isDiff ? null : reader.getFile(key, ref.version);
            if (row != null && row.parts || ref.isDiff && LargeFiles.isLargeVersion(reader, key, ref.version, null)) {
                // Written as it is rebuilt; a mismatch with the recorded hash throws at the end.
                try (java.io.InputStream in = LargeFiles.openVersion(reader, key, ref.version, true)) {
                    if (sink != null) {
                        sink.accept(key, in);
                        return true;
                    }
                    Files.createDirectories(dest.toAbsolutePath().getParent());
                    Files.copy(in, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                setMeta(dest, info, false);
                applyMode(dest, ref.mode);
                return true;
            }
            byte[] data = row != null && !row.isDiff ? Chains.wholeFile(row, ref.version) : Chains.fileData(reader, key, ref.version);
            if (data == null) {
                if (result != null) {
                    result.errors.add("file " + key + " v" + ref.version + ": missing from the store or its diff chain is broken");
                }
                return false;
            }
            if (sink != null) {
                sink.accept(key, data);
                return true;
            }
            Files.createDirectories(dest.toAbsolutePath().getParent());
            Files.write(dest, data);
            setMeta(dest, info, false);
            applyMode(dest, ref.mode);
            return true;
        } catch (Exception | StackOverflowError e) {
            if (result != null) {
                String m = message(e);
                if (sink == null && e instanceof IOException && !m.endsWith(FAT32_LIMIT) && atFat32Limit(dest)) {
                    m += FAT32_LIMIT;
                }
                result.errors.add("file " + key + " v" + ref.version + ": " + m);
            }
            return false;
        }
    }

    /**
     * Store format 12: a restored file's kept attributes and its modification time, set before
     * its permissions (a read-only file may refuse them after). Best effort, as permissions.
     */
    private void applyMeta(Path path, Object entry, boolean region) {
        if (sink == null) {
            setMeta(path, entry, region);
        }
    }

    static void setMeta(Path path, Object entry, boolean region) {
        if (!region && entry instanceof Map) {
            FileAttrs.apply(path, ((Map<?, ?>) entry).get(Manifests.ATTRS_KEY));
        }
        Long mtime = Manifests.mtime(entry, region);
        if (mtime != null) {
            try {
                Files.setLastModifiedTime(path, FileTime.fromMillis(mtime));
            } catch (IOException | RuntimeException ignored) {
                // best effort, as permissions
            }
        }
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
