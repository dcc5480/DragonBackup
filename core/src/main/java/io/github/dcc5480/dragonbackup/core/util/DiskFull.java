package io.github.dcc5480.dragonbackup.core.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Says "the disk is full" when that is what an error means: SQLite reports SQLITE_FULL, or
 * an I/O error (SQLITE_IOERR, a failed shared-memory resize) or a database it cannot open
 * (SQLITE_CANTOPEN, its log file not made) when little space is left; Java
 * reports the system's own words ("No space left on device", Windows' "There is not enough
 * space on the disk"). Otherwise the error's own message, unchanged.
 */
public final class DiskFull {
    /** Below this much free space, an I/O error from SQLite is taken for a full disk. */
    static final long LOW_SPACE = 64L << 20;

    private DiskFull() {
    }

    /** The error's message, led by what is full and how much is left when the disk is full. */
    public static String message(Throwable error, Path... places) {
        String own = String.valueOf(error.getMessage());
        Path full = fullPlace(error, places);
        if (full == null) {
            return own;
        }
        long free = usable(full);
        return "The disk holding " + full + " is full" + (free >= 0 ? " (" + mb(free) + " free)" : "")
                + ": free some space there, or keep this on a drive with more room. (" + own + ")";
    }

    /** Whether error means that the disk holding one of places is full. */
    public static boolean means(Throwable error, Path... places) {
        return fullPlace(error, places) != null;
    }

    /** The first of places on a full disk if error means a full disk, else null. */
    static Path fullPlace(Throwable error, Path... places) {
        boolean sure = false;
        boolean ioError = false;
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String m = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            sure |= m.contains("sqlite_full") || m.contains("database or disk is full") || m.contains("no space left on device")
                    || m.contains("not enough space on the disk") || m.contains("disk full");
            ioError |= m.contains("sqlite_ioerr") || m.contains("disk i/o error") || m.contains("sqlite_cantopen");
        }
        if (!sure && !ioError) {
            return null;
        }
        Path lowest = null;
        long lowestFree = Long.MAX_VALUE;
        for (Path p : places) {
            long free = p == null ? -1 : usable(p);
            if (free >= 0 && free < lowestFree) {
                lowest = p;
                lowestFree = free;
            }
        }
        if (sure) {
            return lowest != null ? lowest : places.length > 0 && places[0] != null ? places[0] : null;
        }
        return lowestFree < LOW_SPACE ? lowest : null;
    }

    /** Usable bytes on the file system holding path (or its nearest existing parent), -1 if unknown. */
    static long usable(Path path) {
        Path p = path.toAbsolutePath();
        while (p != null && !Files.exists(p)) {
            p = p.getParent();
        }
        try {
            return p == null ? -1 : Files.getFileStore(p).getUsableSpace();
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    private static String mb(long bytes) {
        return bytes < (10L << 20) ? String.format(Locale.ROOT, "%.1f MB", bytes / 1e6) : (bytes / 1_000_000) + " MB";
    }
}
