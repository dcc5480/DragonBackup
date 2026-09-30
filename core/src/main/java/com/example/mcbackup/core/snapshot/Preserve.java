package com.example.mcbackup.core.snapshot;

import com.example.mcbackup.core.util.FileOps;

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
 * After a restore, moves paths that backups ignore (caches, logs, the backup store...)
 * from the old tree into the restored one, so a restore does not delete them (port of
 * move_restore_preserved_paths). Paths matched by the restore policy are not preserved.
 */
public final class Preserve {
    private Preserve() {
    }

    public static final String DEFAULT_RESTORE_POLICY_FILE = ".mcbackupignore.restore";
    public static final String DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE = ".mcbackupignore.environment.restore";
    public static final List<String> DEFAULT_RESTORE_PATTERNS = Collections.unmodifiableList(Arrays.asList(
            ".temp-copies/", "__pycache__/", ".pytest_cache/", "[Cc]ache/"));

    public static ScanPolicy backupPolicy(Path root, String kind, Path policyFile, List<Path> excludePaths) {
        return ScanPolicy.build(root, kind.equals("world") ? ScanPolicy.DEFAULT_WORLD_PATTERNS : ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS,
                null, null, null, policyFile, excludePaths);
    }

    public static ScanPolicy restorePolicy(Path root, String kind, Path policyFile) {
        Path defaultFile = root.resolve(kind.equals("world") ? DEFAULT_RESTORE_POLICY_FILE : DEFAULT_ENVIRONMENT_RESTORE_POLICY_FILE);
        List<Path> files = new ArrayList<>();
        if (Files.exists(defaultFile)) {
            files.add(defaultFile);
        }
        if (policyFile != null) {
            files.add(policyFile);
        }
        return new ScanPolicy(DEFAULT_RESTORE_PATTERNS, Collections.emptyList(), files, Collections.emptyList());
    }

    private static String rel(Path root, Path p, boolean dir) {
        String r = SourceScan.relative(root, p);
        return dir ? r + "/" : r;
    }

    public static Map<String, Object> movePreserved(Path source, Path dest, ScanPolicy backup, ScanPolicy restore) throws IOException {
        ScanPolicy.Compiled backupC = backup.compile(source);
        ScanPolicy.Compiled restoreC = restore.compile(source);
        List<Path> all = new ArrayList<>();
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(source)) {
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
        List<Path> candidates = new ArrayList<>();
        Set<Path> selected = new HashSet<>();
        for (Path p : all) {
            if (!Files.exists(p)) {
                continue;
            }
            boolean dir = Files.isDirectory(p);
            String r = rel(source, p, dir);
            if (!backupC.excludes(r) || restoreC.excludes(r)) {
                continue;
            }
            Path relative = source.relativize(p);
            boolean underSelected = false;
            for (Path parent = relative.getParent(); parent != null; parent = parent.getParent()) {
                if (selected.contains(parent)) {
                    underSelected = true;
                    break;
                }
            }
            if (underSelected) {
                continue;
            }
            candidates.add(p);
            selected.add(relative);
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("paths_selected", (long) candidates.size());
        stats.put("paths_moved", 0L);
        stats.put("files_moved", 0L);
        stats.put("directories_moved", 0L);
        stats.put("bytes_moved", 0L);
        stats.put("conflicts_skipped", 0L);
        Files.createDirectories(dest);
        for (Path p : candidates) {
            mergeMove(source, p, dest, restoreC, stats);
        }
        return stats;
    }

    private static void add(Map<String, Object> stats, String key, long n) {
        stats.put(key, (Long) stats.get(key) + n);
    }

    private static boolean hasRestoreExcludedDescendant(Path source, Path dir, ScanPolicy.Compiled restore) throws IOException {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        final boolean[] found = {false};
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                if (!d.equals(dir) && restore.excludes(rel(source, d, true))) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) {
                if (restore.excludes(rel(source, f, false))) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return found[0];
    }

    private static void mergeMove(Path sourceRoot, Path source, Path destRoot, ScanPolicy.Compiled restore, Map<String, Object> stats) throws IOException {
        if (!Files.exists(source)) {
            return;
        }
        Path relative = sourceRoot.relativize(source);
        Path dest = destRoot.resolve(relative.toString());
        if (Files.isDirectory(source) && hasRestoreExcludedDescendant(sourceRoot, source, restore)) {
            for (Path child : FileOps.children(source)) {
                if (restore.excludes(rel(sourceRoot, child, Files.isDirectory(child)))) {
                    continue;
                }
                mergeMove(sourceRoot, child, destRoot, restore, stats);
            }
            try {
                Files.delete(source);
            } catch (IOException ignored) {
                // left behind when not empty
            }
            return;
        }
        if (!Files.exists(dest)) {
            Files.createDirectories(dest.toAbsolutePath().getParent());
            long size = FileOps.treeSize(source);
            boolean dir = Files.isDirectory(source);
            try {
                Files.move(source, dest, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(source, dest);
            }
            add(stats, "paths_moved", 1);
            add(stats, dir ? "directories_moved" : "files_moved", 1);
            add(stats, "bytes_moved", size);
            return;
        }
        if (Files.isDirectory(source) && Files.isDirectory(dest)) {
            for (Path child : FileOps.children(source)) {
                if (restore.excludes(rel(sourceRoot, child, Files.isDirectory(child)))) {
                    continue;
                }
                mergeMove(sourceRoot, child, destRoot, restore, stats);
            }
            try {
                Files.delete(source);
            } catch (IOException ignored) {
                // left behind when not empty
            }
            return;
        }
        add(stats, "conflicts_skipped", 1);
    }
}
