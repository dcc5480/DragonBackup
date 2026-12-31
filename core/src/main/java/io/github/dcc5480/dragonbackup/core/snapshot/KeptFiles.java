package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What a restore of a world or game folder need not write, as the folder being replaced has it
 * already (java-engine.md, "Restores that write only what differs").
 *
 * <p>The store's copy index names the snapshot the folder on the disk is as, and each file's size
 * and time there. A file still so, whose entry in that snapshot and in the one restored are the
 * same, is read and checked against its hash, and stays (kept). In a region file with other
 * chunks, those the two snapshots share are taken from the file as they are, not rebuilt.
 *
 * <p>The restore writes a record beside the folder it prepares: the kept files, and the copy
 * index of the folder once swapped in. The swap (ModCommands.applyWorldSwap, applyEnvironmentSwap)
 * looks at the kept files again once the game is done with them, restores those that changed since, renames the
 * folders as ever, moves the kept files from the old folder into the restored one, and writes
 * the index, so the next backup reads nothing the restore left or wrote.
 */
public final class KeptFiles {
    private static final long FORMAT = 1;
    /** Larger region files are restored whole: this many bytes would be read at once by each thread. */
    private static final long MAX_SIZE = 64L << 20;

    /** What a look at a file found: it stays, or its chunks (as base's) can be used, or neither (null). */
    static final class Look {
        final boolean keep;
        final RegionFile old;
        final Map<String, Object> base;

        Look(boolean keep, RegionFile old, Map<String, Object> base) {
            this.keep = keep;
            this.old = old;
            this.base = base;
        }

        /** The chunk's bytes in the file on the disk, if entry's is the chunk the file has; else null. */
        byte[] chunk(Map<String, Object> entry, String coord, int x, int z) throws IOException {
            return old != null && sameChunk(entry, base, coord) ? old.chunkBlob(x, z) : null;
        }
    }

    private final BackupStore store;
    private final Path live;
    private final int version;
    private final CopyIndex.Index index;
    private final boolean bundle;
    private final Map<String, Object> base;
    private final Map<String, Object> privateBase;
    /** A file recorded as modified from then on may have changed after it was read: not in the new index. */
    private final long skipBefore;
    private final Map<String, List<Object>> kept = new ConcurrentHashMap<>();
    private final Map<String, CopyIndex.Entry> next = new ConcurrentHashMap<>();
    /** Folders seen: whether each is reached from the folder replaced without going through a link. */
    private final Map<Path, Boolean> plain = new ConcurrentHashMap<>();
    public final AtomicLong keptBytes = new AtomicLong();
    public final AtomicLong chunksReused = new AtomicLong();
    /** Files as the index says by size and time, but not by their hash: damaged, or changed keeping their time. */
    public final AtomicLong notAsRecorded = new AtomicLong();

    private KeptFiles(BackupStore store, Path live, int version, CopyIndex.Index index, boolean bundle, Map<String, Object> base,
                      Map<String, Object> privateBase, long skipBefore) {
        this.store = store;
        this.live = live;
        this.version = version;
        this.index = index;
        this.bundle = bundle;
        this.base = base;
        this.privateBase = privateBase;
        this.skipBefore = skipBefore;
    }

    /**
     * For a restore of version into output, to be swapped into live (world: a world, else a game
     * folder). Nothing is kept, and the
     * record only gives the next copy index, if what live holds is not known (no copy index, or a
     * stale one), or if output is on another drive, where moving the kept files would copy them.
     * Null if the snapshots cannot be looked at.
     */
    @SuppressWarnings("unchecked")
    public static KeptFiles open(BackupStore store, int version, Path live, Path output, boolean world) {
        try {
            CopyIndex.Index index = CopyIndex.read(store.root);
            if (index != null && (!Files.isDirectory(live) || !Files.getFileStore(live).equals(Files.getFileStore(existing(output))))) {
                index = null;
            }
            Map<String, Object> restored = Manifests.load(store, version);
            boolean bundle = world && !((Map<String, Object>) restored.get("other_files")).containsKey("level.dat");
            if (bundle && folders(restored).size() < 2) {
                index = null;  // one world inside another folder: the mods move it up a level
            }
            Map<String, Object> base = index == null ? null : Manifests.load(store, index.version);
            Long skipBefore = SnapshotCreator.skipBeforeRecorded(restored);
            return new KeptFiles(store, live, version, index, bundle, base,
                    base == null ? null : Restorer.privateManifest(store, base),
                    skipBefore == null ? Long.MIN_VALUE : skipBefore);
        } catch (IOException | RuntimeException e) {
            Log.warning("The restore writes every file, as it could not look at what is there already: " + e.getMessage());
            return null;
        }
    }

    private static Path existing(Path p) {
        Path at = p.toAbsolutePath();
        while (!Files.exists(at) && at.getParent() != null) {
            at = at.getParent();
        }
        return at;
    }

    /** The top folders a snapshot's paths are in. */
    @SuppressWarnings("unchecked")
    private static Set<String> folders(Map<String, Object> manifest) {
        Set<String> out = new HashSet<>();
        for (String part : new String[]{"regions", "other_files"}) {
            for (String key : ((Map<String, Object>) manifest.get(part)).keySet()) {
                if (key.indexOf('/') > 0) {
                    out.add(key.substring(0, key.indexOf('/')));
                }
            }
        }
        return out;
    }

    /**
     * Whether file is in the folder replaced itself, not in one a link in it leads to (which a
     * ">" rule backs up through): that is elsewhere, and nothing is moved out of it.
     */
    private boolean inPlainFolder(String key, Path file) {
        Path root = !bundle ? live : live.resolveSibling(key.substring(0, key.indexOf('/')));
        return inPlainFolder(root, file.getParent());
    }

    private boolean inPlainFolder(Path root, Path folder) {
        if (folder.equals(root)) {
            return true;  // may itself be a link: a linked world is swapped where it leads
        }
        Boolean known = plain.get(folder);
        if (known == null) {
            known = inPlainFolder(root, folder.getParent()) && FileOps.isRealDirectory(folder);
            plain.put(folder, known);
        }
        return known;
    }

    /** Where a snapshot's path is now; a snapshot of several world folders has each beside live. */
    private Path place(String key) {
        int slash = key.indexOf('/');
        return !bundle ? live.resolve(key) : slash < 0 ? null : live.resolveSibling(key.substring(0, slash)).resolve(key.substring(slash + 1));
    }

    /** Looks at the file a restore is about to write: see Look; null if it has to write it all. */
    @SuppressWarnings("unchecked")
    Look look(BackupStore reader, boolean privateSection, String key, Object entry, boolean region) {
        Map<String, Object> from = privateSection ? privateBase : base;
        if (index == null || from == null || key.equals("level.dat") || key.endsWith("/level.dat")) {  // what tells a world's folder from others
            return null;
        }
        Object before = ((Map<String, Object>) from.get(region ? "regions" : "other_files")).get(key);
        CopyIndex.Entry e = before == null ? null : index.files.get(key);
        if (e == null && before != null) {
            e = marked(reader, privateSection, key, before, region);
        }
        if (e == null || e.region != region || e.privateSection != privateSection || region && e.diskSize() > MAX_SIZE) {
            return null;
        }
        boolean same = region ? sameRegion(entry, before) : sameFile(entry, before);
        if (!same && !(region && usable(entry) && usable(before))) {
            return null;
        }
        try {
            Path file = place(key);
            if (!inPlainFolder(key, file)) {
                return null;
            }
            BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.size() != e.diskSize() || a.lastModifiedTime().toMillis() != e.mtime
                    || !region && !Objects.equals(SnapshotCreator.fileMode(file), Manifests.parseFileRef(entry).mode)) {
                return null;
            }
            String hash = e.diskHash;
            if (hash == null && region) {
                hash = (String) ((Map<String, Object>) before).get(Manifests.FILE_XXH3_KEY);
            } else if (hash == null) {
                byte[] recorded = reader.getFileHash(key, Manifests.parseFileRef(before).version);
                hash = recorded == null ? null : SnapshotCreator.hex(recorded);
            }
            if (hash == null) {
                return null;
            }
            byte[] bytes = region ? Files.readAllBytes(file) : null;
            if (!SnapshotCreator.hex(region ? XXHash.xxh3Digest(bytes) : LargeFiles.fileHash(file)).equals(hash)) {
                notAsRecorded.incrementAndGet();
                Log.warning("Restored whole, as it is not as it was backed up, though its size and time are: " + key);
                return null;
            }
            if (!same) {
                return new Look(false, new RegionFile(file, bytes), (Map<String, Object>) before);
            }
            List<Object> k = new ArrayList<>();
            k.add(a.size());
            k.add(e.mtime);
            k.add(region ? SnapshotCreator.sample(bytes) : SnapshotCreator.sample(file, a.size()));
            k.add(Manifests.mtime(entry, region));
            kept.put(key, k);
            keptBytes.addAndGet(a.size());
            written(reader, privateSection, key, entry, region, bytes);
            return new Look(true, null, null);
        } catch (IOException | RuntimeException ex) {
            return null;  // gone or unreadable: restored
        }
    }

    /**
     * A file the copy index leaves out only because the rolling read marked it for the next backup to
     * read (SnapshotCreator.markRollingRead), as its snapshot recorded it; else null. It is read here
     * too, so it can stay like the others.
     */
    private static CopyIndex.Entry marked(BackupStore reader, boolean privateSection, String key, Object before, boolean region) {
        Long mtime = Manifests.mtime(before, region);
        if (mtime == null || !Manifests.reread(before, region) || region && !usable(before)) {
            return null;
        }
        Object size;
        Integer mode = null;
        if (region) {
            size = ((Map<?, ?>) before).get(Manifests.FILE_SIZE_KEY);
        } else {
            Manifests.Ref ref = Manifests.parseFileRef(before);
            mode = ref.mode;
            size = ref.version == null || ref.removed ? null : reader.getFileSize(key, ref.version);
        }
        if (!(size instanceof Long)) {
            return null;
        }
        CopyIndex.Entry e = new CopyIndex.Entry((Long) size, mtime, Manifests.sample(before, region), mode, region);
        return privateSection ? e.inPrivateSection() : e;
    }

    /** For the next copy index: a file as it is in the restored world (bytes: a region file's, else null). */
    void written(BackupStore reader, boolean privateSection, String key, Object entry, boolean region, byte[] bytes) {
        Long mtime = Manifests.mtime(entry, region);
        if (mtime == null || mtime >= skipBefore || Manifests.reread(entry, region) || !region && Manifests.readAlways(entry)
                || region && !usable(entry) || key.endsWith(".mcc")) {
            return;
        }
        String sample = Manifests.sample(entry, region);
        CopyIndex.Entry e;
        if (region) {
            Object size = ((Map<?, ?>) entry).get(Manifests.FILE_SIZE_KEY);
            if (!(size instanceof Long) || sample == null || bytes == null) {
                return;
            }
            e = new CopyIndex.Entry((Long) size, mtime, sample, null, true);
            String hash = SnapshotCreator.hex(XXHash.xxh3Digest(bytes));
            if (!hash.equals(((Map<?, ?>) entry).get(Manifests.FILE_XXH3_KEY))) {
                e = e.onDisk(bytes.length, SnapshotCreator.sample(bytes), hash);  // written without the gaps the original had
            }
        } else {
            Manifests.Ref ref = Manifests.parseFileRef(entry);
            Long size = ref.version == null || ref.removed ? null : reader.getFileSize(key, ref.version);
            if (size == null) {
                return;
            }
            e = new CopyIndex.Entry(size, mtime, sample, ref.mode, false);
        }
        next.put(key, privateSection ? e.inPrivateSection() : e);
    }

    /** A region file entry whose chunks can be told apart: read, and none in .mcc files. */
    private static boolean usable(Object entry) {
        return entry instanceof Map && !((Map<?, ?>) entry).containsKey(Manifests.ERROR_KEY)
                && !((Map<?, ?>) entry).containsKey(Manifests.EXTERNAL_KEY);
    }

    @SuppressWarnings("unchecked")
    static boolean sameRegion(Object a, Object b) {
        if (!usable(a) || !usable(b)) {
            return false;
        }
        Map<String, Object> x = (Map<String, Object>) a;
        Map<String, Object> y = (Map<String, Object>) b;
        Set<String> chunks = chunks(x);
        if (!Objects.equals(x.get(Manifests.TIMESTAMPS_KEY), y.get(Manifests.TIMESTAMPS_KEY))
                || !Objects.equals(x.get(Manifests.EMPTY_KEY), y.get(Manifests.EMPTY_KEY)) || !chunks.equals(chunks(y))) {
            return false;
        }
        for (String c : chunks) {
            if (!sameChunk(x, y, c)) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> chunks(Map<String, Object> entry) {
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, Object> c : entry.entrySet()) {
            if (!c.getKey().startsWith("_") && !Manifests.parseChunkRef(c.getValue()).removed) {
                out.add(c.getKey());
            }
        }
        return out;
    }

    /** Whether two entries name the same version of a chunk, with the same re-saved values. */
    static boolean sameChunk(Map<String, Object> a, Map<String, Object> b, String coord) {
        return a.get(coord) != null && a.get(coord).equals(b.get(coord))
                && Objects.equals(a.get(Manifests.ROWS_KEY), b.get(Manifests.ROWS_KEY))
                && Objects.equals(resaved(a, coord), resaved(b, coord));
    }

    private static Object resaved(Map<String, Object> entry, String coord) {
        Object v = entry.get(Manifests.VOLATILE_KEY);
        return v instanceof Map ? ((Map<?, ?>) v).get(coord) : null;
    }

    private static boolean sameFile(Object a, Object b) {
        if (a instanceof Map && ((Map<?, ?>) a).containsKey(Manifests.ERROR_KEY)
                || b instanceof Map && ((Map<?, ?>) b).containsKey(Manifests.ERROR_KEY)) {
            return false;
        }
        Manifests.Ref x = Manifests.parseFileRef(a);
        Manifests.Ref y = Manifests.parseFileRef(b);
        return x.version != null && !x.removed && !y.removed && x.version.equals(y.version) && x.isDiff == y.isDiff
                && Objects.equals(Manifests.attrs(a), Manifests.attrs(b));
    }

    public int count() {
        return kept.size();
    }

    /** Makes the kept files' folders in output, and writes the record for the swap. */
    public void save(Path record, Path output) throws IOException {
        Set<Path> folders = new HashSet<>();
        for (String key : kept.keySet()) {
            Path folder = output.resolve(key).getParent();
            if (folders.add(folder)) {
                Files.createDirectories(folder);
            }
        }
        write(record, store.root, output.toRealPath(), version, skipBefore, kept, next);  // as the swap's state gives it
    }

    private static void write(Path record, Path store, Path output, int version, long skipBefore,
                              Map<String, List<Object>> kept, Map<String, CopyIndex.Entry> next) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", FORMAT);
        m.put("store", store.toString());
        m.put("output", output.toString());
        m.put("version", (long) version);
        m.put("skip_before", skipBefore);
        m.put("kept", new TreeMap<String, Object>(kept));
        m.put("index", CopyIndex.toJson(next));
        Path tmp = record.resolveSibling(record.getFileName() + ".tmp");
        Files.write(tmp, Json.write(m, false).getBytes(StandardCharsets.UTF_8));
        FileOps.replaceDurably(tmp, record);
    }

    // ------------------------------------------------------------------------------
    // The swap
    // ------------------------------------------------------------------------------

    /** A folder a swap replaces, and where the snapshot's paths in it are. */
    public static final class Folder {
        final Path live;
        final Path restored;
        final Path old;
        /** What the snapshot's paths in it start with ("World_nether/", in a snapshot of several world folders), or "". */
        final String prefix;

        public Folder(Path live, Path restored, Path old, String prefix) {
            this.live = live;
            this.restored = restored;
            this.old = old;
            this.prefix = prefix;
        }
    }

    /** A restore's record, as its swap uses it. */
    public static final class Swap {
        private final Path record;
        private final Path output;
        private final List<Folder> folders;
        private final Path store;
        private final int version;
        private final long skipBefore;
        private final Map<String, List<Object>> kept = new TreeMap<>();
        private final Map<String, CopyIndex.Entry> next = new TreeMap<>();

        /** folders: those swapped, given where the restore wrote (which the record names) starts. */
        @SuppressWarnings("unchecked")
        public Swap(Path record, java.util.function.Function<Path, List<Folder>> folders) throws IOException {
            Map<String, Object> m = FileOps.readJsonObject(record);
            if (!Long.valueOf(FORMAT).equals(m.get("format"))) {
                throw new IOException(record + ": not a record of kept files of format " + FORMAT);
            }
            this.record = record;
            this.output = java.nio.file.Paths.get((String) m.get("output"));  // the folder the restore wrote, its paths' start
            this.folders = folders.apply(output);
            this.store = java.nio.file.Paths.get((String) m.get("store"));
            this.version = ((Number) m.get("version")).intValue();
            this.skipBefore = ((Number) m.get("skip_before")).longValue();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) m.get("kept")).entrySet()) {
                Manifests.checkSafeKey(e.getKey());
                kept.put(e.getKey(), (List<Object>) e.getValue());
            }
            next.putAll(CopyIndex.fromJson((Map<String, Object>) m.get("index")));
        }

        /** {live, old, restored} of a kept file. */
        private Path[] places(String key) throws IOException {
            for (Folder f : folders) {
                if (key.startsWith(f.prefix)) {
                    String rel = key.substring(f.prefix.length());
                    return new Path[]{f.live.resolve(rel), f.old.resolve(rel), f.restored.resolve(rel)};
                }
            }
            throw new IOException("a file to keep is in none of the folders swapped: " + key);
        }

        public int count() {
            return kept.size();
        }

        /**
         * Before anything moves, the world closed: restores the kept files that are not as the
         * restore saw them (the game saves loaded chunks as it closes, though saving is off), and
         * those of the folders in whole (which cannot be moved after all). Returns how many.
         */
        public int settle(int threads, java.util.Collection<Path> whole) throws IOException {
            List<String> changed = new ArrayList<>();
            for (Map.Entry<String, List<Object>> e : kept.entrySet()) {
                boolean move = true;
                for (Folder f : folders) {
                    move &= !(whole.contains(f.live) && e.getKey().startsWith(f.prefix));
                }
                if (!move || !asSeen(places(e.getKey())[0], e.getValue())) {
                    changed.add(e.getKey());
                }
            }
            if (changed.isEmpty()) {
                return 0;
            }
            // Beside the record, then each to its place: the restored folders may have moved since (the mods
            // put several world folders beside each other in a restored game folder).
            Path beside = record.resolveSibling(record.getFileName() + ".changed");
            if (Files.exists(beside, LinkOption.NOFOLLOW_LINKS)) {
                FileOps.deleteWithRetries(beside);
            }
            try (BackupStore s = BackupStore.openReadOnly(store)) {
                Restorer.Result r = new Restorer(s, threads, null).restoreSelected(version, beside, changed, changed);
                if (!r.ok()) {
                    throw new IOException("files changed as the world closed could not be restored: " + String.join("; ", r.errors));
                }
            }
            for (String key : changed) {
                Path file = places(key)[2];
                if (!Files.isRegularFile(beside.resolve(key))) {
                    throw new IOException("a file changed as the world closed was not restored: " + key);
                }
                Files.createDirectories(file.getParent());
                Files.deleteIfExists(file);  // from a swap stopped here before
                FileOps.moveWithRetries(beside.resolve(key), file);
                FileOps.force(file);
                FileOps.force(file.getParent());
                kept.remove(key);
                next.remove(key);  // copied by the next backup
            }
            FileOps.deleteWithRetries(beside);
            write(record, store, output, version, skipBefore, kept, next);
            return changed.size();
        }

        /** Entries of the folder swapped that stay where they are after all (game folder): so do the kept files in them. */
        public void leave(java.util.Collection<String> names, java.util.function.Function<String, String> folded) throws IOException {
            Set<String> stay = new HashSet<>();
            for (String name : names) {
                stay.add(folded.apply(name));
            }
            if (kept.keySet().removeIf(key -> stay.contains(folded.apply(key.indexOf('/') < 0 ? key : key.substring(0, key.indexOf('/')))))) {
                write(record, store, output, version, skipBefore, kept, next);
            }
        }

        private static boolean asSeen(Path file, List<Object> k) throws IOException {
            try {
                BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return a.isRegularFile() && a.size() == ((Number) k.get(0)).longValue()
                        && a.lastModifiedTime().toMillis() == ((Number) k.get(1)).longValue()
                        && SnapshotCreator.sample(file, a.size()).equals(k.get(2));
            } catch (NoSuchFileException e) {
                return false;
            }
        }

        /** The folders in place, the kept files move from the old ones into them. Can be run again: a file is in one or the other. */
        public void moveIn() throws IOException {
            Set<Path> touched = new HashSet<>();
            for (Map.Entry<String, List<Object>> e : kept.entrySet()) {
                Path[] p = places(e.getKey());
                if (touched.add(p[0].getParent())) {
                    Files.createDirectories(p[0].getParent());
                }
                moveOnce(p[1], p[0], e.getKey());
                if (e.getValue().get(3) != null) {
                    setTime(p[0], e.getValue().get(3));
                }
                touched.add(p[1].getParent());
            }
            for (Path folder : touched) {
                if (Files.isDirectory(folder)) {
                    FileOps.force(folder);
                }
            }
        }

        /** Undoes moveIn, done or cut short, while the folders are still in place. */
        public void moveBack() throws IOException {
            for (Map.Entry<String, List<Object>> e : kept.entrySet()) {
                Path[] p = places(e.getKey());
                if (Files.exists(p[0], LinkOption.NOFOLLOW_LINKS)) {
                    setTime(p[0], e.getValue().get(1));
                    moveOnce(p[0], p[1], e.getKey());
                }
            }
        }

        private static void moveOnce(Path from, Path to, String key) throws IOException {
            boolean there = Files.exists(to, LinkOption.NOFOLLOW_LINKS);
            if (Files.exists(from, LinkOption.NOFOLLOW_LINKS)) {
                if (there) {
                    FileOps.deleteWithRetries(from);  // a copy across drives cut short before it deleted its source
                } else {
                    FileOps.moveWithRetries(from, to);
                }
            } else if (!there) {
                throw new IOException("a file to keep is gone: " + key);
            }
        }

        private static void setTime(Path file, Object millis) {
            try {
                Files.setLastModifiedTime(file, FileTime.fromMillis(((Number) millis).longValue()));
            } catch (IOException e) {
                // as for a restored file: best effort (another time only means one more copy)
            }
        }

        /** What of folder i is kept, relative to it: Preserve must not take a folder holding some for one that only persists. */
        public java.util.NavigableSet<String> keptIn(int i) {
            java.util.NavigableSet<String> out = new java.util.TreeSet<>();
            String prefix = folders.get(i).prefix;
            for (String key : kept.keySet()) {
                if (key.startsWith(prefix)) {
                    out.add(key.substring(prefix.length()));
                }
            }
            return out;
        }

        /** The folder is as the snapshot now, with the files as the index says: written for the next backup. */
        public void writeIndex() {
            try {
                Integer newest = CopyIndex.latestVersion(store);
                if (newest == null || skipBefore == Long.MIN_VALUE || next.isEmpty()) {
                    CopyIndex.delete(store);
                    return;
                }
                CopyIndex.write(store, version, newest, skipBefore, Long.MAX_VALUE, next);
            } catch (IOException | RuntimeException e) {
                CopyIndex.delete(store);
                Log.warning("Could not write the copy index (the next backup copies every file): " + e.getMessage());
            }
        }
    }

    /** The record's kept paths of folder i while nothing is recorded: none. */
    static java.util.NavigableSet<String> none() {
        return Collections.emptyNavigableSet();
    }
}
