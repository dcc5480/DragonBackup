package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;

/**
 * Copies a world folder in Java: for Windows backups, and for moving a folder to another
 * drive (BackupProcess.moveByCopying). A running game holds an OS lock on the world's
 * session.lock, and Windows locks are mandatory: reading the file fails, which stops xcopy
 * part way. session.lock is skipped here (backups leave it out anyway); Files.copy uses the
 * system's CopyFileEx, so the copy is as fast as xcopy's.
 */
final class TreeCopy {
    private TreeCopy() {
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
        return copy(source, dest, canceller, true);
    }

    /** Copies everything in {@code source} into {@code dest}, session.lock included (a closed world). */
    static void copyAll(Path source, Path dest) throws IOException {
        copy(source, dest, null, false);
    }

    private static boolean copy(final Path source, final Path dest, final BackupProcess.Canceller canceller,
                                final boolean skipLock) throws IOException {
        final boolean[] stopped = {false};
        Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (canceller != null && canceller.cancelled()) {
                    stopped[0] = true;
                    return FileVisitResult.TERMINATE;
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
        return !stopped[0];
    }
}
