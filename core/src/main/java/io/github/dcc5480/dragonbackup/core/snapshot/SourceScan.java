package io.github.dcc5480.dragonbackup.core.snapshot;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Lists the files a snapshot includes: region files and other files. */
public final class SourceScan {
    public static final Set<String> EXCLUDED_NAMES = new HashSet<>(Arrays.asList(
            "session.lock", ".DS_Store", "Thumbs.db", "desktop.ini", ".gitignore"));
    public static final Set<String> REGION_EXTENSIONS = new HashSet<>(Arrays.asList(".mca", ".mcr"));

    public final List<Path> regionFiles = new ArrayList<>();
    public final List<Path> otherFiles = new ArrayList<>();
    public final Path root;

    private SourceScan(Path root) {
        this.root = root;
    }

    public static boolean isRegionFile(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot >= 0 && REGION_EXTENSIONS.contains(name.substring(dot));
    }

    /** '/'-separated path of p relative to root. */
    public static String relative(Path root, Path p) {
        String rel = root.relativize(p).toString();
        return rel.replace('\\', '/');
    }

    public static SourceScan scan(Path root, boolean classifyRegions, ScanPolicy policy) throws IOException {
        SourceScan scan = new SourceScan(root);
        ScanPolicy.Compiled compiled = policy == null ? null : policy.compile(root);
        boolean canPrune = policy == null || !hasNegation(policy, root);
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                if (compiled != null && compiled.excludes(relative(root, dir) + "/") && canPrune) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (compiled != null && compiled.excludes(relative(root, file))) {
                    return FileVisitResult.CONTINUE;
                }
                boolean regular = attrs.isRegularFile() || (attrs.isSymbolicLink() && Files.isRegularFile(file));
                if (!regular) {
                    return FileVisitResult.CONTINUE;
                }
                if (EXCLUDED_NAMES.contains(file.getFileName().toString())) {
                    return FileVisitResult.CONTINUE;
                }
                if (classifyRegions && isRegionFile(file)) {
                    scan.regionFiles.add(file);
                } else {
                    scan.otherFiles.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        Comparator<Path> byParts = SourceScan::compareParts;
        scan.regionFiles.sort(byParts);
        scan.otherFiles.sort(byParts);
        return scan;
    }

    private static boolean hasNegation(ScanPolicy policy, Path root) throws IOException {
        for (String p : policy.basePatterns) {
            if (p.trim().startsWith("!")) {
                return true;
            }
        }
        for (String p : policy.patterns) {
            if (p.trim().startsWith("!")) {
                return true;
            }
        }
        for (Path f : policy.policyFiles) {
            if (Files.exists(f)) {
                for (String line : Files.readAllLines(f)) {
                    if (line.trim().startsWith("!")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Orders paths by their name components (as Python sorts Path objects). */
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
