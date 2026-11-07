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

/**
 * Deletes whole snapshots (the delete command), and every stored version only they named.
 *
 * <p>The snapshots' manifests (and their private files) go first; then the snapshots whose
 * payload is, or is based on, a deleted one's get payloads of their own (PayloadEdits), and
 * the deleted ones' payloads go; then the Collector deletes what no remaining snapshot
 * names, leaving placeholders where kept versions are built on deleted ones; then the store
 * is compacted. Interrupted, the store stays consistent, and deleting again finishes the job
 * (the snapshots are then already gone; their data goes with any later delete or remove).
 * Snapshot numbers are not used again: deleting the latest snapshot leaves the next backup
 * a number above it.
 *
 * <p>An environment snapshot that a remaining world snapshot links to is not deleted unless
 * forced: that world snapshot would restore without its game folder.
 *
 * <p>The private store's snapshots that no remaining snapshot names (the deleted ones'
 * private parts, and any left by a backup that failed after taking its private part) are
 * deleted the same way, in the private store.
 */
public final class SnapshotDeleter {
    public static final class Result {
        public final List<Integer> deleted = new ArrayList<>();
        public Collector.Stats collected = new Collector.Stats();
        public long payloadsWritten;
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
            m.put("store_size_before", sizeBefore);
            m.put("store_size_after", sizeAfter);
            m.put("warnings", new ArrayList<Object>(warnings));
            m.put("dry_run", dryRun);
            return m;
        }
    }

    private final BackupStore store;
    private final Set<Integer> chosen;
    private final boolean force;
    private final boolean compact;
    /** Told how far the edit has got (the command line's progress meter). */
    public EditProgress progress = EditProgress.NONE;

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

    private Result deleteLocked(boolean dryRun) throws IOException {
        Result result = new Result();
        result.dryRun = dryRun;
        result.sizeBefore = EditFinish.storeSize(store);
        TreeMap<Integer, Path> manifests = store.manifestFiles();
        int lastSnapshot = manifests.isEmpty() ? -1 : manifests.lastKey();
        TreeMap<Integer, Path> remaining = new TreeMap<>(manifests);
        Set<String> dropFiles = new HashSet<>();
        for (int v : chosen) {
            if (!manifests.containsKey(v)) {
                throw new IOException("No snapshot " + v);
            }
            Map<String, Object> main = Manifests.loadMain(store, v);
            checkLinks(v, main);
            for (String k : new String[]{"payload_file", "payload_delta_of", "regions_file"}) {
                if (main.get(k) instanceof String) {
                    dropFiles.add((String) main.get(k));
                }
            }
            remaining.remove(v);
            result.deleted.add(v);
        }
        Collector collector = new Collector(store, lastSnapshot, EditFinish.legacyKeys(store, manifests), key -> true);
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
            deletePrivatePart(privateNamed, true, result);
            result.sizeAfter = result.sizeBefore;
            return result;
        }
        store.secureDelete();
        for (int v : chosen) {
            Files.deleteIfExists(PrivateData.snapshotFile(store.root, manifests.get(v)));
            Files.delete(manifests.get(v));
        }
        // Gone for good before their data is: a power cut must not leave a listed snapshot without it.
        FileOps.force(store.snapshotsDir);
        if (remaining.isEmpty() || chosen.contains(lastSnapshot)) {
            store.reserveVersionsBelow(lastSnapshot + 1);
            store.flush();
        }
        result.payloadsWritten = PayloadEdits.rewrite(store, remaining, new HashSet<>(), (v, regions, files) -> {
        }, v -> null, dropFiles);
        result.collected = collector.run();
        EditFinish.finish(store, compact, result.warnings, progress);
        result.sizeAfter = EditFinish.storeSize(store);
        deletePrivatePart(privateNamed, false, result);
        return result;
    }

    /** Deletes the private store's snapshots not in named, adding its counts and sizes to result's. */
    private void deletePrivatePart(Set<Integer> named, boolean dryRun, Result result) throws IOException {
        Path path = PrivateData.store(store.root);
        if (!Files.isDirectory(path)) {
            return;
        }
        try (BackupStore priv = PrivateData.open(store)) {
            Set<Integer> unnamed = new java.util.TreeSet<>(priv.manifestFiles().keySet());
            unnamed.removeAll(named);
            if (unnamed.isEmpty()) {
                return;
            }
            Result r = new SnapshotDeleter(priv, unnamed, true, compact).delete(dryRun);
            result.collected.add(r.collected);
            result.payloadsWritten += r.payloadsWritten;
            result.sizeBefore += r.sizeBefore;
            result.sizeAfter += r.sizeAfter;
            for (String w : r.warnings) {
                result.warnings.add("private part: " + w);
            }
        }
    }

    /**
     * Refuses (unless forced) to delete an environment snapshot that a remaining world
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
                throw new IOException("Environment snapshot " + version + " belongs to world snapshot " + wv + " in " + worldRoot
                        + ", which would then restore without its game folder; delete that one too, or add --force");
            }
        }
    }
}
