package io.github.dcc5480.dragonbackup.core.util;

import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** File-system helpers shared by the commands. */
public final class FileOps {
    private FileOps() {
    }

    /** Attempts made by the retrying helpers; the waits between them add up to about 5 s. */
    private static final int ATTEMPTS = 10;

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    private static final boolean MAC = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");

    /**
     * Whether a folder, its attributes read without following links, leads somewhere else:
     * a Windows junction or mounted drive, which Java walks into as a folder. Windows marks
     * other folders as reparse points too (OneDrive's, for one) that are where they seem;
     * those are walked as folders.
     */
    public static boolean redirects(Path dir, BasicFileAttributes attrs) {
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
     * Whether to go through a symbolic link (or junction) that a ">" rule names: what it
     * leads to exists and is a file, or a folder that neither holds the link nor holds a
     * folder in seen (the real paths of the root and of each folder gone through, which this
     * adds to), so a loop of links is never walked and no folder is walked twice.
     */
    public static boolean followable(Path link, java.util.Set<Path> seen) {
        return whyNotFollowed(link, seen) == null;
    }

    /** As followable, but why not (null: followable, and its folder added to seen). */
    public static String whyNotFollowed(Path link, java.util.Set<Path> seen) {
        try {
            Path target = link.toRealPath();
            if (!Files.isDirectory(target)) {
                return null;  // a file: no loop, and other links may lead to its folder
            }
            Path parent = link.toAbsolutePath().getParent();
            if (parent != null && parent.toRealPath().startsWith(target)) {
                return "leads to a folder holding it";
            }
            for (Path s : seen) {
                if (s.startsWith(target)) {
                    return "leads to a folder holding one already backed up";
                }
            }
            seen.add(target);
            return null;
        } catch (IOException | SecurityException e) {
            return "leads nowhere (" + e + ")";
        }
    }

    /** A new set for followable, holding the root's real path. */
    public static java.util.Set<Path> seenFrom(Path root) {
        java.util.Set<Path> seen = new java.util.HashSet<>();
        try {
            seen.add(root.toRealPath());
        } catch (IOException e) {
            seen.add(root.toAbsolutePath().normalize());
        }
        return seen;
    }

    /**
     * As walkFileTree, but a root that is itself a symbolic link to a folder is walked as that
     * folder, not visited as a link: the folder asked for, such as the game folder of an
     * instance Prism Launcher copied with symbolic links.
     */
    public static void walkRoot(Path root, java.nio.file.FileVisitor<Path> visitor) throws IOException {
        if (Files.isSymbolicLink(root) && Files.isDirectory(root)) {
            walkThrough(root, visitor);
        } else {
            Files.walkFileTree(root, visitor);
        }
    }

    /**
     * Walks the folder a symbolic link leads to through the link's own path, so every path
     * stays under it, as walkFileTree walks a folder (it visits a link as a file).
     */
    public static void walkThrough(Path link, java.nio.file.FileVisitor<Path> visitor) throws IOException {
        FileVisitResult start = visitor.preVisitDirectory(link, Files.readAttributes(link, BasicFileAttributes.class));
        if (start != FileVisitResult.CONTINUE) {
            return;
        }
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(link)) {
            for (Path child : stream) {
                children.add(child);
            }
        } catch (IOException e) {
            visitor.visitFileFailed(link, e);
            return;
        }
        children.sort(null);
        for (Path child : children) {
            Files.walkFileTree(child, visitor);
        }
        visitor.postVisitDirectory(link, null);
    }

    /** Whether a path is a folder walked as one: not a link, junction or mounted drive. */
    public static boolean isRealDirectory(Path p) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isDirectory() && !redirects(p, attrs);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Whether a path, its attributes read without following links, is read as a file:
     * regular files, and on Windows the files Java calls neither regular nor links because
     * they are reparse points (OneDrive's files, deduplicated files). Elsewhere what is
     * neither is a device, pipe or socket, never read.
     */
    public static boolean isFile(BasicFileAttributes attrs) {
        return attrs.isRegularFile() || (WINDOWS && attrs.isOther() && !attrs.isDirectory() && !attrs.isSymbolicLink());
    }

    /**
     * Deletes a file or directory tree, retrying. Other programs can briefly get in the way:
     * on Windows, antivirus, search indexing or sync tools hold files open; on macOS,
     * Finder writes a new .DS_Store into a folder that is open in a window; on network
     * file systems, files still open elsewhere linger as .nfs* files.
     */
    public static void deleteWithRetries(Path path) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try {
                deleteTree(path);
                return;
            } catch (NoSuchFileException e) {
                return;
            } catch (IOException e) {
                last = e;
                pause(attempt, e);
            }
        }
        throw last;
    }

    /**
     * Moves (renames) a file or directory, atomically when possible, retrying while another
     * program holds a file inside it open (Windows refuses such renames). A folder going to
     * another drive (a backup store set elsewhere) cannot be renamed there: it is copied
     * instead, then deleted.
     */
    public static Path moveWithRetries(Path from, Path to) throws IOException {
        Files.createDirectories(to.toAbsolutePath().getParent());
        IOException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try {
                try {
                    return Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    return Files.move(from, to);
                }
            } catch (NoSuchFileException | java.nio.file.FileAlreadyExistsException e) {
                throw e;
            } catch (java.nio.file.DirectoryNotEmptyException e) {
                // What Java throws for a folder that can only be moved by copying it.
                if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
                    throw e;
                }
                return copyThenDelete(from, to);
            } catch (IOException e) {
                last = e;
                pause(attempt, e);
            }
        }
        throw last;
    }

    /**
     * Replaces target with the finished file tmp, atomically when possible, retrying while
     * another program has target open (Windows refuses to replace a file that a reader, a
     * virus scanner or an indexer holds without delete sharing).
     */
    public static void replaceWithRetries(Path tmp, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (NoSuchFileException e) {
                throw e;
            } catch (IOException e) {
                last = e;
                pause(attempt, e);
            }
        }
        throw last;
    }

    /**
     * Makes what was written to a file, or the names in a folder, survive a power cut: written
     * to the disk for good, not only to a cache (FileChannel.force; on macOS F_FULLFSYNC from
     * Java 9 on). A folder only where the system lets a program open one (not Windows, whose
     * renames reach the disk with the file system's journal).
     */
    public static void force(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(path, StandardOpenOption.READ)) {
                ch.force(true);
            } catch (IOException e) {
                // Windows
            }
            return;
        }
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(path, StandardOpenOption.WRITE)) {
            ch.force(true);
        } catch (java.nio.file.AccessDeniedException e) {
            // A read-only file: macOS and Linux force it through a read channel too.
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(path, StandardOpenOption.READ)) {
                ch.force(true);
            } catch (IOException notHere) {
                // Windows, which forces only a file it may write
            }
        }
    }

    /**
     * force for every file and folder under root (links are left as they are). On macOS each
     * file only goes to the drive (a plain fsync) and one drive flush at the end puts them all
     * on it for good: F_FULLFSYNC flushes the whole drive, and per file it waits on whatever
     * else the disk has pending (3,370 files: 19 s against 0.16 s).
     */
    public static void forceTree(Path root) throws IOException {
        Path[] last = new Path[1];
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile()) {
                    if (MAC) {
                        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(file.toFile(), "r")) {
                            f.getFD().sync();
                        }
                        last[0] = file;
                    } else {
                        force(file);
                    }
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
        if (last[0] != null) {
            force(last[0]);
        }
    }

    /**
     * replaceWithRetries for a store's files: tmp is on the disk for good before it replaces
     * target, and so is the new name, so after a power cut target is either the old file or
     * the whole new one, and what the database committed before can rely on it.
     */
    public static void replaceDurably(Path tmp, Path target) throws IOException {
        force(tmp);
        replaceWithRetries(tmp, target);
        force(target.toAbsolutePath().getParent());
    }

    /**
     * Moves a folder by copying: in full beside the target first, renamed into place once
     * complete and on the disk for good (a power cut must not take both), and only then is the
     * original deleted. A failed copy leaves the original as it was and no partial target.
     */
    static Path copyThenDelete(Path from, Path to) throws IOException {
        Path partial = to.resolveSibling(to.getFileName() + ".dragonbackup-moving");
        deleteWithRetries(partial);
        try {
            copyTree(from, partial);
            forceTree(partial);  // on the disk for good before the original goes
            Files.move(partial, to, StandardCopyOption.ATOMIC_MOVE);
            force(to.toAbsolutePath().getParent());
        } catch (IOException e) {
            try {
                deleteWithRetries(partial);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        deleteWithRetries(from);
        return to;
    }

    private static void copyTree(final Path source, final Path dest) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dest.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, dest.resolve(source.relativize(file).toString()),
                        StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** FileStore types of filesystems reached through a network (Linux, macOS; lower case). */
    private static final java.util.Set<String> NETWORK_TYPES = new java.util.HashSet<>(java.util.Arrays.asList(
            "cifs", "smb3", "smbfs", "nfs", "nfs4", "afpfs", "webdav", "davfs", "9p", "ncpfs",
            "fuse.sshfs", "sshfs", "macfuse", "osxfuse", "fuse.rclone"));

    /** Whether a filesystem type names one reached through a network. */
    public static boolean isNetworkType(String type) {
        return type != null && NETWORK_TYPES.contains(type.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Whether path (or the nearest folder of it that exists) is on a network filesystem: by
     * its filesystem's type, or on Windows a path through a share (\\server\share; a drive
     * letter mapped to a share is not told apart).
     */
    public static boolean onNetworkFilesystem(Path path) {
        Path p = path.toAbsolutePath();
        while (p != null && !Files.exists(p)) {
            p = p.getParent();
        }
        if (p == null) {
            return false;
        }
        if (WINDOWS && p.getRoot() != null && p.getRoot().toString().startsWith("\\\\")) {
            return true;
        }
        try {
            return isNetworkType(Files.getFileStore(p).type());
        } catch (IOException e) {
            return false;
        }
    }

    /** A read that may throw IOException. */
    public interface Read<T> {
        T run() throws IOException;
    }

    /**
     * read, again while it times out or reads a file short: a sync tool's file (OneDrive's
     * on macOS, seen 2026-11-19: online-only ones while they download, others while they
     * upload) can time out, or end before its length, and read whole a while later. Still so
     * after READ_RETRY_SECONDS, it throws Unavailable, which stops a backup.
     */
    public static <T> T readWithRetries(Read<T> read) throws IOException {
        long start = System.nanoTime();
        for (int attempt = 1; ; attempt++) {
            try {
                return read.run();
            } catch (IOException e) {
                boolean again = e instanceof ShortRead || (e.getMessage() != null && e.getMessage().contains("timed out"));
                if (!again) {
                    throw e;
                }
                long waited = (System.nanoTime() - start) / 1_000_000_000L;
                if (waited >= READ_RETRY_SECONDS) {
                    throw new Unavailable(e, attempt, waited);
                }
                // OneDrive refuses at once, in bursts (seen up to most of a minute after many
                // files were made online-only), so trying again costs little: 1 s, 2 s, ... 10 s
                // apart, for up to READ_RETRY_SECONDS.
                try {
                    Thread.sleep(1000L * Math.min(attempt, 10));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** How long readWithRetries goes on before the file counts as unavailable (a property for tests). */
    static final int READ_RETRY_SECONDS = Integer.getInteger("dragonbackup.readRetrySeconds", 300);

    /**
     * A file that kept timing out or reading short through readWithRetries: there, but not to
     * be read now (a sync tool's online-only file that does not download), unlike a damaged one.
     */
    public static final class Unavailable extends IOException {
        Unavailable(IOException last, int attempts, long seconds) {
            super(last.getMessage() + ", " + attempts + " times over " + seconds
                    + " s (a file of a sync tool that did not download? check the connection)", last);
        }
    }

    /** A file read to its end before its length, which did not change meanwhile. */
    public static final class ShortRead extends IOException {
        ShortRead(Path path, long read, long size) {
            super(path.getFileName() + ": read " + read + " of its " + size + " bytes");
        }
    }

    /** Files.readAllBytes through readWithRetries; a file read short is read again. */
    public static byte[] readAllBytes(Path path) throws IOException {
        return readWithRetries(() -> {
            long size = Files.size(path);
            byte[] data = Files.readAllBytes(path);
            if (data.length < size && Files.size(path) == size) {
                throw new ShortRead(path, data.length, size);
            }
            return data;
        });
    }

    private static void pause(int attempt, IOException cause) throws IOException {
        try {
            Thread.sleep(100L * (attempt + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw cause;
        }
    }

    public static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                makeWritable(path);  // never through a link, which would change what it leads to
            }
            Files.deleteIfExists(path);
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (redirects(dir, attrs)) {
                    Files.deleteIfExists(dir);  // the junction itself, never what it leads to
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile()) {
                    makeWritable(file);
                }
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void makeWritable(Path file) {
        try {
            java.io.File f = file.toFile();
            if (!f.canWrite()) {
                f.setWritable(true);
            }
        } catch (RuntimeException ignored) {
            // best effort
        }
    }

    public static long treeSize(Path root) {
        final long[] total = {0};
        try {
            if (Files.isRegularFile(root, LinkOption.NOFOLLOW_LINKS)) {
                return Files.size(root);
            }
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || redirects(root, Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS))) {
                return 0;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return (ScanPolicy.warnsAgainstSharing(dir) || redirects(dir, attrs)) && !dir.equals(root)
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        total[0] += attrs.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // partial total
        }
        return total[0];
    }

    /** Whether reading a file fails (no permission, held by another program), after a copy of it failed. */
    private static boolean cannotRead(Path file) {
        byte[] buf = new byte[1 << 16];
        try (InputStream in = Files.newInputStream(file)) {
            while (in.read(buf) > 0) {
                // to the end: a program may hold a part of it
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * Copies the files a policy includes; link=true hard-links when
     * possible. Links are copied as links, except those its ">" rules go through (as
     * SourceScan does), whose folder or file is copied in their place.
     */
    public static long[] copyFiltered(Path source, Path dest, ScanPolicy policy, boolean link) throws IOException {
        return copyFiltered(source, dest, policy, link, null);
    }

    /** As above, leaving out the files skip names (paths relative to source, as backups key them). */
    public static long[] copyFiltered(Path source, Path dest, ScanPolicy policy, boolean link,
                                      java.util.function.Predicate<String> skip) throws IOException {
        return copyFiltered(source, dest, policy, link, skip, null, null);
    }

    /**
     * As above. unreadable (if not null) gets the files that cannot be read (path, why) instead
     * of the copy failing at the first; room (if not null) is looked at after each file, so the
     * copy stops before it leaves less free than that keeps.
     */
    public static long[] copyFiltered(Path source, Path dest, ScanPolicy policy, boolean link, java.util.function.Predicate<String> skip,
                                      java.util.Map<String, IOException> unreadable, SpaceGuard room) throws IOException {
        ScanPolicy.Compiled compiled = policy.compile(source);
        boolean canPrune = compiled.canPrune();
        long[] stats = {0, 0};
        Files.createDirectories(dest);
        List<Path> all = new ArrayList<>();
        java.util.Set<Path> followed = new java.util.HashSet<>();
        java.util.Set<Path> seen = compiled.hasFollows() ? seenFrom(source) : null;
        walkRoot(source, new SimpleFileVisitor<Path>() {
            private boolean follow(Path p) {
                if (seen != null && compiled.follows(SourceScan.relative(source, p)) && followable(p, seen)) {
                    followed.add(p);
                    return true;
                }
                return false;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(source)) {
                    return FileVisitResult.CONTINUE;
                }
                if ((canPrune || ScanPolicy.warnsAgainstSharing(dir)) && compiled.excludes(SourceScan.relative(source, dir) + "/")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                all.add(dir);
                return redirects(dir, attrs) && !follow(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() && follow(file) && Files.isDirectory(file)) {
                    walkThrough(file, this);  // adds the link itself as a folder, then what is in it
                    return FileVisitResult.CONTINUE;
                }
                all.add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path p : all) {
            BasicFileAttributes attrs;
            try {
                attrs = followed.contains(p) ? Files.readAttributes(p, BasicFileAttributes.class)
                        : Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                continue;  // deleted since the walk: the running game (or a player) removed it
            }
            boolean dir = attrs.isDirectory() && !redirects(p, attrs);
            String rel = SourceScan.relative(source, p);
            if (compiled.excludes(dir ? rel + "/" : rel)) {
                continue;
            }
            Path target = dest.resolve(rel);
            if (dir) {
                Files.createDirectories(target);
                continue;
            }
            if (attrs.isSymbolicLink() || attrs.isDirectory()) {
                // A link or junction: the link itself, as backups keep it, not what it leads to.
                Files.createDirectories(target.getParent());
                try {
                    Files.createSymbolicLink(target, attrs.isSymbolicLink() ? Files.readSymbolicLink(p) : p.toRealPath());
                } catch (IOException | UnsupportedOperationException | SecurityException e) {
                    // Windows makes links only in developer mode or for an administrator
                }
                continue;
            }
            if (!isFile(attrs) || skip != null && !followed.contains(p) && attrs.isRegularFile() && skip.test(rel)) {
                continue;
            }
            Files.createDirectories(target.getParent());
            boolean linked = false;
            if (link) {
                try {
                    Files.createLink(target, followed.contains(p) ? p.toRealPath() : p);
                    linked = true;
                } catch (IOException | UnsupportedOperationException e) {
                    linked = false;
                }
            }
            if (!linked) {
                try {
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                } catch (NoSuchFileException e) {
                    if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                        throw e;
                    }
                    continue;  // deleted while being copied
                } catch (IOException e) {
                    if (unreadable == null || !cannotRead(p)) {
                        throw e;
                    }
                    Files.deleteIfExists(target);  // what of it was copied
                    unreadable.put(rel, e);
                    continue;
                }
                if (room != null) {
                    room.check();
                }
            }
            stats[0]++;
            try {
                stats[1] += Files.size(p);
            } catch (IOException ignored) {
                // size is informational
            }
        }
        return stats;
    }

    public static void writeJsonAtomic(Path path, Object value) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.write(tmp, Json.write(value, true).getBytes(StandardCharsets.UTF_8));
        replaceWithRetries(tmp, path);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> readJsonObject(Path path) throws IOException {
        return Json.parseObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
    }

    public static List<Path> children(Path dir) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                out.add(p);
            }
        } catch (IOException ignored) {
            // empty
        }
        out.sort(null);
        return out;
    }

    public static String formatBytes(long size) {
        if (size < 1024) {
            return size + " B";
        }
        if (size < 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KiB", size / 1024.0);
        }
        if (size < 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f MiB", size / 1024.0 / 1024);
        }
        return String.format(java.util.Locale.ROOT, "%.2f GiB", size / 1024.0 / 1024 / 1024);
    }

    public static String sanitizeStoreName(String name) {
        StringBuilder sb = new StringBuilder();
        for (char c : name.trim().toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.' ? c : '_');
        }
        return sb.length() == 0 ? "environment" : sb.toString();
    }
}
