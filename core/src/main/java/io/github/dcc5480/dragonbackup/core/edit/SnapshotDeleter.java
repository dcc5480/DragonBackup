package io.github.dcc5480.dragonbackup.core.edit;

import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.PrivateData;
import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Deletes whole snapshots (the delete command), and every stored version only they named.
 *
 * <p>The snapshots' manifests (and their private files) go first; then the snapshots whose
 * payload is, or is based on, a deleted one's get payloads of their own (PayloadEdits), and
 * the deleted ones' payloads go; then the Collector deletes what no remaining snapshot
 * names, leaving placeholders where kept versions are built on deleted ones; then the store
 * is compacted. Interrupted, the store stays consistent, and deleting again finishes the job:
 * with the snapshots already gone, chosen is empty, and the run erases what no snapshot
 * names (the command line takes numbers below the next snapshot's that are gone as such).
 * The delete is recorded until it is done (UnfinishedEdit), so the next backup or edit
 * finishes it even if nobody runs it again. Each run also deletes the payload files no
 * manifest names (an interrupted run's, or a failed backup's). Snapshot numbers are not used again: deleting the latest snapshot
 * leaves the next backup a number above it, recorded before any manifest goes.
 *
 * <p>A game folder snapshot that a remaining world snapshot links to is not deleted unless
 * forced: that world snapshot would restore without its game folder.
 *
 * <p>The private store's snapshots that no remaining snapshot names (the deleted ones'
 * private sections, and any left by a backup that failed after taking its private section) are
 * deleted the same way, in the private store.
 */
public final class SnapshotDeleter {
    public static final class Result {
        public final List<Integer> deleted = new ArrayList<>();
        public Collector.Stats collected = new Collector.Stats();
        public long payloadsWritten;
        /** Payload files no manifest named, deleted. */
        public long payloadsDropped;
        public long sizeBefore;
        public long sizeAfter;
        public boolean dryRun;
        public final List<String> warnings = new ArrayList<>();

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            List<Object> list = new ArrayList<>();
            for (int v : deleted) {
                list.add((long) v);
            }
            m.put("deleted", list);
            EditFinish.put(m, collected);
            m.put("payloads_written", payloadsWritten);
            m.put("payloads_dropped", payloadsDropped);
            m.put("store_size_before", sizeBefore);
            m.put("store_size_after", sizeAfter);
            m.put("warnings", new ArrayList<Object>(warnings));
            m.put("dry_run", dryRun);
            return m;
        }
    }

    private final BackupStore store;
    /** The snapshots to delete; deleteLocked adds those of a delete cut short. */
    private Set<Integer> chosen;
    private final boolean force;
    private final boolean compact;
    /** Told how far the edit has got (the command line's progress meter). */
    public EditProgress progress = EditProgress.NONE;
    /**
     * Snapshots the store holds whose manifests are missing (BackupStore.missingSnapshots)
     * that this delete gives up, as asked by number: what only they name goes too. While
     * others are missing, a delete refuses to begin (EditGuard).
     */
    private Set<Integer> forget = new TreeSet<>();

    /** Gives up these missing snapshots too (see forget); returns this. */
    public SnapshotDeleter forget(Set<Integer> versions) {
        forget = new TreeSet<>(versions);
        return this;
    }

    public SnapshotDeleter(BackupStore store, Set<Integer> chosen, boolean force, boolean compact) {
        this.store = store;
        this.chosen = chosen;
        this.force = force;
        this.compact = compact;
    }

    public Result delete(boolean dryRun) throws IOException {
        try (Closeable lock = store.writeLock(false)) {
            if (lock == null) {
                throw new IOException("A backup is writing to the store: delete once it is done");
            }
            return deleteLocked(dryRun);
        }
    }

    /**
     * delete, with the store's write lock held. Not a dry run, a delete cut short is finished
     * too: within this one if it is a delete as forced as this one (its snapshots that are
     * still there join chosen), else first; and this one is recorded until it is done
     * (UnfinishedEdit).
     */
    Result deleteLocked(boolean dryRun) throws IOException {
        Result result = new Result();
        result.dryRun = dryRun;
        boolean recorded = !dryRun && UnfinishedEdit.recorded(store);
        Set<Integer> record = new TreeSet<>(chosen);
        if (recorded) {
            Map<String, Object> pending = UnfinishedEdit.read(store.root);
            if (pending != null && UnfinishedEdit.DELETE.equals(pending.get("command")) && UnfinishedEdit.flag(pending, "force") == force) {
                Set<Integer> was = UnfinishedEdit.snapshots(pending);
                record.addAll(was);
                chosen = new TreeSet<>(chosen);
                Set<Integer> missing = store.missingSnapshots();
                for (int v : was) {
                    if (store.manifestPath(v) != null) {
                        chosen.add(v);
                    } else if (missing.contains(v)) {
                        forget.add(v);  // given up, cut short before it was let go
                    }
                }
            } else if (pending != null) {
                result.warnings.add(UnfinishedEdit.finishLocked(store));
                chosen = new TreeSet<>(chosen);
                chosen.removeIf(v -> store.manifestPath(v) == null);  // the edit just finished deleted them
            }
        }
        record.addAll(forget);
        Set<Integer> letGo = new TreeSet<>(chosen);
        letGo.addAll(forget);
        EditGuard.refuse(store, letGo, "delete");
        result.sizeBefore = EditFinish.storeSize(store);
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        int lastSnapshot = manifests.isEmpty() ? -1 : manifests.lastKey();
        TreeMap<Integer, Path> remaining = new TreeMap<>(manifests);
        Set<String> dropFiles = new HashSet<>();
        for (int v : chosen) {
            if (!manifests.containsKey(v)) {
                throw new IOException("No snapshot " + v);
            }
            Map<String, Object> main;
            try {
                main = Manifests.loadMain(store, v);
            } catch (IOException e) {
                // Damaged: what it names is found by its number, and nothing else depends on it.
                main = new LinkedHashMap<>();
                main.put("payload_file", store.snapshotsDir.relativize(store.payloadPath(manifests.get(v))).toString().replace('\\', '/'));
                result.warnings.add(e.getMessage() + ": deleted without checking whether a snapshot of another store is linked to it");
            }
            checkLinks(v, main);
            for (String k : new String[]{"payload_file", "payload_delta_of", "regions_file"}) {
                if (main.get(k) instanceof String) {
                    dropFiles.add((String) main.get(k));
                }
            }
            remaining.remove(v);
            result.deleted.add(v);
        }
        // Rows above the last number a snapshot took are a failed backup's, kept for the next to
        // take over; below it, finishing a delete cut short, they are the deleted snapshots'.
        Collector collector = new Collector(store, Math.max(lastSnapshot, store.nextVersion() - 1), key -> true);
        collector.progress = progress;
        for (int v : remaining.keySet()) {
            Map<String, Object> m = Manifests.load(store, v);
            collector.name(PayloadEdits.section(m, "regions"), PayloadEdits.section(m, "other_files"), key -> true);
        }
        Set<Integer> privateNamed = new HashSet<>();
        for (int v : remaining.keySet()) {
            Object meta = Manifests.loadMain(store, v).get("metadata");
            Object pv = meta instanceof Map ? ((Map<?, ?>) meta).get(io.github.dcc5480.dragonbackup.core.snapshot.SnapshotCreator.PRIVATE_SNAPSHOT_KEY)
                    : null;
            if (pv instanceof Number) {
                privateNamed.add(((Number) pv).intValue());
            }
        }
        if (dryRun) {
            result.collected = collector.plan();
            deletePrivateSection(privateNamed, true, result, letGo);
            result.sizeAfter = result.sizeBefore;
            return result;
        }
        if (recorded) {
            Map<String, Object> edit = UnfinishedEdit.of(UnfinishedEdit.DELETE, record, compact);
            edit.put("force", force);
            UnfinishedEdit.begin(store, edit);
        }
        store.secureDelete();
        // Before any manifest goes: cut short after the latest one went, the next backup
        // must not take its number, and deleting again must still know it was one.
        if (lastSnapshot >= 0 && (remaining.isEmpty() || chosen.contains(lastSnapshot))) {
            store.reserveVersionsBelow(lastSnapshot + 1);
            store.flush();
        }
        // No longer held: from here on a missing manifest of theirs is one this delete took. On the
        // disk for good first: after a power cut the store would else miss the snapshots.
        store.releaseSnapshots(letGo);
        store.durable();
        for (int v : chosen) {
            Files.deleteIfExists(PrivateData.snapshotFile(store.root, manifests.get(v)));
            Files.delete(manifests.get(v));
        }
        // Gone for good before their data is: a power cut must not leave a listed snapshot without it.
        FileOps.force(store.snapshotsDir);
        result.payloadsWritten = PayloadEdits.rewrite(store, remaining, new HashSet<>(), (v, regions, files) -> {
        }, v -> null, dropFiles);
        result.payloadsDropped = PayloadEdits.dropUnnamed(store);
        result.collected = collector.run();
        EditFinish.finish(store, compact, result.warnings, progress);
        result.sizeAfter = EditFinish.storeSize(store);
        deletePrivateSection(privateNamed, false, result, letGo);
        if (recorded) {
            UnfinishedEdit.end(store);
        }
        return result;
    }

    /** Deletes the private store's snapshots not in named, adding its counts and sizes to result's. */
    private void deletePrivateSection(Set<Integer> named, boolean dryRun, Result result, Set<Integer> letGo) throws IOException {
        Path path = PrivateData.store(store.root);
        if (!Files.isDirectory(path)) {
            return;
        }
        try (BackupStore priv = PrivateData.open(store)) {
            Set<Integer> unnamed = new java.util.TreeSet<>(priv.manifestFiles().keySet());
            unnamed.removeAll(named);
            Set<Integer> lost = priv.missingSnapshots();
            lost.retainAll(letGo);
            if (unnamed.isEmpty() && lost.isEmpty() && !chosen.isEmpty()) {
                return;  // finishing an interrupted delete (none chosen), the private section's leftovers go too
            }
            // The private sections of the snapshots let go, missing there too, are given up with them.
            Result r = new SnapshotDeleter(priv, unnamed, true, compact).forget(lost).delete(dryRun);
            result.collected.add(r.collected);
            result.payloadsWritten += r.payloadsWritten;
            result.sizeBefore += r.sizeBefore;
            result.sizeAfter += r.sizeAfter;
            for (String w : r.warnings) {
                result.warnings.add("private section: " + w);
            }
        }
    }

    /**
     * Refuses (unless forced) to delete a game folder snapshot that a remaining world
     * snapshot links to.
     */
    private void checkLinks(int version, Map<String, Object> main) throws IOException {
        if (force || !"environment".equals(main.get("snapshot_kind")) || !(main.get("metadata") instanceof Map)) {
            return;
        }
        Map<?, ?> meta = (Map<?, ?>) main.get("metadata");
        Object worldStore = meta.get("linked_world_store");
        Object worldVersion = meta.get("linked_world_snapshot_version");
        if (!(worldStore instanceof String) || !(worldVersion instanceof Number)) {
            return;
        }
        Path worldRoot = Paths.get((String) worldStore);
        if (!Files.isRegularFile(worldRoot.resolve(BackupStore.DB_FILENAME))) {
            return;
        }
        try (BackupStore world = BackupStore.openReadOnly(worldRoot)) {
            int wv = ((Number) worldVersion).intValue();
            if (world.manifestPath(wv) == null) {
                return;
            }
            Object linked = ((Map<?, ?>) Manifests.loadMain(world, wv).getOrDefault("metadata", new LinkedHashMap<>()))
                    .get("linked_environment_snapshot_version");
            if (linked instanceof Number && ((Number) linked).intValue() == version) {
                throw new IOException("Game folder snapshot " + version + " belongs to world snapshot " + wv + " in " + worldRoot
                        + ", which would then restore without its game folder; delete that one too, or add --force");
            }
        }
    }
}
