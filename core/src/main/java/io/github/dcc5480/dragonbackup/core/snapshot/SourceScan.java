package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lists the files a snapshot includes: region files and other files. */
public final class SourceScan {
    /**
     * Left out of every backup whatever the rules, which cannot take them back: the game's
     * lock (rewritten each time a world opens, and unreadable on Windows while the game runs)
     * and the folder views macOS and Windows keep (recreated by the system).
     */
    public static final Set<String> EXCLUDED_NAMES = new HashSet<>(Arrays.asList(
            "session.lock", ".DS_Store", "Thumbs.db", "desktop.ini"));

    /**
     * EXCLUDED_NAMES, and the AppleDouble files macOS keeps a file's extended attributes in
     * where the filesystem has no place for them (._name beside name, on SMB shares, FAT and
     * exFAT): a backup records the few attributes it keeps in the manifest (FileAttrs), and
     * ._.DS_Store, whose file is left out, could not be restored.
     */
    public static boolean excluded(String name) {
        return EXCLUDED_NAMES.contains(name) || name.startsWith("._");
    }
    public static final Set<String> REGION_EXTENSIONS = new HashSet<>(Arrays.asList(".mca", ".mcr"));

    public final List<Path> regionFiles = new ArrayList<>();
    public final List<Path> otherFiles = new ArrayList<>();
    /**
     * Symbolic links (and Windows junctions), by path: what they point to, as written. They
     * are not followed: a backup keeps the link, not what it points to (see
     * Manifests.SYMLINKS_KEY).
     */
    public final Map<String, String> links = new java.util.TreeMap<>();
    /** Links backed up through, as ">" rules ask: what they lead to is backed up in their place. */
    public final List<String> followed = new ArrayList<>();
    /** Links a ">" rule names that stay links ("path: why"). */
    public final List<String> notFollowed = new ArrayList<>();
    /** Paths that could not be read ("path: why"), so not backed up. */
    public final List<String> unreadable = new ArrayList<>();
    /**
     * Store format 12. Folders with nothing backed up in them (empty, or only what the rules
     * leave out), '/'-separated and relative, so a restore makes them again
     * (Manifests.EMPTY_DIRS_KEY).
     */
    public final List<String> emptyDirs = new ArrayList<>();
    /** Rules left out as not valid patterns (ScanPolicy.Compiled.invalid). */
    public final List<String> invalidRules = new ArrayList<>();
    /** ">" rules in the folder's own rule files, which do not count (ScanPolicy.ignoredFollows). */
    public final List<String> ignoredFollows = new ArrayList<>();
    public final Path root;
    /** The files' lengths as the scan found them (for progress). */
    private final Map<Path, Long> sizes;

    private SourceScan(Path root, Map<Path, Long> sizes) {
        this.root = root;
        this.sizes = sizes;
    }

    /** The lengths of the scan's files in all, as the scan found them. */
    public long bytes() {
        long total = 0;
        for (List<Path> list : Arrays.asList(regionFiles, otherFiles)) {
            for (Path p : list) {
                Long size = sizes.get(p);
                total += size != null ? size : 0;
            }
        }
        return total;
    }

    public static boolean isRegionFile(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot >= 0 && REGION_EXTENSIONS.contains(name.substring(dot));
    }

    /**
     * False for region files too short to hold a chunk (chunks start after the 8 KiB
     * header), such as those left by a crash: they are backed up as ordinary files, so a
     * restore brings back their exact bytes instead of a standard empty header.
     */
    static boolean holdsChunks(Path file, BasicFileAttributes attrs) {
        try {
            long size = attrs.isSymbolicLink() ? Files.size(file) : attrs.size();
            return size >= 2 * RegionFile.SECTOR;
        } catch (IOException e) {
            return true;  // unreadable either way; keep the old classification
        }
    }

    /** '/'-separated path of p relative to root. */
    public static String relative(Path root, Path p) {
        return BackupStore.normalizeKey(root.relativize(p).toString());
    }

    /** Whether the scan found nothing to back up. */
    public boolean isEmpty() {
        return regionFiles.isEmpty() && otherFiles.isEmpty() && emptyDirs.isEmpty();
    }

    /**
     * Files a copy of the source left out as unchanged (CopyIndex): listed as if the source
     * held them, at the sizes the previous snapshot recorded, and the folders holding them no
     * longer counted empty. SnapshotCreator takes their entries from that snapshot.
     */
    public void addCarried(Map<String, CopyIndex.Entry> carried) {
        Set<Path> present = new HashSet<>(regionFiles);
        present.addAll(otherFiles);
        Set<String> holding = new HashSet<>();
        for (Map.Entry<String, CopyIndex.Entry> e : carried.entrySet()) {
            Path p = root.resolve(e.getKey());
            if (!present.add(p)) {
                continue;
            }
            (e.getValue().region ? regionFiles : otherFiles).add(p);
            sizes.put(p, e.getValue().size);
            String folder = e.getKey();
            int slash;
            while ((slash = folder.lastIndexOf('/')) > 0) {
                folder = folder.substring(0, slash);
                holding.add(folder);
            }
        }
        emptyDirs.removeIf(holding::contains);
        regionFiles.sort(SourceScan::compareParts);
        otherFiles.sort(SourceScan::compareParts);
    }

    /** {what goes to the main store, what goes to the private store}, by path (as the rules' "?" marks). */
    public SourceScan[] split(java.util.function.Predicate<String> privately) {
        SourceScan main = new SourceScan(root, sizes);
        SourceScan priv = new SourceScan(root, sizes);
        for (Path p : regionFiles) {
            (privately.test(relative(root, p)) ? priv : main).regionFiles.add(p);
        }
        for (Path p : otherFiles) {
            (privately.test(relative(root, p)) ? priv : main).otherFiles.add(p);
        }
        for (String dir : emptyDirs) {
            (privately.test(dir + "/") ? priv : main).emptyDirs.add(dir);
        }
        main.links.putAll(links);  // links are in the snapshot's private data whatever the rules say
        main.followed.addAll(followed);
        main.notFollowed.addAll(notFollowed);
        main.unreadable.addAll(unreadable);
        main.invalidRules.addAll(invalidRules);
        main.ignoredFollows.addAll(ignoredFollows);
        return new SourceScan[]{main, priv};
    }

    public static SourceScan scan(Path root, boolean classifyRegions, ScanPolicy policy) throws IOException {
        SourceScan scan = new SourceScan(root, new HashMap<>());
        ScanPolicy.Compiled compiled = policy == null ? null : policy.compile(root);
        if (compiled != null) {
            scan.invalidRules.addAll(compiled.invalid);
            scan.ignoredFollows.addAll(policy.ignoredFollows(root));
        }
        boolean canPrune = compiled == null || compiled.canPrune();
        Set<Path> seen = compiled != null && compiled.hasFollows() ? FileOps.seenFrom(root) : null;
        // Folders walked into, and those holding something kept (a file, a link or a folder):
        // the rest are kept as empty folders.
        Set<Path> dirs = new HashSet<>();
        Set<Path> holding = new HashSet<>();
        Set<Path> failed = new HashSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            /** A link or junction a ">" rule names, which leads to a folder or file not yet walked. */
            private boolean follow(Path link) {
                if (seen == null || !compiled.follows(relative(root, link))) {
                    return false;
                }
                String why = FileOps.whyNotFollowed(link, seen);
                if (why != null) {
                    scan.notFollowed.add(relative(root, link) + ": " + why);
                    return false;
                }
                scan.followed.add(relative(root, link));
                return true;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                if (compiled != null && compiled.excludes(relative(root, dir) + "/") && (canPrune || ScanPolicy.warnsAgainstSharing(dir))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (FileOps.redirects(dir, attrs) && !(compiled != null && !compiled.excludes(relative(root, dir) + "/") && follow(dir))) {
                    // A Windows junction (Java walks into them as folders): kept as a link.
                    if (compiled == null || !compiled.excludes(relative(root, dir) + "/")) {
                        scan.links.put(relative(root, dir), linkTarget(dir));
                        holding.add(dir.getParent());
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (compiled == null || !compiled.excludes(relative(root, dir) + "/")) {
                    dirs.add(dir);  // (one the rules leave out is walked only for what they take back)
                    holding.add(dir.getParent());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (compiled != null && compiled.excludes(relative(root, file))) {
                    return FileVisitResult.CONTINUE;
                }
                if (excluded(file.getFileName().toString())) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.isSymbolicLink() && follow(file)) {
                    BasicFileAttributes target = Files.readAttributes(file, BasicFileAttributes.class);
                    if (target.isDirectory()) {
                        if (!compiled.excludes(relative(root, file) + "/")) {
                            FileOps.walkThrough(file, this);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    attrs = target;  // a file: backed up as the file it leads to
                }
                if (attrs.isSymbolicLink()) {
                    scan.links.put(relative(root, file), linkTarget(file));
                    holding.add(file.getParent());
                    return FileVisitResult.CONTINUE;
                }
                if (!FileOps.isFile(attrs)) {
                    return FileVisitResult.CONTINUE;  // devices, sockets: not part of a world
                }
                holding.add(file.getParent());
                scan.sizes.put(file, attrs.size());
                if (classifyRegions && isRegionFile(file) && holdsChunks(file, attrs)) {
                    scan.regionFiles.add(file);
                } else {
                    scan.otherFiles.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                failed.add(file);
                if (!file.equals(root) && (compiled == null || !compiled.excludes(relative(root, file)))) {
                    scan.unreadable.add(relative(root, file) + ": " + exc.getClass().getSimpleName()
                            + (exc.getMessage() != null && !exc.getMessage().equals(file.toString()) ? " (" + exc.getMessage() + ")" : ""));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Comparator<Path> byParts = SourceScan::compareParts;
        scan.regionFiles.sort(byParts);
        scan.otherFiles.sort(byParts);
        for (Path dir : dirs) {
            if (!holding.contains(dir) && !failed.contains(dir)) {
                scan.emptyDirs.add(relative(root, dir));
            }
        }
        java.util.Collections.sort(scan.emptyDirs);
        return scan;
    }

    /** What a link points to, as written (a junction's target can only be read as where it leads). */
    static String linkTarget(Path link) {
        try {
            return Files.readSymbolicLink(link).toString();
        } catch (IOException | UnsupportedOperationException e) {
            try {
                return link.toRealPath().toString();
            } catch (IOException e2) {
                return "";
            }
        }
    }

    /** Orders paths name by name (a folder before what is in it), each name by UTF-16 order. */
    static int compareParts(Path a, Path b) {
        int n = Math.min(a.getNameCount(), b.getNameCount());
        for (int i = 0; i < n; i++) {
            int c = a.getName(i).toString().compareTo(b.getName(i).toString());
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.getNameCount(), b.getNameCount());
    }
}
