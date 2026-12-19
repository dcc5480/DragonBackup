package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.diff.ChunkDiffs;
import io.github.dcc5480.dragonbackup.core.diff.Diff;
import io.github.dcc5480.dragonbackup.core.diff.DiffCodec;
import io.github.dcc5480.dragonbackup.core.hash.XXHash;
import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.snapshot.Chains;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.util.ChunkMap;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Replaces a player's UUID, or a text, in every version a store holds (the rewrite
 * command): in chunks and NBT files wherever find finds it, in other files' bytes (also
 * inside gzip files), and in file names, such as playerdata/&lt;uuid&gt;.dat.
 *
 * <p>Each chunk or file that holds it is rebuilt from the first version that does: every
 * version from there on is stored again under its own number, as a diff of the same base
 * where one is exact, else whole, so manifests keep their references. A version that did
 * not hold it but is built on one that did is stored again too. A file whose name holds it
 * is renamed in every version and snapshot, with the rows that name it (same content,
 * another file's append diff). Each snapshot that names a changed version gets an edit note
 * listing the changed files and chunks (Manifests.EDITS_KEY), so validating it against its
 * world leaves them out, and its region files' whole-file hashes are dropped, so the next
 * backup reads their chunks again. The old bytes are overwritten (secure_delete) and the
 * write-ahead log emptied. Version numbers stay, so a later backup diffs against the
 * rewritten versions.
 *
 * <p>The rows are stored again in one transaction per section (a version's diff is only right
 * with the base it was made against, so none is committed alone), and what changed goes
 * into the edit's record (UnfinishedEdit) before it is committed. Cut short, the rewrite is
 * finished by the next backup or edit, or by running it again: the rows not yet rewritten
 * are found again, and the snapshots' notes name what either run changed. A random
 * replacement is drawn from the seed the record keeps, so finished later it is the same.
 */
public final class StoreRewriter {
    public static final class Result {
        /** What it was replaced by (the UUID chosen for "random"). */
        public String replacement;
        public long chunkVersionsRewritten;
        public long fileVersionsRewritten;
        public long filesRenamed;
        /** Versions stored whole because no exact diff of their base was found. */
        public long storedWhole;
        public long payloadsWritten;
        /** Changed files and chunks each snapshot names. */
        public final Map<Integer, Integer> changedBySnapshot = new TreeMap<>();
        public long sizeBefore;
        public long sizeAfter;
        public boolean dryRun;
        public final List<String> warnings = new ArrayList<>();

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("replacement", replacement);
            m.put("chunk_versions_rewritten", chunkVersionsRewritten);
            m.put("file_versions_rewritten", fileVersionsRewritten);
            m.put("files_renamed", filesRenamed);
            m.put("stored_whole", storedWhole);
            m.put("payloads_written", payloadsWritten);
            Map<String, Object> bySnapshot = new LinkedHashMap<>();
            for (Map.Entry<Integer, Integer> e : changedBySnapshot.entrySet()) {
                bySnapshot.put(String.valueOf(e.getKey()), (long) e.getValue());
            }
            m.put("changed_by_snapshot", bySnapshot);
            m.put("store_size_before", sizeBefore);
            m.put("store_size_after", sizeAfter);
            m.put("warnings", new ArrayList<Object>(warnings));
            m.put("dry_run", dryRun);
            return m;
        }
    }

    private final BackupStore store;
    private Replacement replacement;
    private final String note;
    /** What was asked, as UnfinishedEdit records it; null for a private section's, which its store's record covers. */
    private Map<String, Object> asked;
    /** The store whose record this section's changes go into (the main section's root), or null when not recorded. */
    private Path recordRoot;
    /** Which section this is, in the record: "main" or "private". */
    private String section = "main";
    /** When the snapshots' edit notes say the rewrite was made: its record's, so a finished one names the same edit once. */
    private String noteAt;
    private final boolean compact;
    /** Told how far the edit has got (the command line's progress meter). */
    public EditProgress progress = EditProgress.NONE;
    private final int threads;
    private final ChunkDiffs.VerifyStats verify = new ChunkDiffs.VerifyStats();
    /** Rows stored again: "region|x,z|version" and "path\0version", keys as stored. */
    private final Set<String> changedChunks = new HashSet<>();
    private final Set<String> changedFiles = new HashSet<>();

    /**
     * @param from a UUID (with or without dashes) or a text
     * @param to   another UUID or "random" for a UUID, else the text to put in its place
     * @throws IllegalArgumentException when from and to do not fit together
     */
    public StoreRewriter(BackupStore store, String from, String to, String note, boolean compact, int threads) {
        this(store, from, to, false, false, false, note, compact, threads);
    }

    /**
     * @param regex      from is a regular expression (to may name its groups: $1)
     * @param ignoreCase match a text or expression in any case
     * @param random     replace each distinct match by a random one of its shape (to may be null)
     */
    public StoreRewriter(BackupStore store, String from, String to, boolean regex, boolean ignoreCase, boolean random, String note,
                         boolean compact, int threads) {
        this(store, Replacement.of(from, to, regex, ignoreCase, random), note, compact, threads);
        asked = new LinkedHashMap<>();
        asked.put("command", UnfinishedEdit.REWRITE);
        asked.put("from", from);
        asked.put("to", to);
        asked.put("regex", regex);
        asked.put("ignore_case", ignoreCase);
        asked.put("random", random || "random".equals(to));
        if (this.note != null) {
            asked.put("note", this.note);
        }
        asked.put("compact", compact);
        if (replacement.seed != null) {
            asked.put("seed", hex(replacement.seed));
        }
    }

    /** The rewrite a record asks for (UnfinishedEdit), with its seed. */
    static StoreRewriter of(BackupStore store, Map<String, Object> edit, int threads) {
        String seed = UnfinishedEdit.text(edit, "seed");
        StoreRewriter r = new StoreRewriter(store, Replacement.of(UnfinishedEdit.text(edit, "from"), UnfinishedEdit.text(edit, "to"),
                UnfinishedEdit.flag(edit, "regex"), UnfinishedEdit.flag(edit, "ignore_case"), UnfinishedEdit.flag(edit, "random"),
                seed == null ? null : unhex(seed)), UnfinishedEdit.text(edit, "note"), UnfinishedEdit.flag(edit, "compact"), threads);
        r.asked = new LinkedHashMap<>(edit);
        return r;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static byte[] unhex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    /** With a replacement already made: the private section's, so random replacements are the same in both. */
    private StoreRewriter(BackupStore store, Replacement replacement, String note, boolean compact, int threads) {
        this.store = store;
        this.replacement = replacement;
        this.note = note == null || note.trim().isEmpty() ? null : note.trim();
        this.compact = compact;
        this.threads = threads;
    }

    /** Rewrites the store, then its private section with the same replacement (each random one the same). */
    public Result rewrite(boolean dryRun) throws IOException {
        try (Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: rewrite once it is done");
            }
            return rewriteAll(dryRun);
        }
    }

    /**
     * rewrite, with the store's write lock held: refused while snapshots are missing
     * (EditGuard); not a dry run, another edit cut short is finished first, this same one cut
     * short is gone on with (its seed, and what it changed), and it is recorded until it is
     * done. The private section is rewritten under the store's lock too, so no backup comes between.
     */
    Result rewriteAll(boolean dryRun) throws IOException {
        EditGuard.refuse(store, "rewrite");
        boolean recorded = !dryRun && asked != null && UnfinishedEdit.recorded(store);
        boolean continuing = false;
        String finished = null;
        if (recorded) {
            Map<String, Object> record = asked;
            Map<String, Object> pending = UnfinishedEdit.read(store.root);
            if (pending != null && UnfinishedEdit.same(pending, asked)) {
                continuing = true;
                record = pending;  // this rewrite, cut short: its seed, when it began, what it changed
                String seed = UnfinishedEdit.text(pending, "seed");
                replacement = Replacement.of(UnfinishedEdit.text(pending, "from"), UnfinishedEdit.text(pending, "to"),
                        UnfinishedEdit.flag(pending, "regex"), UnfinishedEdit.flag(pending, "ignore_case"),
                        UnfinishedEdit.flag(pending, "random"), seed == null ? null : unhex(seed));
            } else if (pending != null) {
                finished = UnfinishedEdit.finishLocked(store);
            }
            record = new LinkedHashMap<>(record);
            record.putIfAbsent("note_at", PayloadEdits.note("rewritten", null).get("at"));
            UnfinishedEdit.begin(store, record);
            noteAt = (String) record.get("note_at");
            recordRoot = store.root;
        }
        Result result;
        try {
            result = rewriteBoth(dryRun);
        } catch (IOException | RuntimeException e) {
            // Refused, or failed, before its rows were committed in either section (they are
            // rolled back): nothing changed, so there is nothing to finish, and a record kept
            // would have every later backup and edit fail on it again.
            if (recorded && !continuing && !changedAny(UnfinishedEdit.read(store.root))) {
                UnfinishedEdit.end(store);
            }
            throw e;
        }
        if (finished != null) {
            result.warnings.add(0, finished);
        }
        if (recorded) {
            UnfinishedEdit.end(store);
        }
        return result;
    }

    /** Whether a rewrite's record says it committed changes (changed_main, changed_private). */
    private static boolean changedAny(Map<String, Object> record) {
        if (record == null) {
            return false;
        }
        for (String section : new String[]{"main", "private"}) {
            Object changed = record.get("changed_" + section);
            if (changed instanceof Map) {
                for (Object v : ((Map<?, ?>) changed).values()) {
                    if (v instanceof java.util.Collection && !((java.util.Collection<?>) v).isEmpty()
                            || v instanceof Map && !((Map<?, ?>) v).isEmpty()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** The store, then its private section. */
    private Result rewriteBoth(boolean dryRun) throws IOException {
        Result result = rewriteLocked(dryRun);
        java.nio.file.Path privateStore = io.github.dcc5480.dragonbackup.core.store.PrivateData.store(store.root);
        if (java.nio.file.Files.isDirectory(privateStore)) {
            try (BackupStore priv = io.github.dcc5480.dragonbackup.core.store.PrivateData.open(store);
                 Closeable privateLock = priv.writeLock(false)) {
                if (privateLock == null) {
                    throw new IOException("Another edit is writing to the store's private section: rewrite once it is done");
                }
                StoreRewriter inSection = new StoreRewriter(priv, replacement, note, compact, threads);
                inSection.recordRoot = recordRoot;
                inSection.section = "private";
                inSection.noteAt = noteAt;
                inSection.progress = progress;
                Result r = inSection.rewriteLocked(dryRun);
                result.chunkVersionsRewritten += r.chunkVersionsRewritten;
                result.fileVersionsRewritten += r.fileVersionsRewritten;
                result.filesRenamed += r.filesRenamed;
                result.storedWhole += r.storedWhole;
                result.payloadsWritten += r.payloadsWritten;
                for (Map.Entry<Integer, Integer> e : r.changedBySnapshot.entrySet()) {
                    result.changedBySnapshot.merge(e.getKey(), e.getValue(), Integer::sum);
                }
                result.sizeBefore += r.sizeBefore;
                result.sizeAfter += r.sizeAfter;
                for (String w : r.warnings) {
                    result.warnings.add("private section: " + w);
                }
            }
        }
        return result;
    }

    /** What an earlier run of this rewrite recorded it changed in this section (UnfinishedEdit), or null. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> recordedChanges() {
        if (recordRoot == null) {
            return null;
        }
        Map<String, Object> record = UnfinishedEdit.read(recordRoot);
        Object changed = record == null ? null : record.get("changed_" + section);
        return changed instanceof Map ? (Map<String, Object>) changed : null;
    }

    private Result rewriteLocked(boolean dryRun) throws IOException {
        Result result = new Result();
        result.dryRun = dryRun;
        result.replacement = replacement.target();
        result.sizeBefore = storeSize();
        TreeMap<Integer, Path> manifests = store.manifestFiles();

        // Every version that holds it (find, which also reads versions no snapshot names).
        StoreSearch search = replacement.search(store, threads);
        search.progress = progress;
        StoreSearch.Result found = search.run();
        if (!found.errors.isEmpty()) {
            throw new IOException("Some stored versions cannot be read, so not every one holding it can be found: "
                    + String.join("; ", found.errors.subList(0, Math.min(3, found.errors.size()))));
        }
        Map<String, Map<Integer, TreeSet<Integer>>> chunks = new TreeMap<>();
        Map<String, TreeSet<Integer>> files = new TreeMap<>();
        Set<String> renames = new TreeSet<>();
        for (StoreSearch.Match m : found.matches) {
            if (m.chunk != null) {
                String[] xz = m.chunk.split(",");
                chunks.computeIfAbsent(m.key, k -> new TreeMap<>())
                        .computeIfAbsent(BackupStore.chunkKey(Integer.parseInt(xz[0]), Integer.parseInt(xz[1])), k -> new TreeSet<>())
                        .add(m.version);
                continue;
            }
            if (m.where.contains("(name)")) {
                renames.add(m.key);
            }
            if (m.where.size() > (m.where.contains("(name)") ? 1 : 0)) {
                files.computeIfAbsent(m.key, k -> new TreeSet<>()).add(m.version);
            }
        }
        Map<String, String> newNames = new TreeMap<>();
        Set<String> storedPaths = new HashSet<>(store.filePathList());
        Map<String, List<Object[]>> rowsByPath = new HashMap<>();
        for (String path : files.keySet()) {
            List<Object[]> rows = new ArrayList<>();
            for (int[] r : store.fileRows(path)) {
                rows.add(new Object[]{path, r[0], r[1] != 0});
            }
            rowsByPath.put(path, rows);
        }
        for (String path : renames) {
            String renamed = replacement.text(path);
            Manifests.checkSafeKey(renamed);
            if (renamed.isEmpty() || storedPaths.contains(renamed) || newNames.containsValue(renamed)) {
                throw new IOException("Cannot rename a file to " + renamed + ": the store has one by that name");
            }
            newNames.put(path, renamed);
        }
        if (dryRun) {
            for (Map<Integer, TreeSet<Integer>> r : chunks.values()) {
                for (TreeSet<Integer> v : r.values()) {
                    result.chunkVersionsRewritten += v.size();
                }
            }
            for (TreeSet<Integer> v : files.values()) {
                result.fileVersionsRewritten += v.size();
            }
            result.filesRenamed = newNames.size();
            result.sizeAfter = result.sizeBefore;
            return result;
        }

        // What an earlier run of it changed (its rows committed): named in the notes as well.
        Map<String, Object> before = recordedChanges();
        if (before != null) {
            for (Object c : listOf(before.get("chunks"))) {
                changedChunks.add(String.valueOf(c));
            }
            for (Object f : listOf(before.get("files"))) {
                changedFiles.add(String.valueOf(f));
            }
            if (before.get("renames") instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) before.get("renames")).entrySet()) {
                    newNames.putIfAbsent(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        }

        store.secureDelete();
        // The rows, in one transaction: a later version's diff is only right with the base it
        // was made against, so none may be committed without the others.
        store.flush();
        store.holdCommits(true);
        try {
            rewriteRows(chunks, files, rowsByPath, newNames, result);
            if (recordRoot != null) {
                Map<String, Object> changes = new LinkedHashMap<>();
                changes.put("chunks", new ArrayList<Object>(new TreeSet<>(changedChunks)));
                changes.put("files", new ArrayList<Object>(new TreeSet<>(changedFiles)));
                changes.put("renames", new LinkedHashMap<String, Object>(newNames));
                UnfinishedEdit.update(recordRoot, "changed_" + section, changes);  // before the rows are committed
            }
            store.holdCommits(false);
        } catch (IOException | RuntimeException e) {
            store.abandonHeld();
            throw e;
        }
        if (!replacedParts.isEmpty()) {
            replacedParts.removeAll(store.partKeysInUse());
            for (java.nio.ByteBuffer p : replacedParts) {
                store.deletePart(p.array());
            }
        }
        if (before != null) {
            store.deletePartsNotInUse();  // an earlier run's replaced parts, if it was cut short before deleting them
        }
        if (!changedFiles.isEmpty()) {
            try {
                io.github.dcc5480.dragonbackup.core.store.JarGroups.collect(store);  // a replaced jar's entries go
            } catch (IOException e) {
                io.github.dcc5480.dragonbackup.core.util.Log.warning("Jar entries no longer needed were left in the store: " + e.getMessage());
            }
        }
        store.flush();
        result.storedWhole = storedWhole;
        payloadPhase(manifests, newNames, result);
        EditFinish.finish(store, compact, result.warnings, progress);
        result.sizeAfter = storeSize();
        return result;
    }

    private static List<?> listOf(Object o) {
        return o instanceof List ? (List<?>) o : Collections.emptyList();
    }

    /** Stores again the versions that hold it (and those built on them), and renames files; in the caller's transaction. */
    private void rewriteRows(Map<String, Map<Integer, TreeSet<Integer>>> chunks, Map<String, TreeSet<Integer>> files,
                             Map<String, List<Object[]>> rowsByPath, Map<String, String> newNames, Result result) throws IOException {
        for (Map.Entry<String, Map<Integer, TreeSet<Integer>>> r : chunks.entrySet()) {
            for (Map.Entry<Integer, TreeSet<Integer>> c : r.getValue().entrySet()) {
                result.chunkVersionsRewritten += rewriteChunk(r.getKey(), c.getKey(), c.getValue());
            }
        }
        findNeededFileRows(files, rowsByPath);
        for (Map.Entry<String, TreeSet<Integer>> f : files.entrySet()) {
            result.fileVersionsRewritten += rewriteFile(f.getKey(), rowsByPath.getOrDefault(f.getKey(), Collections.emptyList()),
                    f.getValue(), files.keySet());
        }
        savedFiles.clear();
        // Versions with the same content as a changed one changed with it.
        for (Object[] ref : store.crossFileReferences()) {
            Object[] raw = store.rawFileRow((String) ref[0], (Integer) ref[1]);
            if (raw != null && (Integer) raw[1] == FileEncoding.SAME_AS && changedFiles.contains(ref[2] + "\0" + ref[3])) {
                changedFiles.add(ref[0] + "\0" + ref[1]);
            }
        }
        // Renames: the rows naming the file, then its rows.
        if (!newNames.isEmpty()) {
            for (Object[] ref : store.crossFileReferences()) {
                String renamed = newNames.get((String) ref[2]);
                if (renamed == null) {
                    continue;
                }
                Object[] raw = store.rawFileRow((String) ref[0], (Integer) ref[1]);
                byte[] data = (byte[]) raw[0];
                store.setRawFileData((String) ref[0], (Integer) ref[1], (Integer) raw[1] == FileEncoding.SAME_AS
                        ? FileEncoding.encodeSameAs(renamed, (Integer) ref[3]) : FileEncoding.withAppendBasePath(data, renamed));
            }
            Set<String> stored = new HashSet<>(store.filePathList());
            for (Map.Entry<String, String> e : newNames.entrySet()) {
                if (stored.contains(e.getKey())) {  // an earlier run may have renamed it already
                    store.renameFile(e.getKey(), e.getValue());
                    result.filesRenamed++;
                }
            }
        }
    }

    /** Snapshots: renamed keys, region hashes of changed regions dropped, edit notes. */
    private void payloadPhase(TreeMap<Integer, Path> manifests, Map<String, String> newNames, Result result) throws IOException {
        Set<String> changedFileNames = changedFiles;
        Set<String> changedChunkNames = changedChunks;
        Map<String, String> renamedKeys = newNames;
        Map<Integer, Map<String, Object>> notes = new TreeMap<>();
        for (int v : manifests.keySet()) {
            Map<String, Object> m = Manifests.load(store, v);
            Map<String, Object> edit = editNote(PayloadEdits.section(m, "regions"), PayloadEdits.section(m, "other_files"),
                    changedFileNames, changedChunkNames, renamedKeys);
            if (edit != null) {
                notes.put(v, edit);
                int n = ((List<?>) edit.get("files")).size();
                for (Object coords : ((Map<?, ?>) edit.get("chunks")).values()) {
                    n += ((List<?>) coords).size();
                }
                result.changedBySnapshot.put(v, n);
            }
        }
        if (!notes.isEmpty()) {
            result.payloadsWritten = PayloadEdits.rewrite(store, manifests, notes.keySet(), (v, regions, payloadFiles) -> {
                applyToPayload(regions, payloadFiles, changedChunkNames, renamedKeys);
            }, notes::get, null);
        }
    }

    /** Versions that were diffs and are now stored whole (no exact diff of their base). */
    private long storedWhole;

    // ------------------------------------------------------------------------------
    // Chunks
    // ------------------------------------------------------------------------------

    /**
     * Stores again every version of a chunk from the first one holding it, oldest first;
     * returns how many. A version's old content is rebuilt through its chain as it was: a
     * row a later version is built on is kept (as stored) before it is replaced, so memory
     * holds only those, not every version.
     */
    private int rewriteChunk(String region, int key, TreeSet<Integer> holding) throws IOException {
        int x = key >> 5;
        int z = key & 31;
        List<BackupStore.VersionInfo> versions = store.regionIndex(region).getOrDefault(key, Collections.emptyList());
        int first = holding.first();
        Map<Integer, Integer> baseOf = new HashMap<>();
        Set<Integer> bases = new HashSet<>();
        for (BackupStore.VersionInfo info : versions) {
            if (info.version >= first && info.isDiff) {
                int b = diffBase(store.getChunk(region, x, z, info.version).data, versions, info.version);
                baseOf.put(info.version, b);
                bases.add(b);
            }
        }
        Map<Integer, BackupStore.Row> saved = new HashMap<>();
        Chains.Rows oldRows = new Chains.Rows() {
            @Override
            public BackupStore.Row chunk(String r, int cx, int cz, int version) {
                BackupStore.Row row = saved.get(version);
                return row != null ? row : store.getChunk(r, cx, cz, version);
            }

            @Override
            public BackupStore.Row file(String path, int version) {
                throw new UnsupportedOperationException();
            }
        };
        Set<Integer> rewritten = new HashSet<>();
        for (BackupStore.VersionInfo info : versions) {
            int v = info.version;
            if (v < first) {
                continue;
            }
            Chains.Chain oldChain = Chains.chunkChain(store, oldRows, region, x, z, v);
            byte[] oldRaw = Chains.chunkRaw(store, oldRows, region, x, z, v);
            if (oldChain == null || oldRaw == null) {
                throw new IOException("Cannot rebuild chunk " + region + ":" + x + "," + z + " v" + v);
            }
            byte[] raw = holding.contains(v) ? replaceNbt(oldRaw, region + ":" + x + "," + z) : oldRaw;
            Integer b = baseOf.get(v);
            if (Arrays.equals(oldRaw, raw) && (b == null || !rewritten.contains(b))) {
                continue;
            }
            int type = oldChain.compression;
            byte[] blob = Compression.compressChunk(raw, type);
            if (blob == null) {
                throw new IOException("Chunk " + region + ":" + x + "," + z + " uses an unsupported compression type");
            }
            Diff diff = null;
            if (b != null) {
                Chains.Chain chain = Chains.chunkChain(store, region, x, z, b);  // the base as stored now
                if (chain != null) {
                    ChunkDiffs.ChainState state = ChunkDiffs.replay(chain.baseBlob, chain.diffs);
                    diff = ChunkDiffs.computeChunkDiff(state, chain.baseBlob, blob, raw, ":" + b, verify);
                }
            }
            if (bases.contains(v)) {
                saved.put(v, store.getChunk(region, x, z, v));
            }
            if (diff != null) {
                store.putChunk(region, x, z, v, diff.serialized, true, XXHash.xxh3Digest(raw), null, type);
            } else {
                if (b != null) {
                    storedWhole++;
                }
                store.putChunk(region, x, z, v, blob, false, null, XXHash.xxh3Digest(blob));
            }
            rewritten.add(v);
            changedChunks.add(region + "|" + x + "," + z + "|" + v);
        }
        return rewritten.size();
    }

    /** A diff's base version: the one it names, or if it names none (damaged) the version before it. */
    private static int diffBase(byte[] diffData, List<BackupStore.VersionInfo> versions, int version) throws IOException {
        Integer b = DiffCodec.deserialize(diffData).baseVersion();
        if (b == null) {
            for (BackupStore.VersionInfo info : versions) {
                if (info.version < version) {
                    b = info.version;
                }
            }
        }
        if (b == null) {
            throw new IOException("A stored diff names no base");
        }
        return b;
    }

    /** Uncompressed NBT with the replacement made; the NBT must write back exactly as read. */
    private byte[] replaceNbt(byte[] raw, String where) throws IOException {
        Nbt.Root root = Nbt.parse(raw);
        if (root.lossyKeys || !Arrays.equals(Nbt.write(root.name, root.value), raw)) {
            throw new IOException(where + " cannot be written back exactly, so it cannot be rewritten");
        }
        replacement.nbt(root.value);
        return Nbt.write(root.name, root.value);
    }

    // ------------------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------------------

    /**
     * Stores again every version of a file from the first one holding it, oldest first (as
     * chunks: rows later versions are built on are kept as they were, and only those); large
     * versions first, newest first. Returns how many. rows: {path, version, is a diff} of
     * the file, by version.
     */
    private int rewriteFile(String path, List<Object[]> rows, TreeSet<Integer> holding, Set<String> affectedPaths) throws IOException {
        int first = holding.first();
        Set<Integer> large = new HashSet<>();
        Set<Integer> sameAs = new HashSet<>();
        for (Object[] row : rows) {
            int v = (Integer) row[1];
            if (v < first) {
                continue;
            }
            Object[] raw = store.rawFileRow(path, v);
            if (!(Boolean) row[2] && (Integer) raw[1] == FileEncoding.SAME_AS) {
                sameAs.add(v);  // follows the version it has the content of
            } else if (LargeFiles.isLargeVersion(store, path, v, store.getFile(path, v))) {
                large.add(v);
            }
        }
        // Large versions, newest first: each is read through its chain of old rows as it is
        // rewritten whole. An append diff holds what its base holds, so every large version
        // built on one holding it holds it too.
        int count = 0;
        List<Integer> largeHolding = new ArrayList<>();
        for (int v : large) {
            if (holding.contains(v)) {
                largeHolding.add(v);
            }
        }
        largeHolding.sort(Collections.reverseOrder());
        for (int v : largeHolding) {
            storeLargeReplaced(path, v);
            changedFiles.add(path + "\0" + v);
            count++;
        }
        for (Object[] row : rows) {
            int v = (Integer) row[1];
            if (v < first || sameAs.contains(v) || large.contains(v)) {
                continue;
            }
            byte[] oldData = Chains.fileData(oldFileRows, path, v);
            if (oldData == null) {
                throw new IOException("Cannot rebuild " + path + " v" + v);
            }
            byte[] data = holding.contains(v) ? replaceFileData(path, oldData) : oldData;
            String[] base = (Boolean) row[2] ? fileDiffBase(path, v) : null;
            boolean baseChanged = base != null && changedFiles.contains(base[0] + "\0" + base[1]);
            boolean otherBase = base != null && !base[0].equals(path);
            if (Arrays.equals(oldData, data) && !baseChanged && !(otherBase && affectedPaths.contains(base[0]))) {
                continue;
            }
            byte[] diff = null;
            if (base != null && !otherBase) {
                int b = Integer.parseInt(base[1]);
                byte[] baseData = Chains.fileData(store, path, b);  // the base as stored now
                diff = baseData == null ? null : fileDiff(store.getFile(path, v).data, b, baseData, data);
            }
            saveIfNeeded(path, v);
            if (diff != null) {
                store.putFile(path, v, diff, true, XXHash.xxh3Digest(data), false, FileEncoding.RAW, (long) data.length);
            } else {
                if (base != null) {
                    storedWhole++;
                }
                FileEncoding.Encoded encoded = FileEncoding.encodeFull(data);
                store.putFile(path, v, encoded.data, false, XXHash.xxh3Digest(data), false, encoded.encoding, (long) data.length);
            }
            changedFiles.add(path + "\0" + v);
            count++;
        }
        return count;
    }

    /** File rows ("path\0version") a version still to be rewritten is built on, directly. */
    private final Set<String> neededFileRows = new HashSet<>();
    /** Versions with the same content as another ("path\0version" of that other -> theirs). */
    private final Map<String, List<String>> sameAsByTarget = new HashMap<>();
    /** File rows as they were before being stored again, while a later version needs them. */
    private final Map<String, BackupStore.Row> savedFiles = new HashMap<>();
    private final Chains.Rows oldFileRows = new Chains.Rows() {
        @Override
        public BackupStore.Row chunk(String region, int x, int z, int version) {
            throw new UnsupportedOperationException();
        }

        @Override
        public BackupStore.Row file(String path, int version) {
            BackupStore.Row row = savedFiles.get(path + "\0" + version);
            return row != null ? row : store.getFile(path, version);
        }
    };

    /** Finds the rows later versions are built on (before any is stored again). */
    private void findNeededFileRows(Map<String, TreeSet<Integer>> files, Map<String, List<Object[]>> rowsByPath) throws IOException {
        for (Object[] ref : store.crossFileReferences()) {
            Object[] raw = store.rawFileRow((String) ref[0], (Integer) ref[1]);
            if (raw != null && (Integer) raw[1] == FileEncoding.SAME_AS) {
                sameAsByTarget.computeIfAbsent(ref[2] + "\0" + ref[3], k -> new ArrayList<>()).add(ref[0] + "\0" + ref[1]);
            }
        }
        for (Map.Entry<String, TreeSet<Integer>> f : files.entrySet()) {
            for (Object[] row : rowsByPath.getOrDefault(f.getKey(), Collections.emptyList())) {
                if ((Integer) row[1] >= f.getValue().first() && (Boolean) row[2]) {
                    String[] base = fileDiffBase(f.getKey(), (Integer) row[1]);
                    if (base != null) {
                        neededFileRows.add(base[0] + "\0" + base[1]);
                    }
                }
            }
        }
    }

    /**
     * Keeps a file row as it was before it is stored again, if a later version is built on
     * it, and the versions with its content that one is built on (they follow it).
     */
    private void saveIfNeeded(String path, int version) {
        String row = path + "\0" + version;
        if (neededFileRows.contains(row) && !savedFiles.containsKey(row)) {
            savedFiles.put(row, store.getFile(path, version));
        }
        for (String same : sameAsByTarget.getOrDefault(row, Collections.emptyList())) {
            if (neededFileRows.contains(same) && !savedFiles.containsKey(same)) {
                int nul = same.lastIndexOf('\0');
                savedFiles.put(same, store.getFile(same.substring(0, nul), Integer.parseInt(same.substring(nul + 1))));
            }
        }
    }

    /** The diff of data against base version b (as the old diff was: an append or NBT diff), or null. */
    private byte[] fileDiff(byte[] oldDiff, int b, byte[] baseData, byte[] data) {
        if (FileEncoding.isAppend(oldDiff)) {
            if (data.length > baseData.length && startsWith(data, baseData)) {
                return FileEncoding.encodeAppend(b, data, baseData.length);
            }
            return null;
        }
        Diff diff = ChunkDiffs.computeFileDiff(baseData, data, ":" + b, verify);
        return diff != null ? diff.serialized : null;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /** {base path, base version} of a file diff (as stored), or null. */
    private String[] fileDiffBase(String path, int version) throws IOException {
        if (!Boolean.TRUE.equals(store.isFileDiff(path, version))) {
            return null;
        }
        BackupStore.Row row = store.getFile(path, version);
        if (row == null || !row.isDiff) {
            return null;
        }
        if (FileEncoding.isAppend(row.data)) {
            return new String[]{FileEncoding.appendBasePath(row.data, path), String.valueOf(FileEncoding.appendBase(row.data))};
        }
        Integer b = DiffCodec.deserialize(row.data).baseVersion();
        return b == null ? null : new String[]{path, String.valueOf(b)};
    }

    /**
     * A file's bytes with the replacement made: in its NBT (which must write back exactly),
     * in the bytes inside a gzip file that is not NBT (a compressed log), or in its bytes.
     */
    private byte[] replaceFileData(String path, byte[] data) throws IOException {
        byte[] region = replaceRegion(path, data);
        if (region != null) {
            return region;
        }
        if (ZipEntries.searched(path, data)) {
            try {
                return ZipEntries.rewrite(data, replacement::text, this::replaceFileData);
            } catch (java.util.zip.ZipException notZip) {
                // not a readable zip after all: replaced in its bytes below
            }
        }
        if (ChunkDiffs.isNbtFile(path) || ChunkDiffs.isNbtData(data)) {
            Compression.Container c;
            try {
                c = Compression.decompressNbtContainer(data);
            } catch (IOException e) {
                c = null;
            }
            if (c != null) {
                Nbt.Root root = null;
                try {
                    root = Nbt.parse(c.raw);
                } catch (RuntimeException notNbt) {
                    // searched as bytes below
                }
                if (root != null) {
                    return Compression.compressNbtContainer(replaceNbt(c.raw, path), c.container);
                }
                if (!c.container.equals("raw")) {
                    byte[] replaced = replacement.bytes(c.raw);
                    return replaced == c.raw ? data : Compression.compressNbtContainer(replaced, c.container);
                }
            }
        }
        return replacement.bytes(data);
    }

    /**
     * A region file stored as a file (in a zipped world, say) with the replacement made in
     * its chunks' NBT, written again (fresh sectors, the same timestamps); null if it is not
     * a region file.
     */
    private byte[] replaceRegion(String path, byte[] data) throws IOException {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (!lower.endsWith(".mca") && !lower.endsWith(".mcr")) {
            return null;
        }
        io.github.dcc5480.dragonbackup.core.io.RegionFile region;
        List<io.github.dcc5480.dragonbackup.core.io.RegionFile.Chunk> chunks;
        try {
            region = new io.github.dcc5480.dragonbackup.core.io.RegionFile(java.nio.file.Paths.get(path), data);
            chunks = region.chunks();
        } catch (IOException | RuntimeException notRegion) {
            return null;
        }
        if (chunks.isEmpty()) {
            return null;
        }
        io.github.dcc5480.dragonbackup.core.io.RegionWriter writer = new io.github.dcc5480.dragonbackup.core.io.RegionWriter();
        boolean changed = false;
        for (io.github.dcc5480.dragonbackup.core.io.RegionFile.Chunk chunk : chunks) {
            byte[] blob = chunk.blob;
            byte[] raw = (blob[4] & 0x80) != 0 ? null : Compression.decompressChunk(blob);
            if (raw != null) {
                byte[] replaced = replaceNbt(raw, path + " chunk " + chunk.x + "," + chunk.z);
                if (!Arrays.equals(raw, replaced)) {
                    blob = Compression.compressChunk(replaced, blob[4] & 0x7F);
                    changed = true;
                }
            }
            writer.addChunk(chunk.x, chunk.z, blob, region.timestamp(chunk.x, chunk.z));
        }
        if (!changed) {
            return data;
        }
        byte[] table = region.timestampTable();
        if (table != null) {
            writer.setTimestampTable(table);
        }
        return writer.toBytes();
    }

    /** Stores a large file's version again whole, in parts, with the replacement made as it streams. */
    private void storeLargeReplaced(String path, int version) throws IOException {
        LargeFiles.PartOutputStream out = new LargeFiles.PartOutputStream(store);
        try (java.io.BufferedInputStream in = new java.io.BufferedInputStream(LargeFiles.openVersion(store, path, version, true), 1 << 16)) {
            in.mark(4);
            byte[] head = new byte[4];
            int n = 0;
            int r;
            while (n < 4 && (r = in.read(head, n, 4 - n)) > 0) {
                n += r;
            }
            in.reset();
            if (n == 4 && ZipEntries.searched(path, head)) {
                ZipEntries.rewrite(in, out, replacement::text, this::replaceFileData, this::replaceStream);
            } else {
                replaceStream(in, out);
            }
        }
        out.close();
        byte[] k = out.keys();
        byte[] old = store.partKeysOf(path, version);
        for (int i = 0; old != null && i + LargeFiles.KEY_SIZE <= old.length; i += LargeFiles.KEY_SIZE) {
            replacedParts.add(java.nio.ByteBuffer.wrap(Arrays.copyOfRange(old, i, i + LargeFiles.KEY_SIZE)));
        }
        store.putFile(path, version, k, false, LargeFiles.contentHash(k), true, FileEncoding.RAW, out.size());
    }

    /** Copies in to out with the replacement made in its bytes as they stream. */
    private void replaceStream(InputStream in, java.io.OutputStream out) throws IOException {
        int keep = replacement.overlap();
        byte[] buf = new byte[1 << 20];
        String carry = "";
        while (true) {
            int n = in.read(buf);
            boolean last = n < 0;
            String s = carry + (last ? "" : new String(buf, 0, n, StandardCharsets.ISO_8859_1));
            int safeEnd = last ? s.length() : Math.max(0, s.length() - keep);
            StringBuilder replaced = new StringBuilder();
            int emitted = replacement.replaceLatin1(s, safeEnd, replaced);
            byte[] bytes = replaced.toString().getBytes(StandardCharsets.ISO_8859_1);
            out.write(bytes, 0, bytes.length);
            carry = s.substring(emitted);
            if (last) {
                break;
            }
        }
    }

    /** Parts of large versions stored again: deleted at the end unless something else names them. */
    private final Set<java.nio.ByteBuffer> replacedParts = new HashSet<>();

    // ------------------------------------------------------------------------------
    // Snapshots
    // ------------------------------------------------------------------------------

    /** The edit note for a snapshot naming changed versions, or null if it names none. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> editNote(Map<String, Object> regions, Map<String, Object> files, Set<String> changedFileNames,
                                         Set<String> changedChunkNames, Map<String, String> renamedKeys) {
        List<Object> changedList = new ArrayList<>();
        for (Map.Entry<String, Object> e : files.entrySet()) {
            Integer version = Manifests.parseFileRef(e.getValue()).version;
            boolean renamed = renamedKeys.containsKey(e.getKey());
            if (renamed || (version != null && changedFileNames.contains(e.getKey() + "\0" + version))) {
                changedList.add(renamed ? renamedKeys.get(e.getKey()) : e.getKey());
            }
        }
        Map<String, Object> chunkMap = new LinkedHashMap<>();
        for (Map.Entry<String, Object> r : regions.entrySet()) {
            if (!(r.getValue() instanceof Map)) {
                continue;
            }
            List<Object> coords = new ArrayList<>();
            for (Map.Entry<String, Object> c : ((Map<String, Object>) r.getValue()).entrySet()) {
                if (c.getKey().startsWith("_")) {
                    continue;
                }
                Integer version = Manifests.parseChunkRef(c.getValue()).version;
                if (version != null && changedChunkNames.contains(Manifests.rowsRegion(r.getKey(), r.getValue()) + "|" + c.getKey() + "|" + version)) {
                    coords.add(c.getKey());
                }
            }
            if (!coords.isEmpty()) {
                chunkMap.put(r.getKey(), coords);
            }
        }
        if (changedList.isEmpty() && chunkMap.isEmpty()) {
            return null;
        }
        Map<String, Object> edit = PayloadEdits.note("rewritten", note);
        if (noteAt != null) {
            edit.put("at", noteAt);  // the edit's own time: finished later, it is named once
        }
        edit.put("files", changedList);
        edit.put("chunks", chunkMap);
        return edit;
    }

    /** Renames keys, and drops the whole-file hashes of regions with changed chunks. */
    @SuppressWarnings("unchecked")
    private static void applyToPayload(Map<String, Object> regions, Map<String, Object> files, Set<String> changedChunkNames,
                                       Map<String, String> renamedKeys) {
        for (Map.Entry<String, String> e : renamedKeys.entrySet()) {
            if (files.containsKey(e.getKey())) {
                Map<String, Object> copy = new LinkedHashMap<>(files);
                files.clear();
                for (Map.Entry<String, Object> f : copy.entrySet()) {
                    files.put(f.getKey().equals(e.getKey()) ? e.getValue() : f.getKey(), f.getValue());
                }
            }
        }
        for (Map.Entry<String, Object> r : regions.entrySet()) {
            if (!(r.getValue() instanceof Map)) {
                continue;
            }
            Map<String, Object> entry = (Map<String, Object>) r.getValue();
            for (Map.Entry<String, Object> c : entry.entrySet()) {
                Integer version = c.getKey().startsWith("_") ? null : Manifests.parseChunkRef(c.getValue()).version;
                if (version != null && changedChunkNames.contains(Manifests.rowsRegion(r.getKey(), entry) + "|" + c.getKey() + "|" + version)) {
                    Map<String, Object> stripped = new ChunkMap(entry);
                    stripped.remove(Manifests.FILE_XXH3_KEY);
                    stripped.remove(Manifests.FILE_SIZE_KEY);
                    stripped.remove(Manifests.FILE_HASH_KEY);
                    r.setValue(stripped);
                    break;
                }
            }
        }
    }

    private long storeSize() {
        long size = 0;
        for (String n : new String[]{"store.db", "store.db-wal"}) {
            try {
                size += Files.size(store.root.resolve(n));
            } catch (IOException ignored) {
                // not there
            }
        }
        return size;
    }
}
