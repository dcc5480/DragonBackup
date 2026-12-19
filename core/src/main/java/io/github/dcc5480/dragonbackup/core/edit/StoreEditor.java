package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Removes files, and whole region files, from snapshots (the remove command), and erases
 * the stored versions no snapshot names any more.
 *
 * <p>The chosen snapshots' payloads lose every path the patterns select (gitignore rules,
 * the last matching rule deciding); each gets an edit note (Manifests.EDITS_KEY) without the
 * removed paths, which may themselves be private (a player's UUID). Payloads are rewritten
 * first (PayloadEdits); then the Collector deletes the versions of those paths no snapshot
 * names, leaving placeholders where kept versions are built on them; then the store is
 * compacted (EditFinish). Interrupted, the store stays consistent, and removing again
 * finishes the job; the remove is recorded until it is done (UnfinishedEdit), so the next
 * backup or edit finishes it even if nobody runs it again. The store's write lock keeps
 * backups out meanwhile.
 */
public final class StoreEditor {
    public static final class Result {
        /** Paths removed, by snapshot (changed snapshots only). */
        public final Map<Integer, List<String>> removed = new TreeMap<>();
        public Collector.Stats collected = new Collector.Stats();
        public long payloadsWritten;
        public long sizeBefore;
        public long sizeAfter;
        public boolean dryRun;
        public final List<String> warnings = new ArrayList<>();

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Object> bySnapshot = new LinkedHashMap<>();
            for (Map.Entry<Integer, List<String>> e : removed.entrySet()) {
                bySnapshot.put(String.valueOf(e.getKey()), new ArrayList<Object>(e.getValue()));
            }
            m.put("removed", bySnapshot);
            EditFinish.put(m, collected);
            m.put("payloads_written", payloadsWritten);
            m.put("store_size_before", sizeBefore);
            m.put("store_size_after", sizeAfter);
            m.put("warnings", new ArrayList<Object>(warnings));
            m.put("dry_run", dryRun);
            return m;
        }
    }

    private final BackupStore store;
    private final java.util.function.Predicate<String> selects;
    private final List<String> patternList;
    private final Set<Integer> selected;
    private final String note;
    private final boolean compact;
    /** Told how far the edit has got (the command line's progress meter). */
    public EditProgress progress = EditProgress.NONE;

    /**
     * @param selected the snapshots to remove the paths from
     * @param compact  rebuild the database afterwards if the disk has room (EditFinish)
     */
    public StoreEditor(BackupStore store, List<String> patterns, Set<Integer> selected, String note, boolean compact) {
        this(store, ScanPolicy.compilePatterns(patterns)::excludes, patterns, selected, note, compact);
    }

    /** Removes the paths selects accepts (keys as in the manifests); SectionMover's, whose edit notes it changes. */
    StoreEditor(BackupStore store, java.util.function.Predicate<String> selects, List<String> patterns, Set<Integer> selected, String note,
                boolean compact) {
        this.store = store;
        this.patternList = patterns;
        this.selects = selects;
        this.selected = new TreeSet<>(selected);
        this.note = note == null || note.trim().isEmpty() ? null : note.trim();
        this.compact = compact;
    }

    /** The edit note's action ("removed", with "paths_removed"), and what else the note says. */
    String action = "removed";
    final Map<String, Object> noteDetails = new LinkedHashMap<>();

    /** Removes the paths from the chosen snapshots, in the store and in its private section (same numbers). */
    public Result remove(boolean dryRun) throws IOException {
        try (Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: remove once it is done");
            }
            return removeAll(dryRun);
        }
    }

    /**
     * remove, with the store's write lock held: in both sections; refused while snapshots are
     * missing (EditGuard). Not a dry run, another edit cut short is finished first (this same one is finished by this run), and this one is
     * recorded until it is done (UnfinishedEdit).
     */
    Result removeAll(boolean dryRun) throws IOException {
        EditGuard.refuse(store, "remove");
        boolean recorded = !dryRun && UnfinishedEdit.recorded(store);
        String finished = null;
        if (recorded) {
            Map<String, Object> edit = UnfinishedEdit.of(UnfinishedEdit.REMOVE, selected, compact);
            edit.put("paths", new ArrayList<Object>(patternList));
            if (note != null) {
                edit.put("note", note);
            }
            Map<String, Object> pending = UnfinishedEdit.read(store.root);
            if (pending != null && !UnfinishedEdit.same(pending, edit)) {
                finished = UnfinishedEdit.finishLocked(store);
                selected.retainAll(store.manifestFiles().keySet());
            }
            UnfinishedEdit.begin(store, edit);
        }
        Result result = removeLocked(dryRun);
        if (finished != null) {
            result.warnings.add(0, finished);
        }
        Path privateStore = io.github.dcc5480.dragonbackup.core.store.PrivateData.store(store.root);
        if (java.nio.file.Files.isDirectory(privateStore)) {
            try (BackupStore priv = io.github.dcc5480.dragonbackup.core.store.PrivateData.open(store)) {
                Result r = new StoreEditor(priv, patternList, selected, note, compact).remove(dryRun);
                for (Map.Entry<Integer, List<String>> e : r.removed.entrySet()) {
                    result.removed.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
                }
                result.collected.add(r.collected);
                result.payloadsWritten += r.payloadsWritten;
                result.sizeBefore += r.sizeBefore;
                result.sizeAfter += r.sizeAfter;
                for (String w : r.warnings) {
                    result.warnings.add("private section: " + w);
                }
            }
        }
        if (recorded) {
            UnfinishedEdit.end(store);
        }
        return result;
    }

    /** remove, in this store only, with its write lock already held. */
    Result removeLocked(boolean dryRun) throws IOException {
        Result result = new Result();
        result.dryRun = dryRun;
        result.sizeBefore = EditFinish.storeSize(store);
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        int lastSnapshot = manifests.isEmpty() ? -1 : manifests.lastKey();
        Collector collector = new Collector(store, lastSnapshot, selects);
        collector.progress = progress;
        // A region file Minecraft moved keeps its chunks under its old path (Manifests.ROWS_KEY):
        // removing it may delete versions there too, but only where every entry stored under
        // that path is named. Newest first, so a moved path is seen before its old path's entries.
        Set<String> movedRows = new java.util.HashSet<>();
        Set<String> unnamedRows = new java.util.HashSet<>();
        java.util.function.Predicate<String> regionScope = rows -> selects.test(rows) || movedRows.contains(rows);
        collector.regionScope = regionScope;
        for (int v : manifests.descendingKeySet()) {
            Map<String, Object> m = Manifests.load(store, v);
            Map<String, Object> regions = new LinkedHashMap<>(PayloadEdits.section(m, "regions"));
            Map<String, Object> files = new LinkedHashMap<>(PayloadEdits.section(m, "other_files"));
            for (Map.Entry<String, Object> e : regions.entrySet()) {
                String rows = Manifests.rowsRegion(e.getKey(), e.getValue());
                if (!rows.equals(e.getKey()) && selects.test(e.getKey()) && !unnamedRows.contains(rows)) {
                    movedRows.add(rows);
                }
            }
            for (Map.Entry<String, Object> e : regions.entrySet()) {
                String rows = Manifests.rowsRegion(e.getKey(), e.getValue());
                if (!regionScope.test(rows)) {
                    unnamedRows.add(rows);
                }
            }
            if (selected.contains(v)) {
                Set<String> removed = new TreeSet<>();
                for (String key : files.keySet()) {
                    if (selects.test(key)) {
                        removed.add(key);
                    }
                }
                for (String key : regions.keySet()) {
                    if (selects.test(key)) {
                        removed.add(key);
                    }
                }
                regions.keySet().removeAll(removed);
                files.keySet().removeAll(removed);
                if (!removed.isEmpty()) {
                    result.removed.put(v, new ArrayList<>(removed));
                }
            }
            collector.name(regions, files, selects, regionScope);
        }
        if (dryRun) {
            result.collected = collector.plan();
            result.sizeAfter = result.sizeBefore;
            return result;
        }
        store.secureDelete();
        if (!result.removed.isEmpty()) {
            Map<Integer, List<String>> removed = result.removed;
            result.payloadsWritten = PayloadEdits.rewrite(store, manifests, removed.keySet(), (v, regions, files) -> {
                for (String key : removed.get(v)) {
                    regions.remove(key);
                    files.remove(key);
                }
            }, v -> {
                Map<String, Object> edit = PayloadEdits.note(action, note);
                edit.put("paths_" + action, (long) removed.get(v).size());
                edit.putAll(noteDetails);
                return edit;
            }, null);
        }
        result.collected = collector.run();
        EditFinish.finish(store, compact, result.warnings, progress);
        result.sizeAfter = EditFinish.storeSize(store);
        return result;
    }
}
