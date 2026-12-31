package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Json;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a backup's temporary copy need not copy: the files the next backup would not read
 * again anyway (SnapshotCreator.skipBefore, java-engine.md "Files not read again").
 *
 * <p>After each backup the mods run, the engine writes the store's copy index
 * ({@code private/copy-index.json}, replaced each time): every file and region file it may
 * skip next time (but those the rolling read marked for it to read), with the size,
 * modification time, sample and mode the snapshot recorded, and until when that holds (no
 * limit since the rolling read; an older index names the daily read of everything). Before the next copy, a file
 * still matching it by the same rules SnapshotCreator applies (sample read from the file
 * itself) is left out of the copy and listed in a carried file instead; the engine takes
 * those files' entries from the previous snapshot, checking each against it, and fails the
 * backup (deleting the index, so the next copy takes everything) if one does not match. A
 * stale index (another snapshot since, none, or an older index's daily read due) leaves nothing out.
 * Files in the snapshot's private section are indexed too, marked so (Entry.privateSection):
 * the private snapshot takes those left out from the private snapshot before.
 *
 * <p>After a world restore the index is of the snapshot restored, not the newest (KeptFiles):
 * the world is as that one, so the next backup goes on from it (SnapshotCreator.Options.restoredFrom).
 * Region files a restore wrote have their size, sample and hash on the disk too (Entry.onDisk),
 * as it writes them without the gaps the original had.
 */
public final class CopyIndex {
    static final String FILE = PrivateData.COPY_INDEX;
    private static final long FORMAT = 1;
    /** An older index (before the rolling read) is not used this close to the daily read of everything it names. */
    private static final long DUE_MARGIN_MS = 10L * 60 * 1000;
    private static final Pattern MANIFEST_NAME = Pattern.compile("(.+)_(\\d+)\\.json");

    private CopyIndex() {
    }

    /** One file as the snapshot recorded it. */
    public static final class Entry {
        public final long size;
        public final long mtime;
        public final String sample;
        public final Integer mode;
        public final boolean region;
        /** Recorded in the snapshot's private section (PrivateData.store): taken from there when left out. */
        public final boolean privateSection;
        /** As the file is on the disk, where a restore laid it out another way than the snapshot recorded; else null. */
        final Long diskSize;
        final String diskSample;
        final String diskHash;

        public Entry(long size, long mtime, String sample, Integer mode, boolean region) {
            this(size, mtime, sample, mode, region, false);
        }

        Entry(long size, long mtime, String sample, Integer mode, boolean region, boolean privateSection) {
            this(size, mtime, sample, mode, region, privateSection, null, null, null);
        }

        private Entry(long size, long mtime, String sample, Integer mode, boolean region, boolean privateSection, Long diskSize,
                      String diskSample, String diskHash) {
            this.size = size;
            this.mtime = mtime;
            this.sample = sample;
            this.mode = mode;
            this.region = region;
            this.privateSection = privateSection;
            this.diskSize = diskSize;
            this.diskSample = diskSample;
            this.diskHash = diskHash;
        }

        /** This entry, the file being laid out so on the disk. */
        Entry onDisk(long diskSize, String diskSample, String diskHash) {
            return new Entry(size, mtime, sample, mode, region, privateSection, diskSize, diskSample, diskHash);
        }

        /** This entry, the file being on the disk as before's was (a backup that did not read it). */
        Entry onDiskAs(Entry before) {
            return before == null || before.diskSize == null ? this : onDisk(before.diskSize, before.diskSample, before.diskHash);
        }

        long diskSize() {
            return diskSize != null ? diskSize : size;
        }

        private String diskSample() {
            return diskSize != null ? diskSample : sample;
        }

        /** This entry, as the private section recorded it. */
        Entry inPrivateSection() {
            return new Entry(size, mtime, sample, mode, region, true, diskSize, diskSample, diskHash);
        }

        List<Object> toJson() {
            List<Object> out = new ArrayList<>();
            out.add(size);
            out.add(mtime);
            out.add(sample);
            out.add(mode == null ? null : (long) mode);
            out.add(region ? 1L : 0L);
            if (privateSection || diskSize != null) {
                out.add(privateSection ? 1L : 0L);  // absent in most entries (and in indexes written before)
            }
            if (diskSize != null) {
                out.add(diskSize);
                out.add(diskSample);
                out.add(diskHash);
            }
            return out;
        }

        static Entry fromJson(Object value) {
            List<?> v = (List<?>) value;
            Entry e = new Entry(((Number) v.get(0)).longValue(), ((Number) v.get(1)).longValue(), (String) v.get(2),
                    v.get(3) == null ? null : ((Number) v.get(3)).intValue(), ((Number) v.get(4)).longValue() == 1,
                    v.size() > 5 && ((Number) v.get(5)).longValue() == 1);
            return v.size() > 8 ? e.onDisk(((Number) v.get(6)).longValue(), (String) v.get(7), (String) v.get(8)) : e;
        }
    }

    public static Path path(Path store) {
        return store.resolve(PrivateData.DIR).resolve(FILE);
    }

    /** Deletes a store's index, so its next backup's copy takes everything. */
    public static void delete(Path store) {
        try {
            Files.deleteIfExists(path(store));
        } catch (IOException ignored) {
            // a stale index is caught by its version anyway
        }
    }

    /**
     * Writes the index of the snapshot {@code version}: entries, files it may skip next time;
     * skipBefore and fullReadDue, as SnapshotCreator.skipBefore will work them out then.
     */
    public static void write(Path store, int version, long skipBefore, long fullReadDue, Map<String, Entry> entries) throws IOException {
        write(store, version, version, skipBefore, fullReadDue, entries);
    }

    /** As above; newest: the store's newest snapshot, another than version once version was restored. */
    static void write(Path store, int version, int newest, long skipBefore, long fullReadDue, Map<String, Entry> entries)
            throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("format", FORMAT);
        out.put("version", (long) version);
        if (newest != version) {
            out.put("newest", (long) newest);
        }
        out.put("skip_before", skipBefore);
        out.put("full_read_due", fullReadDue);
        out.put("files", toJson(entries));
        Path target = path(store);
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(FILE + ".tmp");
        Files.write(tmp, Json.write(out, false).getBytes(StandardCharsets.UTF_8));
        FileOps.replaceWithRetries(tmp, target);
    }

    static Map<String, Object> toJson(Map<String, Entry> entries) {
        Map<String, Object> files = new TreeMap<>();
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            files.put(e.getKey(), e.getValue().toJson());
        }
        return files;
    }

    static Map<String, Entry> fromJson(Map<String, Object> files) {
        Map<String, Entry> entries = new java.util.HashMap<>();
        for (Map.Entry<String, Object> e : files.entrySet()) {
            entries.put(e.getKey(), Entry.fromJson(e.getValue()));
        }
        return entries;
    }

    /** Whether the store has a snapshot of this number, by its manifest files. */
    private static boolean hasVersion(Path store, int version) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(store.resolve("snapshots"), "*_" + version + ".json")) {
            return ds.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    /** The newest snapshot's number by the store's manifest files (no database opened), null if none. */
    static Integer latestVersion(Path store) {
        Integer latest = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(store.resolve("snapshots"), "*_*.json")) {
            for (Path p : ds) {
                Matcher m = MANIFEST_NAME.matcher(p.getFileName().toString());
                if (m.matches()) {
                    int v = Integer.parseInt(m.group(2));
                    latest = latest == null ? v : Math.max(latest, v);
                }
            }
        } catch (IOException | NumberFormatException e) {
            return null;
        }
        return latest;
    }

    /**
     * What a copy of the store's next backup may leave out, or null if nothing (no index, a
     * stale one, or an older index's daily read of everything about due). The returned object's test
     * (the folder copied, a path relative to it as the copy filters take it: '/'-separated,
     * folders ending in '/') leaves out a file the next backup would not read again, and
     * close() writes those it left out to carriedOut, for mod-backup's --carried. bundle: the
     * world is several folders backed up together, each under its folder's name.
     */
    static Skips open(Path store, Path carriedOut, boolean bundle) {
        return open(store, carriedOut, bundle, (java.util.function.Function<Path, ScanPolicy.Compiled>) null);
    }

    /** For the mods' copy of a world, by its rules now (as ScanPolicy.worldCopyFilter reads them). JDK types only. */
    public static Skips open(Path store, Path carriedOut, boolean bundle, Path policyFile) {
        return open(store, carriedOut, bundle, root -> {
            try {
                return ScanPolicy.build(root, ScanPolicy.DEFAULT_WORLD_PATTERNS, store, null, null, policyFile, null).compile(root);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
    }

    /**
     * As above; rules: a folder's rules now (null: not looked at). A file they put in the
     * other section than the index has it in (a "?" rule added, or a new default) is not left
     * out, as it has to be read into that section.
     */
    static Skips open(Path store, Path carriedOut, boolean bundle, java.util.function.Function<Path, ScanPolicy.Compiled> rules) {
        Index index = read(store);
        if (index == null || System.currentTimeMillis() > index.fullReadDue - DUE_MARGIN_MS) {
            return null;
        }
        return new Skips(index.version, index.skipBefore, index.files, carriedOut, bundle, rules);
    }

    /** For the engine's own copy of a game folder, by its rules now. */
    public static Skips open(Path store, ScanPolicy.Compiled rules) {
        return open(store, null, false, root -> rules);
    }

    /** An index as written. */
    public static final class Index {
        /** The snapshot the files on the disk are as: the newest, or one restored since. */
        public final int version;
        /** The store's newest snapshot when this was written. */
        public final int newest;
        public final long skipBefore;
        public final long fullReadDue;
        public final Map<String, Entry> files;

        Index(int version, int newest, long skipBefore, long fullReadDue, Map<String, Entry> files) {
            this.version = version;
            this.newest = newest;
            this.skipBefore = skipBefore;
            this.fullReadDue = fullReadDue;
            this.files = files;
        }
    }

    /** The store's index, or null: none, unreadable, of another format, or older than its newest snapshot. */
    public static Index read(Path store) {
        Path index = path(store);
        if (!Files.isRegularFile(index)) {
            return null;
        }
        try {
            Map<String, Object> m = Json.parseObject(Files.readAllBytes(index));
            if (!Long.valueOf(FORMAT).equals(m.get("format"))) {
                return null;
            }
            int version = ((Number) m.get("version")).intValue();
            int newest = m.get("newest") instanceof Number ? ((Number) m.get("newest")).intValue() : version;
            if (!Integer.valueOf(newest).equals(latestVersion(store)) || newest != version && !hasVersion(store, version)) {
                return null;
            }
            Map<String, Entry> entries = fromJson((Map<String, Object>) m.get("files"));
            return new Index(version, newest, ((Number) m.get("skip_before")).longValue(), ((Number) m.get("full_read_due")).longValue(), entries);
        } catch (IOException | RuntimeException e) {
            return null;  // unreadable: the copy takes everything
        }
    }

    /**
     * After a chunk range backup (snapshot version, made against before's snapshot): outside
     * its range it is that snapshot, read when that one was (SnapshotCreator keeps its read
     * times), so the index holds on for everything but the region files it merged.
     */
    public static void writePastRange(Path store, int version, Index before, Integer previousVersion, java.util.Set<String> rangeRegions)
            throws IOException {
        if (before == null || previousVersion == null || before.version != previousVersion) {
            delete(store);
            return;
        }
        Map<String, Entry> kept = new java.util.HashMap<>(before.files);
        kept.keySet().removeAll(rangeRegions);
        write(store, version, before.skipBefore, before.fullReadDue, kept);
    }

    /** Files a copy leaves out (see open). */
    public static final class Skips implements java.util.function.BiPredicate<Path, String>, Closeable {
        private final int version;
        private final long skipBefore;
        private final Map<String, Entry> index;
        private final Path carriedOut;
        private final boolean bundle;
        private final java.util.function.Function<Path, ScanPolicy.Compiled> rules;
        private final Map<Path, ScanPolicy.Compiled> compiled = new ConcurrentHashMap<>();
        private final Map<String, Entry> carried = new ConcurrentHashMap<>();

        Skips(int version, long skipBefore, Map<String, Entry> index, Path carriedOut, boolean bundle,
              java.util.function.Function<Path, ScanPolicy.Compiled> rules) {
            this.version = version;
            this.skipBefore = skipBefore;
            this.index = index;
            this.carriedOut = carriedOut;
            this.bundle = bundle;
            this.rules = rules;
        }

        /** Whether the file at rel under root (the folder being copied) is left out. */
        @Override
        public boolean test(Path root, String rel) {
            if (rel.isEmpty() || rel.endsWith("/")) {
                return false;
            }
            String key = bundle ? root.getFileName() + "/" + rel : rel;
            Entry e = index.get(key);
            if (e == null) {
                return false;
            }
            Path file = root.resolve(rel);
            try {
                if (rules != null && compiled.computeIfAbsent(root, rules).isPrivate(rel) != e.privateSection) {
                    return false;
                }
                BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                long mtime = a.lastModifiedTime().toMillis();
                if (!a.isRegularFile() || a.size() != e.diskSize() || mtime != e.mtime || mtime >= skipBefore) {
                    return false;
                }
                if (e.region ? !SnapshotCreator.sample(file, a.size()).equals(e.diskSample()) : !SnapshotCreator.fileSkippable(file, a.size(), e.sample)) {
                    return false;
                }
                if (!e.region && !java.util.Objects.equals(SnapshotCreator.fileMode(file), e.mode)) {
                    return false;
                }
            } catch (IOException | RuntimeException ex) {
                return false;  // copied, and the backup reads it
            }
            carried.put(key, e);
            return true;
        }

        public int count() {
            return carried.size();
        }

        public long bytes() {
            long total = 0;
            for (Entry e : carried.values()) {
                total += e.size;
            }
            return total;
        }

        /** The files left out so far, as mod-backup's --carried names them. */
        public Carried carried() {
            return new Carried(version, Collections.unmodifiableMap(new TreeMap<>(carried)));
        }

        /** Writes the files left out to carriedOut (nothing if none, or no carriedOut). */
        @Override
        public void close() throws IOException {
            if (carriedOut == null) {
                return;
            }
            if (carried.isEmpty()) {
                Files.deleteIfExists(carriedOut);
                return;
            }
            writeCarried(carriedOut, version, carried);
        }
    }

    static void writeCarried(Path out, int version, Map<String, Entry> carried) throws IOException {
        Map<String, Object> files = new TreeMap<>();
        for (Map.Entry<String, Entry> e : carried.entrySet()) {
            files.put(e.getKey(), e.getValue().toJson());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", FORMAT);
        m.put("version", (long) version);
        m.put("files", files);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.write(out, Json.write(m, false).getBytes(StandardCharsets.UTF_8));
    }

    /** A carried file's contents: the snapshot they were checked against, and the files. */
    public static final class Carried {
        public final int version;
        public final Map<String, Entry> files;

        Carried(int version, Map<String, Entry> files) {
            this.version = version;
            this.files = files;
        }
    }

    @SuppressWarnings("unchecked")
    public static Carried readCarried(Path file) throws IOException {
        Map<String, Object> m = Json.parseObject(Files.readAllBytes(file));
        if (!Long.valueOf(FORMAT).equals(m.get("format"))) {
            throw new IOException(file + ": not a carried file of format " + FORMAT);
        }
        Map<String, Entry> files = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : ((Map<String, Object>) m.get("files")).entrySet()) {
            files.put(e.getKey(), Entry.fromJson(e.getValue()));
        }
        return new Carried(((Number) m.get("version")).intValue(), Collections.unmodifiableMap(files));
    }
}
