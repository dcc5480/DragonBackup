package io.github.dcc5480.dragonbackup.core.util;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Keeps some space free on the disk a backup writes to, so that a backup never fills it:
 * the game (and everything else on that disk) still has room to save. The reserve is
 * 1 GB or a tenth of what is backed up, whichever is more. A backup checks it before it
 * starts and as it writes (at most every CHECK_NANOS), and stops once less is left, with no
 * snapshot made (what it had written is replaced by the next backup's).
 */
public final class SpaceGuard {
    public static final long MIN_RESERVE = 1_000_000_000L;
    private static final long CHECK_NANOS = 20_000_000L;  // a few MB written at most between looks

    private final Path place;
    private final long reserve;
    private final boolean automatic;
    private long lastCheck;

    /** automatic: the reserve is reserveFor what is backed up (as the message says). */
    public SpaceGuard(Path place, long reserve, boolean automatic) {
        this.place = place;
        this.reserve = reserve;
        this.automatic = automatic;
    }

    /** The space to keep free when backing up sourceBytes. */
    public static long reserveFor(long sourceBytes) {
        return Math.max(MIN_RESERVE, sourceBytes / 10);
    }

    public long reserve() {
        return reserve;
    }

    /** Throws LowSpace if less than the reserve is free (looked at once in CHECK_NANOS at most). */
    public void check() {
        long now = System.nanoTime();
        if (lastCheck != 0 && now - lastCheck < CHECK_NANOS) {
            return;
        }
        lastCheck = now;
        checkNow();
    }

    /** Throws LowSpace if less than the reserve is free. */
    public void checkNow() {
        long free = DiskFull.usable(place);
        if (free >= 0 && free < reserve) {
            throw new LowSpace(message(place, free, reserve, automatic));
        }
    }

    /** What a backup stopped for want of space says. */
    static String message(Path place, long free, long reserve, boolean automatic) {
        return "Only " + mb(free) + " is free on the disk holding " + place + ", and backups keep at least " + mb(reserve)
                + " free there" + (automatic ? " (1 GB, or a tenth of what is backed up if more)" : "")
                + " so the game and other programs can still save: nothing was backed up. Free some space there, or keep"
                + " backups on a drive with more room.";
    }

    static String mb(long bytes) {
        return bytes >= 10_000_000_000L ? String.format(Locale.ROOT, "%.1f GB", bytes / 1e9) : (bytes / 1_000_000) + " MB";
    }

    /** A backup stopped before it left less than the reserve free. */
    public static final class LowSpace extends RuntimeException {
        public LowSpace(String message) {
            super(message);
        }
    }
}
