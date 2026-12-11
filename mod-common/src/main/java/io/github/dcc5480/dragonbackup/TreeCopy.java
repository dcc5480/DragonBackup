package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Copies a world folder in Java: for Windows backups, and for moving a folder to another
 * drive (BackupProcess.moveByCopying); and plans the cp commands that copy a world elsewhere.
 * A world's copy leaves out what its backup will (EmbeddedEngine.worldCopyFilter). A running
 * game holds an OS lock on the world's session.lock, and Windows locks are mandatory: reading the file fails, which stops xcopy
 * part way. session.lock is skipped here (backups leave it out anyway); Files.copy uses the
 * system's CopyFileEx, so the copy is as fast as xcopy's.
 */
final class TreeCopy {
    private TreeCopy() {
    }

    /**
     * Whether a folder, its attributes read without following links, leads somewhere else:
     * a Windows junction or mounted drive, which Java walks into as a folder. Windows marks
     * other folders as reparse points too (OneDrive's, for one) that are where they seem;
     * those are walked as folders. (The engine's FileOps.redirects.)
     */
    static boolean redirects(Path dir, BasicFileAttributes attrs) {
        if (!attrs.isOther() || !attrs.isDirectory()) {
            return false;
        }
        try {
            Path parent = dir.toAbsolutePath().getParent();
            return parent == null || !dir.toRealPath().equals(parent.toRealPath().resolve(dir.getFileName().toString()));
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * Gives each file of copy whose modification time (to the second) is not its original's in
     * source that time again, once the first sample files compared show one that differs (a
     * filesystem that changes them does so to all; elsewhere this reads sample files' times
     * only); returns how many were set. For copies on filesystems that set a file's time
     * after cp did (sshfs: the data still being written when cp sets it).
     */
    static int keepTimes(final Path source, final Path copy, final int sample) throws IOException {
        final int[] counts = {0, 0};  // compared, set
        final boolean[] fixing = {false};
        Files.walkFileTree(copy, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                try {
                    java.nio.file.attribute.FileTime original = Files.getLastModifiedTime(source.resolve(copy.relativize(file).toString()));
                    if (original.toMillis() / 1000 != attrs.lastModifiedTime().toMillis() / 1000) {
                        fixing[0] = true;
                        Files.setLastModifiedTime(file, original);
                        counts[1]++;
                    }
                } catch (java.nio.file.NoSuchFileException e) {
                    // gone from the world since: the copy keeps its time
                }
                return ++counts[0] >= sample && !fixing[0] ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
        });
        return counts[1];
    }

    /** Whether a copy leaves this file out: the lock file a running game holds. */
    static boolean skipped(Path file) {
        return file.getFileName() != null
            && file.getFileName().toString().toLowerCase(Locale.ROOT).equals("session.lock");
    }

    /**
     * Copies the contents of {@code source} into {@code dest} (created if missing), keeping
     * modification times. Returns false if the operation was cancelled; throws, naming the
     * file, if one cannot be copied.
     */
    static boolean copy(Path source, Path dest, BackupProcess.Canceller canceller) throws IOException {
        return copy(source, dest, canceller, true, null, null, null);
    }

    /**
     * As above, also leaving out what {@code leaveOut} names (paths relative to source,
     * '/'-separated, folders ending in '/'; see EmbeddedEngine.worldCopyFilter), when not null.
     */
    static boolean copy(Path source, Path dest, BackupProcess.Canceller canceller, Predicate<String> leaveOut) throws IOException {
        return copy(source, dest, canceller, true, leaveOut, null, null);
    }

    /**
     * As above (with follows, below), also leaving out the files {@code unchanged} names (since the last backup,
     * which takes them from its snapshot: EmbeddedEngine.copySkips), not logged as left out.
     */
    static boolean copy(Path source, Path dest, BackupProcess.Canceller canceller, Predicate<String> leaveOut,
                        Predicate<String> follows, Predicate<String> unchanged) throws IOException {
        return copy(source, dest, canceller, true, leaveOut, follows, unchanged);
    }

    /**
     * As copy with leaveOut, also copying what the links {@code follows} names lead to in their place
     * (paths relative to source, no trailing '/'; see EmbeddedEngine.worldCopyFollows), as the
     * backup goes through them.
     */
    static boolean copy(Path source, Path dest, BackupProcess.Canceller canceller, Predicate<String> leaveOut,
                        Predicate<String> follows) throws IOException {
        return copy(source, dest, canceller, true, leaveOut, follows, null);
    }

    /** Copies everything in {@code source} into {@code dest}, session.lock included (a closed world). */
    static void copyAll(Path source, Path dest) throws IOException {
        copy(source, dest, null, false, null, null, null);
    }

    /**
     * Makes every file and folder under root survive a power cut: written to the disk for
     * good, not only to a cache (FileChannel.force; on macOS F_FULLFSYNC from Java 9 on),
     * folders only where the system lets a program open one (not Windows, whose renames reach
     * the disk with the file system's journal). (The engine's FileOps.forceTree.)
     */
    static void forceAll(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile()) {
                    force(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                if (e != null) {
                    throw e;
                }
                force(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** forceAll for one file or folder. */
    static void force(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
                ch.force(true);
            } catch (IOException e) {
                // Windows
            }
            return;
        }
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.WRITE)) {
            ch.force(true);
        } catch (java.nio.file.AccessDeniedException e) {
            // A read-only file: macOS and Linux force it through a read channel too.
            try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
                ch.force(true);
            } catch (IOException notHere) {
                // Windows, which forces only a file it may write
            }
        }
    }

    /**
     * Whether to go through a link a ">" rule names: what it leads to exists and is neither a
     * folder holding the link nor one in seen (real paths of the root and of each folder gone
     * through, which this adds to). (The engine's FileOps.followable.)
     */
    static boolean followable(Path link, Set<Path> seen) {
        try {
            Path target = link.toRealPath();
            if (!Files.isDirectory(target)) {
                return true;  // a file: no loop, and other links may lead to its folder
            }
            Path parent = link.toAbsolutePath().getParent();
            if (parent != null && parent.toRealPath().startsWith(target)) {
                return false;
            }
            for (Path s : seen) {
                if (s.startsWith(target)) {
                    return false;
                }
            }
            return seen.add(target);
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    /** A new set for followable, holding the root's real path. */
    static Set<Path> seenFrom(Path root) {
        Set<Path> seen = new HashSet<Path>();
        try {
            seen.add(root.toRealPath());
        } catch (IOException e) {
            seen.add(root.toAbsolutePath().normalize());
        }
        return seen;
    }

    /** Walks the folder a link leads to through the link's own path (the engine's FileOps.walkThrough). */
    static void walkThrough(Path link, java.nio.file.FileVisitor<Path> visitor) throws IOException {
        if (visitor.preVisitDirectory(link, Files.readAttributes(link, BasicFileAttributes.class)) != FileVisitResult.CONTINUE) {
            return;
        }
        List<Path> children = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(link)) {
            for (Path child : stream) {
                children.add(child);
            }
        } catch (IOException e) {
            visitor.visitFileFailed(link, e);
            return;
        }
        java.util.Collections.sort(children);
        for (Path child : children) {
            Files.walkFileTree(child, visitor);
        }
        visitor.postVisitDirectory(link, null);
    }

    /**
     * The links (and junctions) in {@code source} that {@code follows} names, outside what
     * {@code leaveOut} leaves out, not looking inside them: a cp copy takes them as links,
     * and BackupProcess then copies what they lead to in their place.
     */
    static List<String> followedLinks(final Path source, final Predicate<String> follows, final Predicate<String> leaveOut)
            throws IOException {
        final List<String> found = new ArrayList<String>();
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(source)) {
                    return FileVisitResult.CONTINUE;
                }
                if (leaveOut != null && leaveOut.test(relative(source, dir, true))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (redirects(dir, attrs)) {
                    if (follows.test(relative(source, dir, false))) {
                        found.add(relative(source, dir, false));
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String rel = relative(source, file, false);
                if (attrs.isSymbolicLink() && follows.test(rel) && (leaveOut == null || !leaveOut.test(rel))) {
                    found.add(rel);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        return found;
    }

    /** A path as the filter takes it: relative to root, '/'-separated, a folder ending in '/'. */
    static String relative(Path root, Path path, boolean folder) {
        String rel = root.relativize(path).toString().replace('\\', '/');
        return folder ? rel + "/" : rel;
    }

    private static boolean copy(final Path source, final Path dest, final BackupProcess.Canceller canceller,
                                final boolean skipLock, final Predicate<String> leaveOut, final Predicate<String> follows,
                                final Predicate<String> unchanged)
            throws IOException {
        final boolean[] stopped = {false};
        final Set<String> leftOut = new HashSet<String>();
        final Set<String> linksMissed = new java.util.TreeSet<String>();
        final Set<Path> seen = follows != null ? seenFrom(source) : null;
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            /** A link a ">" rule names, leading to a folder or file not gone through yet. */
            private boolean follow(Path link) {
                return follows != null && follows.test(relative(source, link, false)) && followable(link, seen);
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (canceller != null && canceller.stopping()) {
                    stopped[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                if (leaveOut != null && !dir.equals(source) && leaveOut.test(relative(source, dir, true))) {
                    leftOut.add(relative(source, dir, true));
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(source) && redirects(dir, attrs) && !follow(dir)) {
                    // A junction, which Java walks into as a folder and cannot make: backups
                    // keep links, not what they lead to, so the copy has neither.
                    linksMissed.add(relative(source, dir, true));
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(dest.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (canceller != null && canceller.stopping()) {
                    stopped[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                if (skipLock && skipped(file)) {
                    return FileVisitResult.CONTINUE;
                }
                if (leaveOut != null && leaveOut.test(relative(source, file, false))) {
                    leftOut.add(relative(source, file, false));
                    return FileVisitResult.CONTINUE;
                }
                if (unchanged != null && attrs.isRegularFile() && unchanged.test(relative(source, file, false))) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.isSymbolicLink() && follow(file)) {
                    // What the link leads to, in its place, as the backup goes through it.
                    if (Files.isDirectory(file)) {
                        walkThrough(file, this);
                    } else {
                        Files.copy(file, dest.resolve(source.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.COPY_ATTRIBUTES);
                    }
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.isSymbolicLink()) {
                    // The link itself, as cp -a copies it (backups keep links, not what they lead
                    // to); Windows makes links only in developer mode or for an administrator.
                    try {
                        Files.copy(file, dest.resolve(source.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException | UnsupportedOperationException | SecurityException e) {
                        linksMissed.add(relative(source, file, false));
                    }
                    return FileVisitResult.CONTINUE;
                }
                long start = System.nanoTime();
                for (int attempt = 1; ; attempt++) {
                    try {
                        Files.copy(file, dest.resolve(source.relativize(file).toString()),
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                        break;
                    } catch (IOException e) {
                        // A sync tool's file (OneDrive's on macOS) can time out while it
                        // downloads or uploads, and copy whole a while later: up to 5 minutes,
                        // as the engine's reads (FileOps.readWithRetries).
                        if (System.nanoTime() - start < 300_000_000_000L && e.getMessage() != null
                                && e.getMessage().contains("timed out")) {
                            try {
                                Thread.sleep(1000L * Math.min(attempt, 10));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                            continue;
                        }
                        throw new IOException("Could not copy " + source.relativize(file) + ": " + e, e);
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                throw new IOException("Could not read " + source.relativize(file) + ": " + e, e);
            }
        });
        if (!leftOut.isEmpty()) {
            logLeftOut(leftOut);
        }
        if (!linksMissed.isEmpty()) {
            List<String> some = new ArrayList<String>(linksMissed);
            Log.warn("The world copy could not take {} symbolic link(s) or junction(s), so this backup lacks them (Windows makes "
                + "links only in developer mode or for an administrator): {}{}", some.size(),
                String.join(", ", some.subList(0, Math.min(5, some.size()))), some.size() > 5 ? ", ..." : "");
        }
        return !stopped[0];
    }

    private static void logLeftOut(Set<String> leftOut) {
        List<String> some = new ArrayList<String>(leftOut);
        java.util.Collections.sort(some);
        Log.info("The world copy leaves out {} path(s) its backup leaves out: {}{}", some.size(),
            String.join(", ", some.subList(0, Math.min(5, some.size()))), some.size() > 5 ? ", ..." : "");
    }

    /**
     * What a copy with system commands (cp) takes, leaving out what {@code leaveOut} names:
     * for each folder (relative, '/'-separated, "" for the top) to create, the entries in it
     * to copy whole. A folder with something left out inside is not copied whole but listed
     * by its own entries, so left-out folders are never copied, and cp still does the rest
     * (and can clone it). Null when nothing is left out: copy the whole folder at once.
     */
    static Map<String, List<Path>> plan(final Path source, final Predicate<String> leaveOut) throws IOException {
        return plan(source, leaveOut, null);
    }

    /** As above, also leaving out the files {@code unchanged} names (not logged as left out). leaveOut may be null. */
    static Map<String, List<Path>> plan(final Path source, final Predicate<String> leaveOut, final Predicate<String> unchanged)
            throws IOException {
        final Set<String> leftOut = new HashSet<String>();
        final Set<String> kept = new HashSet<String>();
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(source)) {
                    String rel = relative(source, dir, true);
                    if (leaveOut != null && leaveOut.test(rel)) {
                        leftOut.add(rel);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String rel = relative(source, file, false);
                if (leaveOut != null && leaveOut.test(rel)) {
                    leftOut.add(rel);
                } else if (unchanged != null && attrs.isRegularFile() && unchanged.test(rel)) {
                    kept.add(rel);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        if (leftOut.isEmpty() && kept.isEmpty()) {
            return null;
        }
        if (!leftOut.isEmpty()) {
            logLeftOut(leftOut);
        }
        leftOut.addAll(kept);
        // Folders holding something left out ("" for the top), parents first.
        Set<String> split = new HashSet<String>();
        for (String rel : leftOut) {
            String r = rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel;
            int slash;
            while ((slash = r.lastIndexOf('/')) >= 0) {
                r = r.substring(0, slash);
                split.add(r + "/");
            }
            split.add("");
        }
        List<String> order = new ArrayList<String>(split);
        java.util.Collections.sort(order);
        Map<String, List<Path>> plan = new LinkedHashMap<String, List<Path>>();
        for (String folder : order) {
            List<Path> whole = new ArrayList<Path>();
            Path at = source.resolve(folder);
            try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(at)) {
                for (Path listed : entries) {
                    Path entry = at.resolve(listed.getFileName().toString());
                    boolean dir = Files.isDirectory(entry, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    String rel = relative(source, entry, dir);
                    if (!leftOut.contains(rel) && !(dir && split.contains(rel))) {
                        whole.add(entry);
                    }
                }
            }
            plan.put(folder, whole);
        }
        return plan;
    }
}
