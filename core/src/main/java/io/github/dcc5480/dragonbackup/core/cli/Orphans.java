package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.util.FileOps;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The orphaned-data manifest ({@code <backup root>/orphaned-data.json}): temp copies and
 * snapshot temp files left behind by interrupted backups, and the folders a restore
 * replaced (kept for a while in case something went wrong), queued for deletion at the
 * next backup start.
 */
final class Orphans {
    static final String MANIFEST_FILENAME = "orphaned-data.json";
    static final String TEMPCOPY = "tempcopy";
    static final String SNAPSHOT_TEMP = "snapshot-temp-file";
    /** The world or game folder (or region files) as they were before a restore, written by the mods. */
    static final String PRE_RESTORE = "pre-restore";
    /** A store's old copy after the mods moved it to another drive (backupStore changed). */
    static final String MOVED_STORE = "moved-store";
    static final String STATUS_ORPHANED = "orphaned";
    static final String STATUS_QUEUED = "queued";

    private Orphans() {
    }

    static String now() {
        return ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    /** The shared backup root: the store's parent (or the parent of _environments). */
    static Path sharedBackupRoot(Path storePath) {
        Path resolved = storePath.toAbsolutePath().normalize();
        Path parent = resolved.getParent();
        if (parent != null && parent.getFileName() != null && parent.getFileName().toString().equals("_environments")
                && parent.getParent() != null) {
            return parent.getParent();
        }
        return parent;
    }

    static Path manifestPath(Path tempCopyRoot, Path storePath) {
        if (storePath != null) {
            return sharedBackupRoot(storePath).resolve(MANIFEST_FILENAME);
        }
        if (tempCopyRoot == null) {
            return null;
        }
        return tempCopyRoot.getParent().resolve(MANIFEST_FILENAME);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> load(Path path) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", 1L);
        List<Object> entries = new ArrayList<>();
        if (Files.exists(path)) {
            Map<String, Object> data = FileOps.readJsonObject(path);
            out.put("updated_at", data.containsKey("updated_at") ? data.get("updated_at") : now());
            Object raw = data.get("entries");
            if (raw instanceof List) {
                for (Object e : (List<Object>) raw) {
                    if (e instanceof Map) {
                        entries.add(e);
                    }
                }
            }
        } else {
            out.put("updated_at", now());
        }
        out.put("entries", entries);
        return out;
    }

    static void save(Path path, Map<String, Object> manifest) throws IOException {
        manifest.put("updated_at", now());
        FileOps.writeJsonAtomic(path, manifest);
    }

    private static Path resolve(String p) {
        try {
            return Paths.get(p).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean samePath(Object a, Object b) {
        if (!(a instanceof String) || !(b instanceof String)) {
            return a == null ? b == null : a.equals(b);
        }
        Path pa = resolve((String) a);
        Path pb = resolve((String) b);
        return pa != null && pa.equals(pb);
    }

    @SuppressWarnings("unchecked")
    static void upsert(Path manifestPath, Map<String, Object> entry) throws IOException {
        Map<String, Object> manifest = load(manifestPath);
        List<Object> entries = (List<Object>) manifest.get("entries");
        entry = new LinkedHashMap<>(entry);
        Object entryPath = entry.get("path");
        if (!entry.containsKey("size_bytes") && entryPath instanceof String) {
            Path normalized = resolve((String) entryPath);
            entry.put("path", normalized.toString());
            entry.put("size_bytes", FileOps.treeSize(normalized));
            entryPath = entry.get("path");
        }
        entry.put("last_seen_at", now());
        int existing = -1;
        for (int i = 0; i < entries.size(); i++) {
            Map<String, Object> e = (Map<String, Object>) entries.get(i);
            if (!java.util.Objects.equals(e.get("category"), entry.get("category"))) {
                continue;
            }
            if (samePath(e.get("path"), entryPath)) {
                existing = i;
                break;
            }
        }
        if (existing >= 0) {
            Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) entries.get(existing));
            if (!entry.containsKey("first_seen_at") && merged.get("first_seen_at") != null) {
                entry.put("first_seen_at", merged.get("first_seen_at"));
            }
            merged.putAll(entry);
            entries.set(existing, merged);
        } else {
            entry.putIfAbsent("first_seen_at", entry.get("last_seen_at"));
            entries.add(entry);
        }
        save(manifestPath, manifest);
    }

    @SuppressWarnings("unchecked")
    static void remove(Path manifestPath, String category, Path artifact) throws IOException {
        if (manifestPath == null || !Files.exists(manifestPath)) {
            return;
        }
        Map<String, Object> manifest = load(manifestPath);
        List<Object> kept = new ArrayList<>();
        Path target = artifact.toAbsolutePath().normalize();
        for (Object o : (List<Object>) manifest.get("entries")) {
            Map<String, Object> e = (Map<String, Object>) o;
            if (category.equals(e.get("category")) && e.get("path") instanceof String && target.equals(resolve((String) e.get("path")))) {
                continue;
            }
            kept.add(e);
        }
        manifest.put("entries", kept);
        save(manifestPath, manifest);
    }

    static void updateTempCopy(Path manifestPath, Path tempCopyRoot, String status, String reason, String worldName, Path storePath,
                               Path environmentStorePath, Integer snapshotVersion, Integer environmentSnapshotVersion,
                               Path tempEnvironmentCopyPath) throws IOException {
        if (manifestPath == null || tempCopyRoot == null) {
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("category", TEMPCOPY);
        entry.put("path", tempCopyRoot.toAbsolutePath().normalize().toString());
        entry.put("status", status);
        if (reason != null) {
            entry.put("reason", reason);
        }
        if (worldName != null) {
            entry.put("world_name", worldName);
        }
        if (storePath != null) {
            entry.put("store_path", storePath.toAbsolutePath().normalize().toString());
        }
        if (environmentStorePath != null) {
            entry.put("environment_store_path", environmentStorePath.toAbsolutePath().normalize().toString());
        }
        if (snapshotVersion != null) {
            entry.put("snapshot_version", (long) snapshotVersion);
        }
        if (environmentSnapshotVersion != null) {
            entry.put("environment_snapshot_version", (long) environmentSnapshotVersion);
        }
        if (tempEnvironmentCopyPath != null) {
            entry.put("temp_environment_copy_path", tempEnvironmentCopyPath.toAbsolutePath().normalize().toString());
        }
        upsert(manifestPath, entry);
    }

    @SuppressWarnings("unchecked")
    static void sweep(Path manifestPath, Path tempBaseDir, List<Path> storePaths, Set<Path> activeTempRoots) throws IOException {
        if (manifestPath == null) {
            return;
        }
        Set<Path> active = new HashSet<>();
        for (Path p : activeTempRoots) {
            active.add(p.toAbsolutePath().normalize());
        }
        Map<String, Object> manifest = load(manifestPath);
        Set<Path> queuedTempCopies = new HashSet<>();
        Set<Path> trackedSnapshotTemps = new HashSet<>();
        for (Object o : (List<Object>) manifest.get("entries")) {
            Map<String, Object> e = (Map<String, Object>) o;
            if (!(e.get("path") instanceof String)) {
                continue;
            }
            Path p = resolve((String) e.get("path"));
            if (TEMPCOPY.equals(e.get("category")) && STATUS_QUEUED.equals(e.get("status"))) {
                queuedTempCopies.add(p);
            }
            if (SNAPSHOT_TEMP.equals(e.get("category"))) {
                trackedSnapshotTemps.add(p);
            }
        }
        if (tempBaseDir != null && Files.isDirectory(tempBaseDir)) {
            for (Path child : FileOps.children(tempBaseDir)) {
                if (!Files.isDirectory(child) || !child.getFileName().toString().startsWith("dragonbackup_")) {
                    continue;
                }
                Path resolved = child.toAbsolutePath().normalize();
                if (active.contains(resolved) || queuedTempCopies.contains(resolved)) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("category", TEMPCOPY);
                entry.put("path", child.toString());
                entry.put("status", STATUS_ORPHANED);
                entry.put("reason", "Detected at backup start");
                upsert(manifestPath, entry);
            }
        }
        for (Path store : storePaths) {
            Path snapshots = store.resolve("snapshots");
            if (!Files.isDirectory(snapshots)) {
                continue;
            }
            List<Path> temps = new ArrayList<>();
            Files.walkFileTree(snapshots, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (file.getFileName().toString().endsWith(".tmp")) {
                        temps.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            for (Path temp : temps) {
                if (trackedSnapshotTemps.contains(temp.toAbsolutePath().normalize())) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("category", SNAPSHOT_TEMP);
                entry.put("path", temp.toString());
                entry.put("status", STATUS_ORPHANED);
                entry.put("reason", "Detected at backup start");
                entry.put("store_path", store.toString());
                upsert(manifestPath, entry);
            }
        }
        manifest = load(manifestPath);
        List<Object> kept = new ArrayList<>();
        for (Object o : (List<Object>) manifest.get("entries")) {
            Object p = ((Map<String, Object>) o).get("path");
            if (p != null && Files.exists(Paths.get(String.valueOf(p)))) {
                kept.add(o);
            }
        }
        manifest.put("entries", kept);
        save(manifestPath, manifest);
    }

    private static boolean hasEnvironment(Map<String, Object> entry, Path root) {
        Object env = entry.get("temp_environment_copy_path");
        if (env instanceof String && !((String) env).isEmpty()) {
            return true;
        }
        return root != null && Files.exists(root.resolve("__environment__"));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> advanceQueue(Path tempBaseDir, Path manifestPath) throws IOException {
        tempBaseDir = tempBaseDir.toAbsolutePath().normalize();
        if (manifestPath == null) {
            manifestPath = tempBaseDir.resolve(MANIFEST_FILENAME);
        }
        sweep(manifestPath, tempBaseDir, new ArrayList<>(), new HashSet<>());
        Map<String, Object> manifest = load(manifestPath);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("deleted_world", 0L);
        summary.put("deleted_environment", 0L);
        summary.put("queued_world", 0L);
        summary.put("queued_environment", 0L);
        summary.put("deleted_pre_restore", 0L);
        summary.put("queued_pre_restore", 0L);
        summary.put("deleted_moved_store", 0L);
        summary.put("queued_moved_store", 0L);
        Map<String, List<Object>> queuedKept = new LinkedHashMap<>();
        queuedKept.put("pre_restore", new ArrayList<>());
        queuedKept.put("moved_store", new ArrayList<>());
        List<Object> retained = new ArrayList<>();
        for (Object o : (List<Object>) manifest.get("entries")) {
            Map<String, Object> e = (Map<String, Object>) o;
            // What is kept a while for the user (what a restore replaced, a moved store's old
            // copy), counted under its own key; temp copies by world and environment.
            String kept = PRE_RESTORE.equals(e.get("category")) ? "pre_restore"
                    : MOVED_STORE.equals(e.get("category")) ? "moved_store" : null;
            if (!TEMPCOPY.equals(e.get("category")) && kept == null) {
                retained.add(e);
                continue;
            }
            if (refused(e, manifestPath)) {
                continue;
            }
            Path root = Paths.get(String.valueOf(e.getOrDefault("path", "")));
            if (STATUS_QUEUED.equals(e.get("status"))) {
                if (Files.exists(root)) {
                    try {
                        FileOps.deleteWithRetries(root);
                    } catch (IOException failed) {
                        // Files another account owns, or a program holds: it stays queued, and holds up nothing.
                        Log.warning("Could not delete " + root + " (tried again before the next backup): " + failed.getMessage());
                        retained.add(e);
                        continue;
                    }
                    if (kept != null) {
                        summary.put("deleted_" + kept, (Long) summary.get("deleted_" + kept) + 1);
                    } else {
                        bump(summary, "deleted", e, root);
                    }
                }
                continue;
            }
            if (Files.exists(root)) {
                Map<String, Object> updated = new LinkedHashMap<>(e);
                updated.put("status", STATUS_QUEUED);
                updated.put("reason", "Queued for deletion at next backup start");
                retained.add(updated);
                if (kept != null) {
                    summary.put("queued_" + kept, (Long) summary.get("queued_" + kept) + 1);
                    queuedKept.get(kept).add(root.toString());
                } else {
                    bump(summary, "queued", updated, root);
                }
            }
        }
        for (Map.Entry<String, List<Object>> q : queuedKept.entrySet()) {
            summary.put("queued_" + q.getKey() + "_paths", q.getValue());
        }
        manifest.put("entries", retained);
        save(manifestPath, manifest);
        return summary;
    }

    /**
     * Why an entry's path must not be deleted, or null. The manifest is a file in the backup
     * folder, which a downloaded pack or a copied folder could bring along, so only what
     * Dragon Backup makes is deleted, recognised by name: temp copies and what restores
     * replaced ("dragonbackup_..." folders, "...__dragonbackup_old_..." for a game
     * folder, and what is inside them), a store's ".tmp" files in its snapshots/ folder, and
     * a moved store's old folder only while it holds nothing but stores. Never a drive's
     * root, the home folder, or a folder holding the current folder.
     */
    static String refusal(Map<String, Object> entry) {
        Object raw = entry.get("path");
        if (!(raw instanceof String) || ((String) raw).isEmpty()) {
            return "no path";
        }
        Path p;
        try {
            p = Paths.get((String) raw).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return "not a path";
        }
        if (p.getParent() == null || p.getFileName() == null) {
            return "a drive's root";
        }
        Path cwd = Paths.get("").toAbsolutePath().normalize();
        String home = System.getProperty("user.home");
        if (cwd.startsWith(p) || (home != null && !home.isEmpty() && Paths.get(home).toAbsolutePath().normalize().startsWith(p))) {
            return "it holds the game folder or the home folder";
        }
        Object category = entry.get("category");
        if (TEMPCOPY.equals(category) || PRE_RESTORE.equals(category)) {
            for (Path q = p; q != null && q.getFileName() != null; q = q.getParent()) {
                String name = q.getFileName().toString();
                if (name.startsWith("dragonbackup_") || (PRE_RESTORE.equals(category) && name.contains("__dragonbackup_old_"))) {
                    return null;
                }
            }
            return "not a folder Dragon Backup made (by its name)";
        }
        if (SNAPSHOT_TEMP.equals(category)) {
            boolean inSnapshots = false;
            for (Path q = p.getParent(); q != null && q.getFileName() != null; q = q.getParent()) {
                inSnapshots |= q.getFileName().toString().equals("snapshots");
            }
            return p.getFileName().toString().endsWith(".tmp") && inSnapshots ? null : "not a temp file in a store's snapshots folder";
        }
        if (MOVED_STORE.equals(category)) {
            return holdsOnlyStores(p) ? null : "it holds more than backups";
        }
        return "an unknown kind of entry";
    }

    /** Whether a folder holds only what a backup folder does (stores, _environments, its own files), and some. */
    static boolean holdsOnlyStores(Path dir) {
        if (!Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return !Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS);  // gone: nothing to delete
        }
        boolean any = false;
        for (Path child : FileOps.children(dir)) {
            String name = child.getFileName().toString();
            if (name.equals("_environments") || name.equals(".temp-copies")) {
                any = true;
            } else if (Files.isDirectory(child, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(child.resolve("store.db"))) {
                any = true;
            } else if (!(name.startsWith(MANIFEST_FILENAME) || name.equals("dragonbackup-game-folder.txt") || name.equals(".DS_Store")
                    || name.equals("Thumbs.db") || name.equals("desktop.ini"))) {
                return false;
            }
        }
        return any;
    }

    private static boolean refused(Map<String, Object> entry, Path manifestPath) {
        String why = refusal(entry);
        if (why != null) {
            Log.warning("Not deleting " + entry.get("path") + ", listed in " + manifestPath + ": " + why + "; dropped from the list");
        }
        return why != null;
    }

    private static void bump(Map<String, Object> summary, String prefix, Map<String, Object> entry, Path root) {
        summary.put(prefix + "_world", (Long) summary.get(prefix + "_world") + 1);
        if (hasEnvironment(entry, root)) {
            summary.put(prefix + "_environment", (Long) summary.get(prefix + "_environment") + 1);
        }
    }

    /** Deletes tracked artifacts of the given categories: [removed, failed, reclaimed bytes]. */
    @SuppressWarnings("unchecked")
    static long[] prune(Path manifestPath, Set<String> categories) throws IOException {
        Map<String, Object> manifest = load(manifestPath);
        List<Object> kept = new ArrayList<>();
        long removed = 0;
        long failed = 0;
        long reclaimed = 0;
        for (Object o : (List<Object>) manifest.get("entries")) {
            Map<String, Object> e = (Map<String, Object>) o;
            Path artifact = Paths.get(String.valueOf(e.getOrDefault("path", "")));
            if (!categories.contains(e.get("category"))) {
                kept.add(e);
                continue;
            }
            if (refused(e, manifestPath)) {
                continue;
            }
            long size = e.get("size_bytes") instanceof Long ? (Long) e.get("size_bytes") : FileOps.treeSize(artifact);
            if (!Files.exists(artifact)) {
                removed++;
                reclaimed += size;
                continue;
            }
            try {
                FileOps.deleteWithRetries(artifact);
                removed++;
                reclaimed += size;
            } catch (IOException ex) {
                failed++;
                kept.add(e);
            }
        }
        manifest.put("entries", kept);
        save(manifestPath, manifest);
        return new long[]{removed, failed, reclaimed};
    }
}
