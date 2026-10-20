package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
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
 * A world's copy leaves out what its backup will (EmbeddedEngine.worldCopyFilter). A running game holds an OS lock on the world's
 * session.lock, and Windows locks are mandatory: reading the file fails, which stops xcopy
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
        return copy(source, dest, canceller, true, null);
    }

    /**
     * As above, also leaving out what {@code leaveOut} names (paths relative to source,
     * '/'-separated, folders ending in '/'; see EmbeddedEngine.worldCopyFilter), when not null.
     */
    static boolean copy(Path source, Path dest, BackupProcess.Canceller canceller, Predicate<String> leaveOut) throws IOException {
        return copy(source, dest, canceller, true, leaveOut);
    }

    /** Copies everything in {@code source} into {@code dest}, session.lock included (a closed world). */
    static void copyAll(Path source, Path dest) throws IOException {
        copy(source, dest, null, false, null);
    }

    /** A path as the filter takes it: relative to root, '/'-separated, a folder ending in '/'. */
    static String relative(Path root, Path path, boolean folder) {
        String rel = root.relativize(path).toString().replace('\\', '/');
        return folder ? rel + "/" : rel;
    }

    private static boolean copy(final Path source, final Path dest, final BackupProcess.Canceller canceller,
                                final boolean skipLock, final Predicate<String> leaveOut) throws IOException {
        final boolean[] stopped = {false};
        final Set<String> leftOut = new HashSet<String>();
        final Set<String> linksMissed = new java.util.TreeSet<String>();
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (canceller != null && canceller.cancelled()) {
                    stopped[0] = true;
                    return FileVisitResult.TERMINATE;
                }
                if (leaveOut != null && !dir.equals(source) && leaveOut.test(relative(source, dir, true))) {
                    leftOut.add(relative(source, dir, true));
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(source) && redirects(dir, attrs)) {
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
                if (canceller != null && canceller.cancelled()) {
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
                try {
                    Files.copy(file, dest.resolve(source.relativize(file).toString()),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                } catch (IOException e) {
                    throw new IOException("Could not copy " + source.relativize(file) + ": " + e, e);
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
        final Set<String> leftOut = new HashSet<String>();
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(source)) {
                    String rel = relative(source, dir, true);
                    if (leaveOut.test(rel)) {
                        leftOut.add(rel);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String rel = relative(source, file, false);
                if (leaveOut.test(rel)) {
                    leftOut.add(rel);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        if (leftOut.isEmpty()) {
            return null;
        }
        logLeftOut(leftOut);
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
