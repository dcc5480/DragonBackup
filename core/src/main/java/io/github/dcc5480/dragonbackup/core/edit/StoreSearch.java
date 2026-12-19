package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtList;
import io.github.dcc5480.dragonbackup.core.nbt.RawString;
import io.github.dcc5480.dragonbackup.core.snapshot.Chains;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/**
 * Finds a text or a player's UUID in every version a store holds: every stored chunk and
 * file version, rebuilt through its diff chain, whether or not a snapshot still uses it.
 * Each version that holds it is reported once, with where in it (NBT paths, the file's name
 * or its bytes) and the snapshots that use it.
 *
 * <p>A UUID is found in each form Minecraft and mods write it: as text (with or without
 * dashes, any case), as an int array of four, as a pair of longs ({@code xMost} and
 * {@code xLeast} in one compound, or a long array of two), and in file names.
 */
public final class StoreSearch {
    /** Where a version holds what was searched for. */
    public static final class Match {
        public final String kind;      // "chunk" or "file"
        public final String key;       // the region file, or the file
        public final String chunk;     // "x,z" for a chunk, else null
        public final int version;
        public final List<String> where = new ArrayList<>();
        /** First and last snapshot that use this version, or null if none does. */
        public Integer firstSnapshot;
        public Integer lastSnapshot;
        public int snapshotCount;
        /** Found in the store's private section (the snapshots' numbers are the same). */
        public boolean privateSection;

        Match(String kind, String key, String chunk, int version) {
            this.kind = kind;
            this.key = key;
            this.chunk = chunk;
            this.version = version;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", kind);
            m.put(kind.equals("chunk") ? "region" : "path", key);
            if (chunk != null) {
                m.put("chunk", chunk);
            }
            m.put("version", (long) version);
            if (privateSection) {
                m.put("private", true);
            }
            m.put("where", new ArrayList<Object>(where));
            if (firstSnapshot != null) {
                m.put("snapshots", new ArrayList<Object>(java.util.Arrays.asList((long) firstSnapshot, (long) lastSnapshot)));
                m.put("snapshot_count", (long) snapshotCount);
            } else {
                m.put("snapshots", null);
            }
            return m;
        }
    }

    public static final class Result {
        public final List<Match> matches = new ArrayList<>();
        public long chunkVersions;
        public long fileVersions;
        public final List<String> errors = new ArrayList<>();
    }

    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");

    private final BackupStore store;
    private final int threads;
    /** A region file (up to 1024 chunks, each with its versions) weighs as much as this many files in the progress. */
    private static final int REGION_WEIGHT = 32;
    /** Told of each region and file searched. */
    public EditProgress progress = EditProgress.NONE;
    private final String text;
    private final boolean ignoreCase;
    private final UUID uuid;
    private final String[] uuidTexts;
    private final int[] uuidInts;
    /** A regular expression (or a quoted text) to find, instead of text. */
    private final Pattern regex;

    /**
     * Finds what pattern matches (find --regex, and rewrite): in NBT strings and keys, in file
     * names, and in files' text (valid UTF-8) or else their bytes.
     */
    public StoreSearch(BackupStore store, Pattern pattern, int threads) {
        this.store = store;
        this.threads = Math.max(1, threads);
        this.uuid = null;
        this.uuidTexts = null;
        this.uuidInts = null;
        this.text = null;
        this.ignoreCase = false;
        this.regex = pattern;
    }

    /**
     * @param query a text, or a UUID (with or without dashes), which is then also looked for
     *              in its binary forms
     */
    public StoreSearch(BackupStore store, String query, boolean ignoreCase, int threads) {
        this.store = store;
        this.threads = Math.max(1, threads);
        UUID u = null;
        if (UUID_TEXT.matcher(query).matches()) {
            String hex = query.replace("-", "");
            u = new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16), Long.parseUnsignedLong(hex.substring(16), 16));
        }
        this.uuid = u;
        if (u != null) {
            String dashed = u.toString();
            this.uuidTexts = new String[]{dashed, dashed.replace("-", "")};
            this.uuidInts = new int[]{(int) (u.getMostSignificantBits() >>> 32), (int) u.getMostSignificantBits(),
                (int) (u.getLeastSignificantBits() >>> 32), (int) u.getLeastSignificantBits()};
            this.text = null;
            this.ignoreCase = true;
        } else {
            this.uuidTexts = null;
            this.uuidInts = null;
            this.text = ignoreCase ? query.toLowerCase(Locale.ROOT) : query;
            this.ignoreCase = ignoreCase;
        }
        this.regex = null;
    }

    // -- matching -----------------------------------------------------------------------

    boolean textMatches(String s) {
        if (s == null) {
            return false;
        }
        if (regex != null) {
            return regex.matcher(s).find();
        }
        if (uuidTexts != null) {
            String lower = s.toLowerCase(Locale.ROOT);
            return lower.contains(uuidTexts[0]) || lower.contains(uuidTexts[1]);
        }
        return (ignoreCase ? s.toLowerCase(Locale.ROOT) : s).contains(text);
    }

    /** Collects the NBT paths (in the diff path syntax) under which value holds the query. */
    void search(Object value, String path, List<String> out) {
        if (value instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) value;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                String child = path.isEmpty() ? e.getKey() : path + "." + e.getKey();
                if (uuid == null && textMatches(e.getKey())) {
                    out.add(child + " (key)");
                }
                search(e.getValue(), child, out);
            }
            if (uuid != null) {
                for (Map.Entry<String, Object> e : m.entrySet()) {
                    String k = e.getKey();
                    if (k.endsWith("Most") && e.getValue() instanceof Long) {
                        Object least = m.get(k.substring(0, k.length() - 4) + "Least");
                        if (least instanceof Long && (Long) e.getValue() == uuid.getMostSignificantBits()
                                && (Long) least == uuid.getLeastSignificantBits()) {
                            out.add((path.isEmpty() ? "" : path + ".") + k.substring(0, k.length() - 4) + "Most/Least");
                        }
                    }
                }
            }
        } else if (value instanceof NbtList) {
            NbtList l = (NbtList) value;
            for (int i = 0; i < l.size(); i++) {
                search(l.get(i), path + "[" + i + "]", out);
            }
        } else if (value instanceof String) {
            if (textMatches((String) value)) {
                out.add(path);
            }
        } else if (value instanceof RawString) {
            if (textMatches(new String(((RawString) value).raw, StandardCharsets.UTF_8))) {
                out.add(path);
            }
        } else if (value instanceof int[] && uuidInts != null) {
            if (java.util.Arrays.equals((int[]) value, uuidInts)) {
                out.add(path);
            }
        } else if (value instanceof long[] && uuid != null) {
            long[] a = (long[]) value;
            if (a.length == 2 && a[0] == uuid.getMostSignificantBits() && a[1] == uuid.getLeastSignificantBits()) {
                out.add(path);
            }
        }
    }

    /** Whether bytes (not NBT) hold the query as text: UTF-8, any case for a UUID. */
    private boolean bytesMatch(byte[] data, int length) {
        if (regex != null) {
            String text = length == data.length ? Replacement.strictUtf8(data) : null;
            return regex.matcher(text != null ? text : new String(data, 0, length, StandardCharsets.ISO_8859_1)).find();
        }
        String s = new String(data, 0, length, StandardCharsets.ISO_8859_1);
        if (uuidTexts != null) {
            String lower = s.toLowerCase(Locale.ROOT);
            return lower.contains(uuidTexts[0]) || lower.contains(uuidTexts[1]);
        }
        String q = new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        return (ignoreCase ? s.toLowerCase(Locale.ROOT) : s).contains(q);
    }

    private int overlap() {
        if (regex != null) {
            return Replacement.MAX_STREAMED_MATCH - 1;
        }
        return (uuidTexts != null ? uuidTexts[0].length() : text.getBytes(StandardCharsets.UTF_8).length) - 1;
    }

    // -- the search ---------------------------------------------------------------------

    /** Threads the heap allows: each holds a chunk or file rebuilt, measured at up to about 24 MB. */
    private int threadsForHeap() {
        long max = Runtime.getRuntime().maxMemory();
        return (int) Math.max(1, Math.min(threads, (max - (32L << 20)) / (24L << 20)));
    }

    public Result run() throws IOException {
        Result result = new Result();
        ExecutorService pool = Executors.newFixedThreadPool(threadsForHeap(), r -> {
            Thread t = new Thread(r, "dragonbackup-find");
            t.setDaemon(true);
            return t;
        });
        List<Future<List<Match>>> futures = new ArrayList<>();
        try {
            List<String> regions = store.regionPathList();
            List<String> paths = store.filePathList();
            progress.stage("Searching", (long) regions.size() * REGION_WEIGHT + paths.size(), 0);
            for (String region : regions) {
                futures.add(pool.submit(() -> {
                    List<Match> found = searchRegion(region, result);
                    progress.items(REGION_WEIGHT);
                    return found;
                }));
            }
            // Files in batches of paths, each worker reading their versions (the store may hold
            // millions of file versions; their list is not held at once).
            int batch = 64;
            for (int i = 0; i < paths.size(); i += batch) {
                List<String> slice = paths.subList(i, Math.min(paths.size(), i + batch));
                futures.add(pool.submit(() -> {
                    List<Match> found = searchFiles(slice, result);
                    progress.items(slice.size());
                    return found;
                }));
            }
            for (Future<List<Match>> f : futures) {
                result.matches.addAll(f.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Search interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Search failed: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
        }
        result.matches.sort((a, b) -> {
            int c = a.key.compareTo(b.key);
            if (c == 0 && a.chunk != null && b.chunk != null) {
                c = a.chunk.compareTo(b.chunk);
            }
            return c != 0 ? c : Integer.compare(a.version, b.version);
        });
        addSnapshots(result.matches);
        return result;
    }

    private List<Match> searchRegion(String region, Result result) throws IOException {
        List<Match> out = new ArrayList<>();
        try (BackupStore reader = store.openReader()) {
            for (Map.Entry<Integer, List<BackupStore.VersionInfo>> e : reader.regionIndex(region).entrySet()) {
                int x = e.getKey() >> 5;
                int z = e.getKey() & 31;
                for (BackupStore.VersionInfo v : e.getValue()) {
                    synchronized (result) {
                        result.chunkVersions++;
                    }
                    List<String> where = new ArrayList<>();
                    try {
                        byte[] raw = Chains.chunkRaw(reader, region, x, z, v.version);
                        if (raw == null) {
                            throw new IOException("its diff chain is broken");
                        }
                        search(Nbt.parse(raw).value, "", where);
                    } catch (IOException | RuntimeException ex) {
                        synchronized (result) {
                            result.errors.add(region + ":" + x + "," + z + " v" + v.version + ": " + ex.getMessage());
                        }
                        continue;
                    }
                    if (!where.isEmpty()) {
                        Match m = new Match("chunk", region, x + "," + z, v.version);
                        m.where.addAll(where);
                        out.add(m);
                    }
                }
            }
        }
        return out;
    }

    private List<Match> searchFiles(List<String> paths, Result result) throws IOException {
        List<Match> out = new ArrayList<>();
        try (BackupStore reader = store.openReader()) {
            List<Object[]> files = new ArrayList<>();
            for (String p : paths) {
                for (int[] r : reader.fileRows(p)) {
                    files.add(new Object[]{p, r[0]});
                }
            }
            for (Object[] f : files) {
                String path = (String) f[0];
                int version = (Integer) f[1];
                synchronized (result) {
                    result.fileVersions++;
                }
                List<String> where = new ArrayList<>();
                if (textMatches(path)) {
                    where.add("(name)");
                }
                try {
                    BackupStore.Row row = reader.getFile(path, version);
                    if (LargeFiles.isLargeVersion(reader, path, version, row)) {
                        searchLarge(path, LargeFiles.openVersion(reader, path, version, false), where);
                    } else {
                        byte[] data = Chains.fileData(reader, path, version);
                        if (data == null) {
                            throw new IOException("its diff chain is broken");
                        }
                        searchFileData(path, data, where);
                    }
                } catch (IOException | RuntimeException ex) {
                    synchronized (result) {
                        result.errors.add(path + " v" + version + ": " + ex.getMessage());
                    }
                }
                if (!where.isEmpty()) {
                    Match m = new Match("file", path, null, version);
                    m.where.addAll(where);
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** A large file, as it streams: a zip entry by entry (a zipped world), else its bytes. */
    private void searchLarge(String path, InputStream stream, List<String> where) throws IOException {
        try (java.io.BufferedInputStream in = new java.io.BufferedInputStream(stream, 1 << 16)) {
            in.mark(4);
            byte[] head = new byte[4];
            int n = 0;
            int r;
            while (n < 4 && (r = in.read(head, n, 4 - n)) > 0) {
                n += r;
            }
            in.reset();
            if (n == 4 && ZipEntries.searched(path, head)) {
                ZipEntries.forEach(in, (name, entry) -> {
                    if (textMatches(name)) {
                        where.add("zip:" + name + " (name)");
                    }
                    if (entry != null) {
                        List<String> inner = new ArrayList<>();
                        searchFileData(name, entry, inner);
                        for (String w : inner) {
                            where.add("zip:" + name + " " + w);
                        }
                    }
                }, (name, rest) -> {
                    if (textMatches(name)) {
                        where.add("zip:" + name + " (name)");
                    }
                    if (streamMatches(rest)) {
                        where.add("zip:" + name + " (bytes)");
                    }
                });
            } else if (streamMatches(in)) {
                where.add("(bytes)");
            }
        }
    }

    /** A region file stored as a file (in a zipped world, say): each chunk's NBT. Null if it is none. */
    private List<String> searchRegion(String path, byte[] data) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".mca") && !lower.endsWith(".mcr")) {
            return null;
        }
        try {
            io.github.dcc5480.dragonbackup.core.io.RegionFile region =
                    new io.github.dcc5480.dragonbackup.core.io.RegionFile(java.nio.file.Paths.get(path), data);
            List<String> found = new ArrayList<>();
            boolean any = false;
            for (io.github.dcc5480.dragonbackup.core.io.RegionFile.Chunk chunk : region.chunks()) {
                byte[] raw = (chunk.blob[4] & 0x80) != 0 ? null : Compression.decompressChunk(chunk.blob);
                if (raw == null) {
                    continue;
                }
                any = true;
                List<String> inChunk = new ArrayList<>();
                search(Nbt.parse(raw).value, "", inChunk);
                for (String w : inChunk) {
                    found.add("chunk " + chunk.x + "," + chunk.z + ": " + w);
                }
            }
            return any ? found : null;
        } catch (IOException | RuntimeException notRegion) {
            return null;
        }
    }

    private void searchFileData(String path, byte[] data, List<String> where) {
        List<String> inRegion = searchRegion(path, data);
        if (inRegion != null) {
            where.addAll(inRegion);
            return;
        }
        if (ZipEntries.searched(path, data)) {
            List<String> found = new ArrayList<>();
            try {
                ZipEntries.forEach(data, (name, entry) -> {
                    if (textMatches(name)) {
                        found.add("zip:" + name + " (name)");
                    }
                    if (entry != null) {
                        List<String> inner = new ArrayList<>();
                        searchFileData(name, entry, inner);
                        for (String w : inner) {
                            found.add("zip:" + name + " " + w);
                        }
                    }
                });
                where.addAll(found);
                return;
            } catch (IOException | RuntimeException notZip) {
                // not a readable zip after all: searched as bytes
            }
        }
        if (ChunkDiffs.isNbtFile(path) || ChunkDiffs.isNbtData(data)) {
            Compression.Container c = null;
            try {
                c = Compression.decompressNbtContainer(data);
                List<String> found = new ArrayList<>();
                search(Nbt.parse(c.raw).value, "", found);
                where.addAll(found);
                return;
            } catch (IOException | RuntimeException notNbt) {
                // not NBT after all: searched as bytes, those inside a gzip file (an old log) too
            }
            if (c != null && !c.container.equals("raw")) {
                if (bytesMatch(c.raw, c.raw.length)) {
                    where.add("(bytes)");
                }
                return;
            }
        }
        if (bytesMatch(data, data.length)) {
            where.add("(bytes)");
        }
    }

    private boolean streamMatches(InputStream in) throws IOException {
        try (InputStream s = in) {
            int keep = Math.max(0, overlap());
            byte[] buf = new byte[(1 << 20) + keep];
            int filled = 0;
            int n;
            while ((n = s.read(buf, filled, buf.length - filled)) > 0) {
                filled += n;
                if (filled == buf.length) {
                    if (bytesMatch(buf, filled)) {
                        return true;
                    }
                    System.arraycopy(buf, filled - keep, buf, 0, keep);
                    filled = keep;
                }
            }
            return filled > 0 && bytesMatch(buf, filled);
        }
    }

    /** Which snapshots use each matched version (one pass over the manifests). */
    @SuppressWarnings("unchecked")
    private void addSnapshots(List<Match> matches) throws IOException {
        if (matches.isEmpty()) {
            return;
        }
        Map<String, List<Match>> byKey = new LinkedHashMap<>();
        for (Match m : matches) {
            byKey.computeIfAbsent(m.key + (m.chunk != null ? "|" + m.chunk : ""), k -> new ArrayList<>()).add(m);
        }
        for (int snapshot : store.snapshotVersions()) {
            Map<String, Object> manifest = Manifests.load(store, snapshot);
            Map<String, Object> regions = (Map<String, Object>) manifest.get("regions");
            Map<String, Object> files = (Map<String, Object>) manifest.get("other_files");
            // Region files whose chunks are stored under another one's path (moved by Minecraft).
            Map<String, Object> moved = new HashMap<>();
            for (Map.Entry<String, Object> r : regions.entrySet()) {
                String rows = Manifests.rowsRegion(r.getKey(), r.getValue());
                if (!rows.equals(r.getKey())) {
                    moved.put(rows, r.getValue());
                }
            }
            for (Map.Entry<String, List<Match>> e : byKey.entrySet()) {
                Match first = e.getValue().get(0);
                Manifests.Ref ref;
                if (first.chunk != null) {
                    ref = null;
                    for (Object entry : new Object[]{moved.get(first.key), regions.get(first.key)}) {
                        Object chunkRef = entry instanceof Map ? ((Map<String, Object>) entry).get(first.chunk) : null;
                        Manifests.Ref r = chunkRef != null ? Manifests.parseChunkRef(chunkRef) : null;
                        if (r != null && !r.removed && Manifests.rowsRegion(first.key, entry).equals(first.key)) {
                            ref = r;
                            break;
                        }
                    }
                } else {
                    Object fileRef = files.get(first.key);
                    ref = fileRef != null ? Manifests.parseFileRef(fileRef) : null;
                }
                if (ref == null || ref.removed || ref.version == null) {
                    continue;
                }
                for (Match m : e.getValue()) {
                    if (m.version == ref.version) {
                        if (m.firstSnapshot == null) {
                            m.firstSnapshot = snapshot;
                        }
                        m.lastSnapshot = snapshot;
                        m.snapshotCount++;
                    }
                }
            }
        }
    }
}
