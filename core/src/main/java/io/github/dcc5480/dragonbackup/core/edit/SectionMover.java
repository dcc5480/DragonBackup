package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.snapshot.Chains;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator;
import io.github.dcc5480.dragonbackup.core.snapshot.Verifier;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.FileEncoding;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Moves files and region files between a store's two sections (move-private, move-main), in
 * every snapshot that holds them: for paths that belonged in the private section but were
 * backed up in the store itself, or the other way round.
 *
 * <p>Both sections number a version by the snapshot that stored it, and a snapshot keeps a path
 * in one section only, so a path's stored versions move as they are, numbers, diffs and all
 * (BackupStore.copyRowsFrom): chains stay as long as they were, and nothing is computed
 * again. Only a version stored as a reference to another path that stays behind (the same
 * content, a renamed log's added lines) is stored whole instead. Then each snapshot's entry
 * moves: a main snapshot sharing an earlier one's private section (a chunk range backup) gets
 * its own, a copy of that one. The moved versions are checked where they now are; only
 * then do the source section's snapshots stop naming them, and its versions go as they do
 * for remove (StoreEditor, Collector).
 *
 * <p>Interrupted, the store stays consistent (at worst a path is in both sections, with the same
 * content), and moving again finishes the job; the move is recorded until it is done
 * (UnfinishedEdit), so the next backup or edit finishes it even if nobody runs it again,
 * erasing what it left in the section it moved from. The store's write lock keeps backups out.
 * Later backups put a path where the rules say: change the rules too, or the next backup
 * stores it in the old section again.
 */
public final class SectionMover {
    public static final class Result {
        /** Paths moved, by snapshot. */
        public final Map<Integer, List<String>> moved = new TreeMap<>();
        public long rowsCopied;
        /** Versions stored whole where they are now, as they referred to a path that stayed behind. */
        public long storedWhole;
        /** Private snapshots made for snapshots that had none, or shared another's. */
        public long privateSnapshotsMade;
        public Collector.Stats collected = new Collector.Stats();
        public long sizeBefore;
        public long sizeAfter;
        public boolean dryRun;
        public final List<String> warnings = new ArrayList<>();
        /**
         * Versions of paths that stay but hold what is moving (the same content, or a renamed
         * log's earlier lines): move-private is refused while there are any, unless leaveCopies;
         * move-main only reports them (what stays private keeps nothing from anyone).
         */
        public final List<String> copiesLeft = new ArrayList<>();

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Object> bySnapshot = new LinkedHashMap<>();
            for (Map.Entry<Integer, List<String>> e : moved.entrySet()) {
                bySnapshot.put(String.valueOf(e.getKey()), new ArrayList<Object>(e.getValue()));
            }
            m.put("moved", bySnapshot);
            m.put("rows_copied", rowsCopied);
            m.put("stored_whole_moved", storedWhole);
            m.put("private_snapshots_made", privateSnapshotsMade);
            m.put("copies_left", new ArrayList<Object>(copiesLeft));
            EditFinish.put(m, collected);
            m.put("store_size_before", sizeBefore);
            m.put("store_size_after", sizeAfter);
            m.put("warnings", new ArrayList<Object>(warnings));
            m.put("dry_run", dryRun);
            return m;
        }
    }

    private final BackupStore store;
    private final boolean toPrivate;
    private final Predicate<String> selects;
    private final List<String> patternList;
    private final String note;
    private final boolean compact;
    private final int threads;
    /** Told how far the move has got (the command line's progress meter). */
    public EditProgress progress = EditProgress.NONE;
    /** Move even when versions of paths that stay hold what is moving (Result.copiesLeft). */
    public boolean leaveCopies;
    /** Recorded on its own (UnfinishedEdit); not within apply-private-rules, whose record covers both its moves. */
    private boolean ownRecord = true;

    /** A move refused before it changed anything: the record it began goes with it. */
    static final class Refused extends IOException {
        Refused(String message) {
            super(message);
        }
    }
    /** Finishing a move cut short: what it left in the section it moved from goes, even with nothing more to move. */
    private boolean finishing;

    /**
     * @param store     the store (its main section)
     * @param toPrivate move into the private section (else into the store itself)
     * @param compact   rebuild the section moved from afterwards if the disk has room (EditFinish)
     */
    public SectionMover(BackupStore store, boolean toPrivate, List<String> patterns, String note, boolean compact, int threads) {
        this(store, toPrivate, ScanPolicy.compilePatterns(patterns)::excludes, patterns, note, compact, threads);
    }

    /** Moves the paths selects accepts (keys as in the manifests): apply-private-rules' choice. */
    public SectionMover(BackupStore store, boolean toPrivate, Predicate<String> selects, List<String> patterns, String note, boolean compact,
                     int threads) {
        this.store = store;
        this.toPrivate = toPrivate;
        this.patternList = patterns;
        this.selects = selects;
        this.note = note == null || note.trim().isEmpty() ? null : note.trim();
        this.compact = compact;
        this.threads = Math.max(1, threads);
    }

    /**
     * Which section apply-private-rules puts each stored path in: the latest snapshot's recorded
     * rules (lastBackup; Manifests.POLICY_RULES_KEY, per folder for a snapshot of several), or
     * else the defaults for the store's kind; then each rule file's lines, then privately as
     * "?" rules, in that order, so later ones win. True: the private section.
     */
    public static Predicate<String> privateRules(BackupStore store, boolean lastBackup, List<Path> files, List<String> privately)
            throws IOException {
        return privateRules(privateRuleLines(store, lastBackup, files, privately));
    }

    /**
     * The rules privateRules applies, resolved to their lines (rule files read): {folder of a
     * snapshot of several, or "" for the whole: [rules]}, as apply-private-rules records them
     * (UnfinishedEdit), so finishing it later applies the same rules whatever the files say then.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, List<String>> privateRuleLines(BackupStore store, boolean lastBackup, List<Path> files, List<String> privately)
            throws IOException {
        Map<String, List<String>> resolved = new LinkedHashMap<>();
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        if (manifests.isEmpty()) {
            return resolved;
        }
        int latest = manifests.lastKey();
        Map<String, Object> main = Manifests.loadMain(store, latest);
        Map<String, List<String>> base = new LinkedHashMap<>();
        if (lastBackup) {
            Object meta = main.get("metadata");
            Object recorded = meta instanceof Map ? ((Map<String, Object>) meta).get(Manifests.POLICY_RULES_KEY) : null;
            if (!(recorded instanceof Map)) {
                throw new IOException("Snapshot " + latest + " recorded no rules (made by an earlier version, or the store was copied without "
                        + PrivateData.DIR + "/, where they are kept): give the rules with --rules or --private instead");
            }
            for (Map.Entry<String, Object> e : ((Map<String, Object>) recorded).entrySet()) {
                List<String> lines = new ArrayList<>();
                if (e.getValue() instanceof List) {
                    for (Object line : (List<Object>) e.getValue()) {
                        lines.add(String.valueOf(line));
                    }
                }
                base.put(e.getKey(), lines);
            }
        } else {
            base.put("", "environment".equals(main.get("snapshot_kind")) ? ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS : ScanPolicy.DEFAULT_WORLD_PATTERNS);
        }
        List<String> more = new ArrayList<>();
        for (String p : privately) {
            more.add("?" + p);
        }
        for (Map.Entry<String, List<String>> e : base.entrySet()) {
            ScanPolicy policy = new ScanPolicy(e.getValue(), more, files, java.util.Collections.<Path>emptyList());
            resolved.put(e.getKey(), policy.rules(store.root));
        }
        return resolved;
    }

    /** Which section each stored path goes in by rule lines (privateRuleLines): true, the private section. */
    public static Predicate<String> privateRules(Map<String, List<String>> lines) {
        if (lines.isEmpty()) {
            return key -> false;
        }
        Map<String, ScanPolicy.Compiled> compiled = new HashMap<>();
        for (Map.Entry<String, List<String>> e : lines.entrySet()) {
            compiled.put(e.getKey(), ScanPolicy.compileRules(e.getValue()));
        }
        ScanPolicy.Compiled whole = compiled.get("");
        if (whole != null) {
            return whole::isPrivate;
        }
        return key -> {
            int slash = key.indexOf('/');
            ScanPolicy.Compiled folder = slash < 0 ? null : compiled.get(key.substring(0, slash));
            return folder != null && folder.isPrivate(key.substring(slash + 1));
        };
    }

    /**
     * apply-private-rules: every stored path goes to the section the rules (privateRuleLines)
     * choose, in every snapshot: into the private section first (refused, before anything
     * changes, if copies would stay behind, unless leaveCopies), then out of it, both under
     * the store's write lock. Returns both moves' results.
     */
    public static Result[] applyRules(BackupStore store, Map<String, List<String>> rules, String note, boolean compact, int threads,
                                      boolean leaveCopies, boolean dryRun, EditProgress progress) throws IOException {
        try (Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: apply the rules once it is done");
            }
            return applyRulesHoldingLock(store, rules, note, compact, threads, leaveCopies, dryRun, progress);
        }
    }

    /**
     * applyRules with the store's write lock held: refused while snapshots are missing
     * (EditGuard); not a dry run, recorded until done (the rules as lines), another edit cut
     * short finished first, and this same one cut short gone on with.
     */
    static Result[] applyRulesHoldingLock(BackupStore store, Map<String, List<String>> rules, String note, boolean compact, int threads,
                                          boolean leaveCopies, boolean dryRun, EditProgress progress) throws IOException {
        EditGuard.refuse(store, "apply-private-rules");
        boolean recorded = !dryRun && UnfinishedEdit.recorded(store);
        boolean finishing = false;
        String finished = null;
        if (recorded) {
            Map<String, Object> edit = new LinkedHashMap<>();
            edit.put("command", UnfinishedEdit.APPLY_RULES);
            Map<String, Object> recordedRules = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : rules.entrySet()) {
                recordedRules.put(e.getKey(), new ArrayList<Object>(e.getValue()));
            }
            edit.put("rules", recordedRules);
            if (note != null && !note.trim().isEmpty()) {
                edit.put("note", note.trim());
            }
            edit.put("compact", compact);
            edit.put("leave_copies", leaveCopies);
            Map<String, Object> pending = UnfinishedEdit.read(store.root);
            if (pending != null && UnfinishedEdit.same(pending, edit)) {
                finishing = true;
            } else if (pending != null) {
                finished = UnfinishedEdit.finishLocked(store);
            }
            UnfinishedEdit.begin(store, edit);
        }
        Predicate<String> isPrivate = privateRules(rules);
        List<String> none = java.util.Collections.emptyList();
        SectionMover in = new SectionMover(store, true, isPrivate, none, note, compact, threads);
        in.leaveCopies = leaveCopies;
        in.progress = progress;
        in.ownRecord = false;
        in.finishing = finishing;
        Result into;
        try {
            into = in.moveHoldingLock(dryRun);
        } catch (Refused e) {
            if (recorded && !finishing) {
                UnfinishedEdit.end(store);  // nothing was moved: no edit to finish
            }
            throw e;
        }
        if (finished != null) {
            into.warnings.add(0, finished);
        }
        SectionMover out = new SectionMover(store, false, isPrivate.negate(), none, note, compact, threads);
        out.progress = progress;
        out.ownRecord = false;
        out.finishing = finishing;
        Result[] both = {into, out.moveHoldingLock(dryRun)};
        if (recorded) {
            UnfinishedEdit.end(store);
        }
        return both;
    }

    private String target() {
        return toPrivate ? "the private section" : "the store itself";
    }

    private String source() {
        return toPrivate ? "the store itself" : "the private section";
    }

    public Result move(boolean dryRun) throws IOException {
        try (Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: move once it is done");
            }
            return moveHoldingLock(dryRun);
        }
    }

    /**
     * move, with the store's write lock held: refused while snapshots are missing
     * (EditGuard); not a dry run, recorded until done (but within apply-private-rules),
     * another edit cut short finished first, and this same one cut short gone on with.
     */
    Result moveHoldingLock(boolean dryRun) throws IOException {
        Result result = new Result();
        result.dryRun = dryRun;
        EditGuard.refuse(store, toPrivate ? "move-private" : "move-main");
        boolean recorded = !dryRun && ownRecord && UnfinishedEdit.recorded(store);
        if (recorded) {
            Map<String, Object> edit = new LinkedHashMap<>();
            edit.put("command", toPrivate ? UnfinishedEdit.MOVE_PRIVATE : UnfinishedEdit.MOVE_MAIN);
            edit.put("paths", new ArrayList<Object>(patternList));
            if (note != null) {
                edit.put("note", note);
            }
            edit.put("compact", compact);
            edit.put("leave_copies", leaveCopies);
            Map<String, Object> pending = UnfinishedEdit.read(store.root);
            if (pending != null && UnfinishedEdit.same(pending, edit)) {
                finishing = true;
            } else if (pending != null) {
                result.warnings.add(UnfinishedEdit.finishLocked(store));
            }
            UnfinishedEdit.begin(store, edit);
        }
        try {
            moveBody(dryRun, result);
        } catch (Refused e) {
            if (recorded && !finishing) {
                UnfinishedEdit.end(store);  // nothing was moved: no edit to finish
            }
            throw e;
        }
        if (recorded) {
            UnfinishedEdit.end(store);
        }
        return result;
    }

    private void moveBody(boolean dryRun, Result result) throws IOException {
        Path privatePath = PrivateData.store(store.root);
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        // Which private snapshot each snapshot names.
        Map<Integer, Integer> parts = new TreeMap<>();
        for (int v : manifests.keySet()) {
            Object meta = Manifests.loadMain(store, v).get("metadata");
            Object named = meta instanceof Map ? ((Map<?, ?>) meta).get(SnapshotCreator.PRIVATE_SNAPSHOT_KEY) : null;
            if (named instanceof Number) {
                parts.put(v, ((Number) named).intValue());
            }
        }
        if (!Files.isDirectory(privatePath)) {
            if (!parts.isEmpty()) {
                throw new Refused("The snapshots name private sections, but the store's (" + PrivateData.DIR + "/store) is missing,"
                        + " as when it was copied without " + PrivateData.DIR + "/: nothing was moved");
            }
            if (!toPrivate) {
                return;
            }
            if (dryRun) {
                Set<String> fileKeys = new TreeSet<>();
                plan(null, manifests, parts, result, new TreeMap<>(), new TreeSet<>(), fileKeys);
                result.copiesLeft.addAll(copiesLeftBehind(store, fileKeys));
                return;
            }
        }
        result.sizeBefore = EditFinish.storeSize(store);
        try (BackupStore priv = PrivateData.open(store); Closeable privateLock = priv.writeLock(false)) {
            if (privateLock == null) {
                throw new Refused("Another edit is writing to the store's private section: move once it is done");
            }
            result.sizeBefore += EditFinish.storeSize(priv);
            moveLocked(priv, manifests, parts, dryRun, result);
            result.sizeAfter = EditFinish.storeSize(store) + EditFinish.storeSize(priv);
        }
        if (dryRun) {
            result.sizeAfter = result.sizeBefore;
        }
    }

    private void moveLocked(BackupStore priv, TreeMap<Integer, Path> manifests, Map<Integer, Integer> parts, boolean dryRun, Result result)
            throws IOException {
        BackupStore source = toPrivate ? store : priv;
        BackupStore target = toPrivate ? priv : store;
        // Entries moving, by snapshot: {regions, files}.
        Map<Integer, Map<String, Object>[]> plan = new TreeMap<>();
        Set<String> regionKeys = new TreeSet<>();
        Set<String> fileKeys = new TreeSet<>();
        plan(priv, manifests, parts, result, plan, regionKeys, fileKeys);
        if (plan.isEmpty()) {
            if (finishing && !dryRun) {
                // A move cut short after its snapshots stopped naming the paths where they were:
                // what is left of them there goes, as remove leaves nothing of what it removes.
                StoreEditor editor = new StoreEditor(source, selects, patternList, source.manifestFiles().keySet(), note, compact);
                editor.action = "moved";
                editor.progress = progress;
                StoreEditor.Result removed = editor.removeLocked(false);
                result.collected = removed.collected;
                result.warnings.addAll(removed.warnings);
            }
            return;
        }
        result.copiesLeft.addAll(copiesLeftBehind(source, fileKeys));
        if (dryRun) {
            return;
        }
        if (!toPrivate) {
            for (String c : result.copiesLeft) {
                Log.warning("Staying in the private section: " + c);
            }
        } else if (!result.copiesLeft.isEmpty() && !leaveCopies) {
            for (String c : result.copiesLeft) {
                Log.warning("Not moved: " + c);
            }
            int shown = Math.min(100, result.copiesLeft.size());
            throw new Refused(result.copiesLeft.size() + " stored version(s) of paths that would stay in " + source()
                    + " hold what is moving (the same content, or a log renamed with lines added), so it would not be only in "
                    + target() + ":\n  " + String.join("\n  ", result.copiesLeft.subList(0, shown))
                    + (shown < result.copiesLeft.size() ? "\n  (and " + (result.copiesLeft.size() - shown) + " more, all in the store's log)" : "")
                    + "\nMove those paths too, or add --leave-copies to move anyway (the copies stay where they are). Nothing was moved");
        }
        Predicate<String> moving = key -> regionKeys.contains(key) || fileKeys.contains(key);

        // 1. The versions, where they go.
        // A region file Minecraft moved has its chunks under its old path (Manifests.ROWS_KEY).
        Set<String> regionRows = new TreeSet<>();
        for (Map<String, Object>[] p : plan.values()) {
            for (Map.Entry<String, Object> e : p[0].entrySet()) {
                regionRows.add(Manifests.rowsRegion(e.getKey(), e.getValue()));
            }
        }
        progress.stage("Copying", regionRows.size() + fileKeys.size(), 0);
        for (String key : regionRows) {
            result.rowsCopied += target.copyRowsFrom(source, key, true);
            progress.items(1);
        }
        for (String key : fileKeys) {
            result.rowsCopied += target.copyRowsFrom(source, key, false);
            result.storedWhole += storeWholeWhatStaysBehind(source, target, key, fileKeys);
            progress.items(1);
        }
        target.flush();

        // 2. The snapshots there name them: in the private section, the one each snapshot names
        // (its own, or one it goes on sharing), or one made for it.
        Set<Integer> changed = new TreeSet<>(plan.keySet());
        Set<Integer> made = new TreeSet<>();
        if (toPrivate) {
            Set<Integer> named = new TreeSet<>();
            for (int v : plan.keySet()) {
                Integer shared = parts.get(v);
                if (shared != null && priv.manifestPath(shared) != null
                        && (shared == v || sameAsShared(plan.get(v), shared, parts, plan))) {
                    named.add(shared);
                    continue;
                }
                makePrivateSnapshot(priv, v, Manifests.loadMain(store, v), shared);
                made.add(v);
                named.add(v);
            }
            changed = named;
        }
        result.privateSnapshotsMade = made.size();
        PayloadEdits.rewrite(target, target.manifestFiles(), changed, (v, regions, files) -> {
            for (Map.Entry<String, Object> e : plan.get(v)[0].entrySet()) {
                regions.put(e.getKey(), mergeRegion(v, e.getKey(), regions.get(e.getKey()), e.getValue()));
            }
            for (Map.Entry<String, Object> e : plan.get(v)[1].entrySet()) {
                files.put(e.getKey(), mergeFile(v, e.getKey(), files.get(e.getKey()), e.getValue()));
            }
        }, v -> {
            Map<String, Object> edit = PayloadEdits.note("moved", note);
            edit.put("paths_moved", (long) result.moved.get(v).size());
            edit.put("from", toPrivate ? "main" : "private");
            return edit;
        }, null);
        PayloadEdits.dropUnnamed(target);  // a move cut short may have left some

        // 3. Checked where they are now, before anything goes from where they were.
        progress.stage("Checking", changed.size(), 0);
        Verifier verifier = new Verifier(target, threads);
        try {
            for (int v : changed) {
                Verifier.Result r = verifier.verifyPaths(v, moving);
                if (!r.valid()) {
                    List<String> problems = new ArrayList<>(r.missing);
                    problems.addAll(r.mismatches);
                    throw new IOException("The moved versions in " + target() + " did not check out (snapshot " + v + ": "
                            + String.join("; ", problems.subList(0, Math.min(5, problems.size())))
                            + "). Nothing was taken out of " + source() + ", which still holds them");
                }
                progress.items(1);
            }
        } finally {
            verifier.close();
        }
        // A snapshot that shared another's private section names its own from now on.
        for (int v : made) {
            Map<String, Object> main = Manifests.loadMain(store, v);
            @SuppressWarnings("unchecked")
            Map<String, Object> meta = main.get("metadata") instanceof Map ? (Map<String, Object>) main.get("metadata") : new LinkedHashMap<>();
            meta.put(SnapshotCreator.PRIVATE_SNAPSHOT_KEY, (long) v);
            main.put("metadata", meta);
            Manifests.writeMain(store, manifests.get(v), main);
        }

        // 4. Out of the section they were in, as remove does it.
        StoreEditor editor = new StoreEditor(source, moving, patternList, source.manifestFiles().keySet(), note, compact);
        editor.action = "moved";
        editor.noteDetails.put("to", toPrivate ? "private" : "main");
        editor.progress = progress;
        StoreEditor.Result removed = editor.removeLocked(false);
        result.collected = removed.collected;
        for (String w : removed.warnings) {
            result.warnings.add(w);
        }
    }

    /** The entries moving, by snapshot, from the main snapshots' payloads or the private ones they name. */
    @SuppressWarnings("unchecked")
    private void plan(BackupStore priv, TreeMap<Integer, Path> manifests, Map<Integer, Integer> parts, Result result,
                      Map<Integer, Map<String, Object>[]> plan, Set<String> regionKeys, Set<String> fileKeys) throws IOException {
        Map<Integer, Map<String, Object>> privateManifests = new HashMap<>();
        Set<Integer> privateSnapshots = priv == null ? new TreeSet<>() : priv.manifestFiles().keySet();
        for (int v : manifests.keySet()) {
            Map<String, Object> m;
            if (toPrivate) {
                m = Manifests.load(store, v);
            } else {
                Integer pv = parts.get(v);
                if (pv == null || !privateSnapshots.contains(pv)) {
                    continue;
                }
                m = privateManifests.get(pv);
                if (m == null) {
                    m = Manifests.load(priv, pv);
                    privateManifests.put(pv, m);
                }
            }
            Map<String, Object> regions = new LinkedHashMap<>();
            Map<String, Object> files = new LinkedHashMap<>();
            Set<String> keys = new TreeSet<>();
            for (Map.Entry<String, Object> e : PayloadEdits.section(m, "regions").entrySet()) {
                if (selects.test(e.getKey())) {
                    regions.put(e.getKey(), e.getValue());
                    regionKeys.add(e.getKey());
                    keys.add(e.getKey());
                }
            }
            for (Map.Entry<String, Object> e : PayloadEdits.section(m, "other_files").entrySet()) {
                if (selects.test(e.getKey())) {
                    files.put(e.getKey(), e.getValue());
                    fileKeys.add(e.getKey());
                    keys.add(e.getKey());
                }
            }
            if (!keys.isEmpty()) {
                plan.put(v, new Map[]{regions, files});
                result.moved.put(v, new ArrayList<>(keys));
            }
        }
    }

    /**
     * A moved file's versions that refer to another path staying behind (the same content as
     * its version, or a renamed log's added lines on it), stored whole where they are now.
     * Returns how many.
     */
    private static long storeWholeWhatStaysBehind(BackupStore source, BackupStore target, String key, Set<String> moving) throws IOException {
        long stored = 0;
        for (int[] row : source.fileRows(key)) {
            int version = row[0];
            Object[] raw = target.rawFileRow(key, version);
            if (raw == null) {
                continue;
            }
            byte[] data = (byte[]) raw[0];
            String other = null;
            if ((int) raw[1] == FileEncoding.JAR) {
                // Its entries are in the other section's groups: stored whole where it is now.
                if (LargeFiles.isLargeVersion(source, key, version, source.getFile(key, version))) {
                    LargeFiles.PartWriter parts = new LargeFiles.PartWriter(target);
                    byte[] keys;
                    try (java.io.InputStream in = LargeFiles.openVersion(source, key, version, true)) {
                        keys = LargeFiles.read(in, parts);
                    }
                    target.putFile(key, version, keys, false, LargeFiles.contentHash(keys), true, FileEncoding.RAW, parts.size);
                    stored++;
                    continue;
                }
                byte[] content = fullData(source, key, version);
                if (content == null) {
                    throw new IOException(key + " v" + version + " cannot be read where it is: nothing was taken out of where it was");
                }
                FileEncoding.Encoded encoded = FileEncoding.encodeFull(content);
                target.putFile(key, version, encoded.data, false, source.getFileHash(key, version), false, encoded.encoding, (long) content.length);
                stored++;
                continue;
            }
            if ((int) raw[1] == FileEncoding.SAME_AS) {
                other = FileEncoding.decodeSameAs(data).path;
            } else if ((boolean) raw[2] && FileEncoding.isAppend(data)) {
                other = FileEncoding.appendBasePath(data, key);
            }
            if (other == null || other.equals(key) || moving.contains(other)) {
                continue;
            }
            byte[] content = (int) raw[1] == FileEncoding.SAME_AS ? fullData(source, key, version) : Chains.fileData(source, key, version);
            if (content == null) {
                throw new IOException(key + " v" + version + " cannot be read where it is: nothing was taken out of where it was");
            }
            byte[] hash = source.getFileHash(key, version);
            FileEncoding.SameAs same = target.findSameContent(key, hash, content);
            if (same != null && !(same.path.equals(key) && same.version == version)) {
                target.putFile(key, version, FileEncoding.encodeSameAs(same.path, same.version), false, hash, false, FileEncoding.SAME_AS,
                        (long) content.length);
            } else {
                FileEncoding.Encoded encoded = FileEncoding.encodeFull(content);
                target.putFile(key, version, encoded.data, false, hash, false, encoded.encoding, (long) content.length);
            }
            stored++;
        }
        target.flush();
        return stored;
    }

    private static byte[] fullData(BackupStore store, String key, int version) {
        BackupStore.Row row = store.getFile(key, version);
        return row == null ? null : row.data;
    }

    /**
     * A private snapshot under a snapshot's number, for one that had none or shared an
     * earlier one's (whose payload it starts with). One left there by an interrupted move,
     * which no snapshot names yet, is made again.
     */
    static void makePrivateSnapshot(BackupStore priv, int version, Map<String, Object> main, Integer shared) throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (shared != null && priv.manifestPath(shared) != null) {
            Map<String, Object> m = Manifests.load(priv, shared);
            payload.put("regions", new LinkedHashMap<>(PayloadEdits.section(m, "regions")));
            payload.put("other_files", new LinkedHashMap<>(PayloadEdits.section(m, "other_files")));
        } else {
            payload.put("regions", new LinkedHashMap<>());
            payload.put("other_files", new LinkedHashMap<>());
        }
        Path existing = priv.manifestPath(version);
        if (existing != null) {
            dropUnnamed(priv, version, existing);
        }
        Path path = priv.newManifestPath(version);
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : new String[]{"version", "name", "snapshot_kind", "minecraft_version", "data_version", "world_name", "created_at",
                "enable_diffs", "keys_exact"}) {
            if (main.containsKey(k)) {
                m.put(k, main.get(k));
            }
        }
        m.put("metadata", new LinkedHashMap<>());
        m.put("engine", "java");
        Manifests.putWriter(m);
        Path payloadPath = priv.payloadPath(path);
        Integer previous = priv.manifestFiles().lowerKey(version);
        String deltaOf = Manifests.writePayload(priv, payloadPath, payload, previous == null ? null : Manifests.payloadBaseForNext(priv, previous));
        m.put("payload_file", priv.snapshotsDir.relativize(payloadPath).toString().replace('\\', '/'));
        m.put("payload_format", "json.gz");
        if (deltaOf != null) {
            m.put("payload_delta_of", deltaOf);
        }
        Manifests.writeMain(priv, path, m);
        priv.holdSnapshots(java.util.Collections.singleton(version));
        priv.flush();
    }

    /** Deletes a private snapshot no snapshot names (its manifest, and its payload unless another names it); its versions stay. */
    private static void dropUnnamed(BackupStore priv, int version, Path manifest) throws IOException {
        Map<String, Object> main = Manifests.loadMain(priv, version);
        Object file = main.get("payload_file");
        priv.releaseSnapshots(java.util.Collections.singleton(version));
        priv.durable();  // before its manifest goes
        Files.deleteIfExists(PrivateData.snapshotFile(priv.root, manifest));
        Files.delete(manifest);
        if (file instanceof String) {
            for (int v : priv.manifestFiles().keySet()) {
                Map<String, Object> other = Manifests.loadMain(priv, v);
                if (file.equals(other.get("payload_file")) || file.equals(other.get("payload_delta_of"))) {
                    return;
                }
            }
            Files.deleteIfExists(priv.snapshotsDir.resolve((String) file));
        }
    }

    /**
     * Whether a snapshot sharing an earlier one's private section may go on sharing it: that
     * snapshot is the earlier one's own, and gains exactly the entries this one moves (a
     * chunk range backup lists the files and untouched region files of the snapshot it is
     * based on), so it will hold what this one lists.
     */
    private static boolean sameAsShared(Map<String, Object>[] moving, int shared, Map<Integer, Integer> parts,
                                        Map<Integer, Map<String, Object>[]> plan) {
        Map<String, Object>[] there = plan.get(shared);
        Integer own = parts.get(shared);
        if (there == null || own == null || own != shared) {
            return false;
        }
        return Manifests.jsonEquals(moving[0], there[0]) && Manifests.jsonEquals(moving[1], there[1]);
    }

    /**
     * Versions of paths staying in the section moved from that hold what is moving: the same
     * content (also stored as its own copy), or an append diff on a moving version (a log
     * renamed with lines added), or what a moving version is built on that way. Files only;
     * region files are not compared chunk by chunk. Empty files do not count.
     */
    static List<String> copiesLeftBehind(BackupStore source, Set<String> moving) {
        Set<String> out = new java.util.LinkedHashSet<>();
        Set<String> pairs = new java.util.HashSet<>();
        for (Object[] r : source.crossFileReferences()) {
            String path = (String) r[0];
            String other = (String) r[2];
            boolean pathMoves = moving.contains(path);
            if (pathMoves == moving.contains(other)) {
                continue;
            }
            if (pathMoves) {
                out.add(other + " v" + r[3] + " stays, and moving " + path + " v" + r[1] + " is stored as its content or with lines added to it");
                pairs.add(other + "\0" + r[3] + "\0" + path);
            } else {
                out.add(path + " v" + r[1] + " stays, stored as moving " + other + " v" + r[3] + "'s content or with lines added to it");
                pairs.add(path + "\0" + r[1] + "\0" + other);
            }
        }
        Map<java.nio.ByteBuffer, String[]> moved = new HashMap<>();
        byte[] empty = io.github.dcc5480.dragonbackup.core.hash.XXHash.xxh3Digest(new byte[0]);
        source.forEachFileHash((path, version, hash) -> {
            if (moving.contains(path) && !java.util.Arrays.equals(hash, empty)) {
                moved.putIfAbsent(java.nio.ByteBuffer.wrap(hash), new String[]{path, String.valueOf(version)});
            }
        });
        if (!moved.isEmpty()) {
            source.forEachFileHash((path, version, hash) -> {
                String[] m = moving.contains(path) ? null : moved.get(java.nio.ByteBuffer.wrap(hash));
                if (m != null && !pairs.contains(path + "\0" + version + "\0" + m[0])) {
                    out.add(path + " v" + version + " stays, with the same content as moving " + m[0] + " v" + m[1]);
                }
            });
        }
        return new ArrayList<>(out);
    }

    /**
     * A file's entry where it moves: the moved one, unless only it is a removal marker (a path
     * kept in the other section from that snapshot on); the same entry in both (an interrupted
     * move) is fine, two different ones are not.
     */
    private static Object mergeFile(int snapshot, String key, Object here, Object moved) throws IOException {
        if (here == null || (!live(here) && live(moved))) {
            return moved;
        }
        if (!live(moved) || Manifests.jsonEquals(here, moved)) {
            return here;
        }
        throw new IOException("Snapshot " + snapshot + " holds " + key + " in both sections, with different versions: nothing more was moved");
    }

    private static boolean live(Object fileEntry) {
        Manifests.Ref ref = Manifests.parseFileRef(fileEntry);
        return ref.version != null && !ref.removed;
    }

    /** A region file's entry where it moves: as for files, by whether either holds a chunk (a region file is never split). */
    @SuppressWarnings("unchecked")
    private static Object mergeRegion(int snapshot, String key, Object here, Object moved) throws IOException {
        if (!(here instanceof Map) || !(moved instanceof Map)) {
            return moved;
        }
        Map<String, Object> h = (Map<String, Object>) here;
        Map<String, Object> m = (Map<String, Object>) moved;
        boolean hereLive = holdsChunks(h);
        boolean movedLive = holdsChunks(m);
        if (hereLive && movedLive && !Manifests.jsonEquals(h, m)) {
            throw new IOException("Snapshot " + snapshot + " holds region file " + key + " in both sections: nothing more was moved");
        }
        Map<String, Object> kept = hereLive ? h : m;
        Map<String, Object> other = hereLive ? m : h;
        Map<String, Object> out = new LinkedHashMap<>(kept);
        // The other's removal markers for chunks this one does not list.
        for (Map.Entry<String, Object> c : other.entrySet()) {
            if (!c.getKey().startsWith("_") && !out.containsKey(c.getKey())) {
                out.put(c.getKey(), c.getValue());
            }
        }
        return out;
    }

    private static boolean holdsChunks(Map<String, Object> region) {
        for (Map.Entry<String, Object> c : region.entrySet()) {
            if (!c.getKey().startsWith("_")) {
                Manifests.Ref ref = Manifests.parseChunkRef(c.getValue());
                if (ref.version != null && !ref.removed) {
                    return true;
                }
            }
        }
        return false;
    }
}
