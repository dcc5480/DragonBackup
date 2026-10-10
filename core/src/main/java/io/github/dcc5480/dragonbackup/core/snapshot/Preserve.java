package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * After a restore, puts back from the old tree what the restore leaves as it is (port of
 * move_restore_preserved_paths): paths the restore rules match replace the restored ones
 * (or, missing from the old tree, are removed from the restored one), and paths backups
 * ignore (caches, logs, the backup store...) are merged in, unless a negated restore rule
 * ("!cache/") matches them.
 */
public final class Preserve {
    private Preserve() {
    }

    public static final String DEFAULT_RESTORE_POLICY_FILE = ".dragonbackupignore.restore";
    public static final String DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE = ".dragonbackupignore.environment.restore";
    public static final List<String> DEFAULT_RESTORE_PATTERNS = Collections.unmodifiableList(Arrays.asList(
            "!.temp-copies/", "!__pycache__/", "!.pytest_cache/", "![Cc]ache/", "dragonbackup-ops.json"));
    /** Also Dragon Backup's own settings (the Bukkit plugin keeps them in plugins/DragonBackup/). */
    public static final List<String> DEFAULT_ENVIRONMENT_RESTORE_PATTERNS;

    static {
        List<String> env = new ArrayList<>(DEFAULT_RESTORE_PATTERNS);
        env.add("/config/dragonbackup/");
        env.add("/plugins/DragonBackup/");
        DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = Collections.unmodifiableList(env);
    }

    public static ScanPolicy backupPolicy(Path root, String kind, Path policyFile, List<Path> excludePaths) {
        return ScanPolicy.build(root, kind.equals("world") ? ScanPolicy.DEFAULT_WORLD_PATTERNS : ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS,
                null, null, null, policyFile, excludePaths);
    }

    public static ScanPolicy restorePolicy(Path root, String kind, Path policyFile) {
        boolean world = kind.equals("world");
        Path defaultFile = root.resolve(world ? DEFAULT_RESTORE_POLICY_FILE : DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE);
        List<Path> files = new ArrayList<>();
        if (Files.exists(defaultFile)) {
            files.add(defaultFile);
        }
        if (policyFile != null) {
            files.add(policyFile);
        }
        return new ScanPolicy(world ? DEFAULT_RESTORE_PATTERNS : DEFAULT_ENVIRONMENT_RESTORE_PATTERNS, Collections.emptyList(), files,
                Collections.emptyList());
    }

    private static String rel(Path root, Path p, boolean dir) {
        String r = SourceScan.relative(root, p);
        return dir ? r + "/" : r;
    }

    public static Map<String, Object> movePreserved(Path source, Path dest, ScanPolicy backup, ScanPolicy restore) throws IOException {
        ScanPolicy.Compiled backupC = backup.compile(source);
        ScanPolicy.Compiled restoreC = restore.compile(source);
        List<Path> candidates = new ArrayList<>();
        Set<Path> replaced = new HashSet<>();
        Set<Path> selected = new HashSet<>();
        for (Path p : sortedTree(source)) {
            if (!Files.exists(p)) {
                continue;
            }
            Boolean decision = restoreC.decision(rel(source, p, Files.isDirectory(p)));
            boolean keep = decision != null ? decision : backupC.excludes(rel(source, p, Files.isDirectory(p)));
            if (!keep) {
                continue;
            }
            Path relative = source.relativize(p);
            if (underAny(relative, selected)) {
                continue;
            }
            candidates.add(p);
            selected.add(relative);
            if (Boolean.TRUE.equals(decision)) {
                replaced.add(p);
            }
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("paths_selected", (long) candidates.size());
        stats.put("paths_moved", 0L);
        stats.put("files_moved", 0L);
        stats.put("directories_moved", 0L);
        stats.put("bytes_moved", 0L);
        stats.put("conflicts_skipped", 0L);
        stats.put("paths_removed", 0L);
        Files.createDirectories(dest);
        // Kept paths the old tree did not have: the restore leaves them absent.
        ScanPolicy.Compiled destC = restore.compile(dest);
        Set<Path> removed = new java.util.TreeSet<>();
        for (Path p : sortedTree(dest)) {
            Path relative = dest.relativize(p);
            if (underAny(relative, removed)) {
                continue;
            }
            if (Boolean.TRUE.equals(destC.decision(rel(dest, p, Files.isDirectory(p))))
                    && !Files.exists(source.resolve(relative.toString()), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                removed.add(relative);
            }
        }
        for (Path relative : removed) {
            FileOps.deleteWithRetries(dest.resolve(relative.toString()));
            add(stats, "paths_removed", 1);
        }
        for (Path p : candidates) {
            mergeMove(source, p, dest, restoreC, stats, replaced.contains(p));
        }
        return stats;
    }

    private static List<Path> sortedTree(Path root) throws IOException {
        List<Path> all = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)) {
                    all.add(dir);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                all.add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        all.sort(SourceScan::compareParts);
        return all;
    }

    private static boolean underAny(Path relative, Set<Path> parents) {
        for (Path parent = relative.getParent(); parent != null; parent = parent.getParent()) {
            if (parents.contains(parent)) {
                return true;
            }
        }
        return false;
    }

    private static void add(Map<String, Object> stats, String key, long n) {
        stats.put(key, (Long) stats.get(key) + n);
    }

    /** Whether a negated restore rule matches something inside dir (so it is not moved whole). */
    private static boolean hasUnkeptDescendant(Path source, Path dir, ScanPolicy.Compiled restore) throws IOException {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        final boolean[] found = {false};
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                if (!d.equals(dir) && Boolean.FALSE.equals(restore.decision(rel(source, d, true)))) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) {
                if (Boolean.FALSE.equals(restore.decision(rel(source, f, false)))) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return found[0];
    }

    private static void mergeMove(Path sourceRoot, Path source, Path destRoot, ScanPolicy.Compiled restore, Map<String, Object> stats,
                                  boolean replace) throws IOException {
        if (!Files.exists(source)) {
            return;
        }
        Path relative = sourceRoot.relativize(source);
        Path dest = destRoot.resolve(relative.toString());
        if (Files.isDirectory(source) && hasUnkeptDescendant(sourceRoot, source, restore)) {
            mergeChildren(sourceRoot, source, destRoot, restore, stats, replace);
            return;
        }
        if (replace && Files.exists(dest, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            FileOps.deleteWithRetries(dest);
        }
        if (!Files.exists(dest)) {
            Files.createDirectories(dest.toAbsolutePath().getParent());
            long size = FileOps.treeSize(source);
            boolean dir = Files.isDirectory(source);
            FileOps.moveWithRetries(source, dest);
            add(stats, "paths_moved", 1);
            add(stats, dir ? "directories_moved" : "files_moved", 1);
            add(stats, "bytes_moved", size);
            return;
        }
        if (Files.isDirectory(source) && Files.isDirectory(dest)) {
            mergeChildren(sourceRoot, source, destRoot, restore, stats, false);
            return;
        }
        add(stats, "conflicts_skipped", 1);
    }

    private static void mergeChildren(Path sourceRoot, Path source, Path destRoot, ScanPolicy.Compiled restore, Map<String, Object> stats,
                                      boolean replace) throws IOException {
        for (Path child : FileOps.children(source)) {
            if (Boolean.FALSE.equals(restore.decision(rel(sourceRoot, child, Files.isDirectory(child))))) {
                continue;
            }
            mergeMove(sourceRoot, child, destRoot, restore, stats, replace);
        }
        try {
            Files.delete(source);
        } catch (IOException ignored) {
            // left behind when not empty
        }
    }
}
