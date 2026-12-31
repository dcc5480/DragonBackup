package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
 * What a restore does with the folder it replaces. A
 * restore is written to a new folder and swapped in when the game has closed; then what
 * persists is moved over from the old folder whole, replacing any copy the snapshot had, so
 * the two are never merged: what backups leave out, unless a negated restore rule drops it
 * ("!.temp-copies/"), and what the restore rules keep (paths that persist although backups keep
 * them, or must persist even if a rule lets them into backups).
 */
public final class Preserve {
    private Preserve() {
    }

    /** A folder's own restore rules (a world's, or a game folder's). */
    public static final String FOLDER_RESTORE_RULES = "dragonbackup/rules/restore.txt";
    /** Also a folder's own dragonbackup/ folder (its rules and levels): the current one stays. */
    public static final List<String> SHARED_KEPT_ON_RESTORE = Collections.unmodifiableList(Arrays.asList(
            "dragon_backups/", "_environments/", "[Bb]ackup/", "[Bb]ackups/",
            "*DO_NOT_SEND*", "*DO_NOT_SHARE*", "*do_not_send*", "*do_not_share*", "dragonbackup-ops.json", "/dragonbackup/"));
    /**
     * Also every world (worlds have their own backups, so an environment restore never
     * changes one; the folders the server names, whatever they are called, are kept by
     * complete-restore-swap the same way) and Dragon Backup's own settings.
     */
    public static final List<String> ENVIRONMENT_KEPT_ON_RESTORE;
    /** Left out of backups and not worth keeping: rebuilt as needed. Dropped even inside what is kept. */
    public static final List<String> SHARED_DROPPED_ON_RESTORE = Collections.unmodifiableList(Arrays.asList(
            ".temp-copies/"));
    /**
     * Also CoreTweaks' class caches, which describe the mods they were built from, and a world
     * map mod's rendered map, which would show the worlds as they are now over the restored
     * ones until each place is seen again (drawn again from the worlds instead). (A launcher's
     * download cache, /cache/, is kept: it is the launcher's.)
     */
    public static final List<String> ENVIRONMENT_DROPPED_ON_RESTORE = Collections.unmodifiableList(Arrays.asList("/coretweaks/cache/",
            "/xaero/world-map/*/*/cache*/", "/xaero/world-map/*/*/caves/*/cache*/"));
    public static final List<String> DEFAULT_RESTORE_PATTERNS;
    public static final List<String> DEFAULT_ENVIRONMENT_RESTORE_PATTERNS;

    static {
        List<String> env = new ArrayList<>(SHARED_KEPT_ON_RESTORE);
        env.addAll(Arrays.asList("/saves/", "/world/", "/world_nether/", "/world_the_end/",
                "/launcher_*", "/launcher/", "/webcache/", "/webcache2/", "/clientId.txt", "/clientId_v2.txt",
                "/treatment_tags.json",
                "/feather/cef_cache/",
                ".ReAuth.cfg", "/config/oauth.cfg",
                "/config/dragonbackup/", "/plugins/DragonBackup/", "/.dragonbackup-restore-sessions/"));
        ENVIRONMENT_KEPT_ON_RESTORE = Collections.unmodifiableList(env);
        DEFAULT_RESTORE_PATTERNS = withDropped(SHARED_KEPT_ON_RESTORE, Collections.<String>emptyList());
        DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = withDropped(ENVIRONMENT_KEPT_ON_RESTORE, ENVIRONMENT_DROPPED_ON_RESTORE);
    }

    private static List<String> withDropped(List<String> kept, List<String> alsoDropped) {
        List<String> patterns = new ArrayList<>(kept);
        for (String p : SHARED_DROPPED_ON_RESTORE) {
            patterns.add("!" + p);
        }
        for (String p : alsoDropped) {
            patterns.add("!" + p);
        }
        return Collections.unmodifiableList(patterns);
    }

    public static ScanPolicy backupPolicy(Path root, String kind, Path policyFile, List<Path> excludePaths) {
        return ScanPolicy.build(root, kind.equals("world") ? ScanPolicy.DEFAULT_WORLD_PATTERNS : ScanPolicy.DEFAULT_ENVIRONMENT_PATTERNS,
                null, null, null, policyFile, excludePaths);
    }

    public static ScanPolicy restorePolicy(Path root, String kind, Path policyFile) {
        boolean world = kind.equals("world");
        List<Path> files = new ArrayList<>();
        if (policyFile != null) {
            files.add(policyFile);
        }
        // The folder's own rules come last, so they override the shared ones.
        Path own = root.resolve(FOLDER_RESTORE_RULES);
        if (Files.exists(own)) {
            files.add(own);
        }
        return new ScanPolicy(world ? DEFAULT_RESTORE_PATTERNS : DEFAULT_ENVIRONMENT_RESTORE_PATTERNS, Collections.emptyList(), files,
                Collections.emptyList());
    }

    private static String rel(Path root, Path p, boolean dir) {
        String r = SourceScan.relative(root, p);
        return dir ? r + "/" : r;
    }

    public static Map<String, Object> movePreserved(Path source, Path dest, ScanPolicy backup, ScanPolicy restore) throws IOException {
        return movePreserved(source, dest, backup, restore, Collections.<String>emptyList(), Collections.<String>emptyList());
    }

    /**
     * The restore rules, with exact paths (relative, '/'-separated) ahead of the patterns:
     * paths in keep, and inside them, are kept (world folders the server named, whatever
     * their names); paths in skip, and inside them, are neither kept nor removed (a world
     * restored together with the environment, which its own restore handled).
     */
    static final class Rules {
        final ScanPolicy.Compiled patterns;
        final ScanPolicy.Compiled backup;
        final List<String> keep;
        final List<String> skip;
        /** Files the restored folder has from the old one already, relative to it (see movePreserved). */
        java.util.NavigableSet<String> kept = KeptFiles.none();

        Rules(ScanPolicy.Compiled patterns, ScanPolicy.Compiled backup, List<String> keep, List<String> skip) {
            this.patterns = patterns;
            this.backup = backup;
            this.keep = keep;
            this.skip = skip;
        }

        /** persists for a path in a folder (relative to it): a link to a folder the restore rules keep is kept as the folder. */
        boolean persists(Path root, Path p) {
            boolean dir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
            return persists(rel(root, p, dir)) || !dir && Files.isSymbolicLink(p) && Files.isDirectory(p)
                    && decision(rel(root, p, false)) == null && Boolean.TRUE.equals(decision(rel(root, p, true)));
        }

        /** True: kept; false: dropped (or skipped); null: as backups decide. */
        Boolean decision(String relative) {
            String r = relative.endsWith("/") ? relative.substring(0, relative.length() - 1) : relative;
            if (within(r, skip)) {
                return Boolean.FALSE;
            }
            if (within(r, keep)) {
                return Boolean.TRUE;
            }
            return patterns.decision(relative);
        }

        boolean persists(String relative) {
            Boolean decision = decision(relative);
            return decision != null ? decision : backup.excludes(relative);
        }

        private static boolean within(String relative, List<String> roots) {
            for (String root : roots) {
                if (relative.equals(root) || relative.startsWith(root + "/")) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Which paths of a restore (relative, '/'-separated) the swap into live would replace
     * with live's copy or remove, by the same rules movePreserved then applies (live becomes
     * its source): those that persist, unless inside a dropped folder (whose contents
     * movePreserved leaves as restored). A restore need not write them: the result is the
     * same, whatever live holds by the time of the swap. The rules are read now, so a rule
     * file edited between the restore and the swap applies only to what was written.
     */
    public static java.util.function.Predicate<String> replacedOnSwap(Path live, ScanPolicy backup, ScanPolicy restore, List<String> keep,
                                                                      List<String> skip) throws IOException {
        Rules rules = new Rules(restore.compile(live).withoutPrivate(), backup.compile(live), keep, skip);
        return key -> {
            String k = key.replace('\\', '/');
            for (int slash = k.indexOf('/'); slash > 0; slash = k.indexOf('/', slash + 1)) {
                if (Boolean.FALSE.equals(rules.decision(k.substring(0, slash + 1)))) {
                    return false;
                }
            }
            return rules.persists(k);
        };
    }

    public static Map<String, Object> movePreserved(Path source, Path dest, ScanPolicy backup, ScanPolicy restore, List<String> keep,
                                                    List<String> skip) throws IOException {
        return movePreserved(source, dest, backup, restore, keep, skip, false, null);
    }

    /** Called between a movePreserved's removals and its moves: a swap records that it got there. */
    public interface Checkpoint {
        void reached() throws IOException;
    }

    /**
     * As above, in two halves a swap cut short can resume: first the restored copies of what
     * persists but is gone from the old folder are removed, then what persists is moved over.
     * The first half must not run again once the second has begun (what it moved is gone
     * from the old folder, so it would be removed): movesBegun skips it. beforeMoves (may be
     * null) is called between the two.
     */
    public static Map<String, Object> movePreserved(Path source, Path dest, ScanPolicy backup, ScanPolicy restore, List<String> keep,
                                                    List<String> skip, boolean movesBegun, Checkpoint beforeMoves) throws IOException {
        return movePreserved(source, dest, backup, restore, keep, skip, movesBegun, beforeMoves, KeptFiles.none());
    }

    /**
     * As above; kept: files moved from source into dest already (KeptFiles), relative, which the
     * restore would else have written there: they stay, and a folder of source that held some is
     * still one with something in it that does not persist, so it is moved piece by piece.
     */
    public static Map<String, Object> movePreserved(Path source, Path dest, ScanPolicy backup, ScanPolicy restore, List<String> keep,
                                                    List<String> skip, boolean movesBegun, Checkpoint beforeMoves,
                                                    java.util.NavigableSet<String> kept) throws IOException {
        Rules sourceRules = new Rules(restore.compile(source).withoutPrivate(), backup.compile(source), keep, skip);
        Rules destRules = new Rules(restore.compile(dest).withoutPrivate(), backup.compile(dest), keep, skip);
        sourceRules.kept = kept;
        destRules.kept = kept;
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("paths_selected", 0L);
        stats.put("paths_moved", 0L);
        stats.put("files_moved", 0L);
        stats.put("directories_moved", 0L);
        stats.put("bytes_moved", 0L);
        stats.put("conflicts_skipped", 0L);
        stats.put("paths_removed", 0L);
        Files.createDirectories(dest);
        // Restored copies of what persists but is gone from the old folder.
        Set<Path> removed = new java.util.TreeSet<>();
        for (Path p : movesBegun ? Collections.<Path>emptyList() : sortedTree(dest)) {
            Path relative = dest.relativize(p);
            if (!underAny(relative, removed) && destRules.persists(dest, p) && !kept.contains(relative.toString().replace('\\', '/'))
                    && !Files.exists(source.resolve(relative.toString()), LinkOption.NOFOLLOW_LINKS)
                    && !(FileOps.isRealDirectory(p) && holdsWhatDoesNotPersist(dest, p, destRules))) {
                removed.add(relative);
            }
        }
        for (Path relative : removed) {
            FileOps.deleteWithRetries(dest.resolve(relative.toString()));
            add(stats, "paths_removed", 1);
        }
        if (beforeMoves != null) {
            beforeMoves.reached();
        }
        List<Path> candidates = new ArrayList<>();
        Set<Path> selected = new HashSet<>();
        for (Path p : sortedTree(source)) {
            Path relative = source.relativize(p);
            if (!underAny(relative, selected) && sourceRules.persists(source, p)) {
                candidates.add(p);
                selected.add(relative);
            }
        }
        // The folder's own rules last: a run again of moves cut short reads them where they were.
        candidates.sort(java.util.Comparator.comparing(p -> source.relativize(p).getName(0).toString().equals("dragonbackup")));
        stats.put("paths_selected", (long) candidates.size());
        for (Path p : candidates) {
            moveReplacing(source, p, dest, sourceRules, stats);
        }
        return stats;
    }

    /** Every path under root; a folder whose name warns against sharing it only as itself (ScanPolicy.warnsAgainstSharing). */
    private static List<Path> sortedTree(Path root) throws IOException {
        List<Path> all = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root)) {
                    all.add(dir);
                    if (ScanPolicy.warnsAgainstSharing(dir) || FileOps.redirects(dir, attrs)) {
                        return FileVisitResult.SKIP_SUBTREE;  // a junction moves as itself
                    }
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

    /**
     * Whether something inside dir does not persist (so dir is moved piece by piece): dropped by
     * the restore rules, or backed up although dir is not ("!" in the backup rules), whose
     * restored copy stays.
     */
    private static boolean holdsWhatDoesNotPersist(Path source, Path dir, Rules rules) throws IOException {
        String prefix = rel(source, dir, true);
        String first = rules.kept.ceiling(prefix);
        if (first != null && first.startsWith(prefix)) {
            return true;
        }
        final boolean[] found = {false};
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                if (!d.equals(dir) && !rules.persists(rel(source, d, true))) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return ScanPolicy.warnsAgainstSharing(d) || FileOps.redirects(d, attrs) ? FileVisitResult.SKIP_SUBTREE
                        : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) {
                if (!rules.persists(source, f)) {
                    found[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return found[0];
    }

    private static void movePieces(Path sourceRoot, Path dir, Path destRoot, Rules rules, Map<String, Object> stats) throws IOException {
        for (Path child : FileOps.children(dir)) {
            if (rules.persists(sourceRoot, child)) {
                moveReplacing(sourceRoot, child, destRoot, rules, stats);
            } else if (FileOps.isRealDirectory(child) && rules.decision(rel(sourceRoot, child, true)) == null) {
                movePieces(sourceRoot, child, destRoot, rules, stats);  // a folder backed up, with something in it that is not
            }
        }
    }

    private static void moveReplacing(Path sourceRoot, Path source, Path destRoot, Rules rules, Map<String, Object> stats)
            throws IOException {
        Path dest = destRoot.resolve(sourceRoot.relativize(source).toString());
        boolean dir = FileOps.isRealDirectory(source);  // a junction moves as itself
        if (dir && holdsWhatDoesNotPersist(sourceRoot, source, rules)) {
            // Move it piece by piece, leaving what does not persist behind.
            Files.createDirectories(dest);
            movePieces(sourceRoot, source, destRoot, rules, stats);
            return;
        }
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
            FileOps.deleteWithRetries(dest);
        }
        Files.createDirectories(dest.toAbsolutePath().getParent());
        long size = FileOps.treeSize(source);
        FileOps.moveWithRetries(source, dest);
        add(stats, "paths_moved", 1);
        add(stats, dir ? "directories_moved" : "files_moved", 1);
        add(stats, "bytes_moved", size);
    }
}
