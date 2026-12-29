package io.github.dcc5480.dragonbackup.core.util;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Keeps some space free on the disk a backup writes to, so that a backup never fills it:
 * the game (and everything else on that disk) still has room to save. The reserve is
 * 1 GB or a tenth of what is backed up, whichever is more. A backup checks it before it
 * starts and as it writes (at most every CHECK_NANOS), and stops once less is left, with no
 * snapshot made (what it had written is replaced by the next backup's). Restores keep the
 * same reserve on the disk they write to ({@link #forRestore}), counting what they restore.
 */
public final class SpaceGuard {
    public static final long MIN_RESERVE = 1_000_000_000L;
    // A few MB written at most between looks; but the system counts data in its write cache as
    // written only later, so on a fast disk the reserve can be undershot by some tens of MB
    // (21 MB on an SSD): nothing with the 1 GB default, tools/full_disk.py allows 40 MB.
    private static final long CHECK_NANOS = 20_000_000L;

    private final Path place;
    private final long reserve;
    private final boolean automatic;
    private boolean restore;
    private boolean mirror;
    private long lastCheck;

    /** automatic: the reserve is reserveFor what is backed up (as the message says). */
    public SpaceGuard(Path place, long reserve, boolean automatic) {
        this.place = place;
        this.reserve = reserve;
        this.automatic = automatic;
    }

    /** A restore's guard: its messages speak of restores (automatic: reserveFor what is restored). */
    public static SpaceGuard forRestore(Path place, long reserve, boolean automatic) {
        SpaceGuard guard = new SpaceGuard(place, reserve, automatic);
        guard.restore = true;
        return guard;
    }

    /** A mirror sync's guard, on the mirror's drive: its messages speak of mirrors. */
    public static SpaceGuard forMirror(Path place, long reserve, boolean automatic) {
        SpaceGuard guard = new SpaceGuard(place, reserve, automatic);
        guard.mirror = true;
        return guard;
    }

    /** The space to keep free when backing up (or restoring) sourceBytes. */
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
            throw new LowSpace(restore ? restoreMessage(place, free, -1, reserve, automatic)
                    : mirror ? mirrorMessage(place, free, -1, reserve, automatic) : message(place, free, reserve, automatic));
        }
    }

    /** Before a restore, or a new mirror: throws LowSpace unless writing bytes there still leaves the reserve free. */
    public void checkRoomFor(long bytes) {
        long free = DiskFull.usable(place);
        if (free >= 0 && free - bytes < reserve) {
            throw new LowSpace(mirror ? mirrorMessage(place, free, bytes, reserve, automatic) : restoreMessage(place, free, bytes, reserve, automatic));
        }
    }

    /** What a backup stopped for want of space says. */
    static String message(Path place, long free, long reserve, boolean automatic) {
        return "Only " + mb(free) + " is free on the disk holding " + place + ", and backups keep at least " + mb(reserve)
                + " free there" + (automatic ? " (1 GB, or a tenth of what is backed up if more)" : "")
                + " so the game and other programs can still save: nothing was backed up. Free some space there, or keep"
                + " backups on a drive with more room.";
    }

    /** What a restore refused (bytes: what it writes; -1: it stopped part way) says. */
    static String restoreMessage(Path place, long free, long bytes, long reserve, boolean automatic) {
        return "Only " + mb(free) + " is free on the disk holding " + place + (bytes > 0 ? ", the restore writes " + mb(bytes) + " there," : ",")
                + " and restores keep at least " + mb(reserve) + " free there" + (automatic ? " (1 GB, or a tenth of what is restored if more)" : "")
                + " so the game and other programs can still save: " + (bytes >= 0 ? "nothing was restored." : "the restore was stopped part way.")
                + " Free some space there, or restore to a drive with more room.";
    }

    /** Why a mirror was not made (bytes: what it takes) or brought up to date (-1). */
    static String mirrorMessage(Path place, long free, long bytes, long reserve, boolean automatic) {
        return "Only " + mb(free) + " is free on the disk holding " + place + (bytes > 0 ? ", the mirror takes " + mb(bytes) + "," : ",")
                + " and mirrors keep at least " + mb(reserve) + " free there" + (automatic ? " (1 GB, or a tenth of what is backed up if more)" : "")
                + " so the game and other programs can still save. Free some space there, or put the mirror on a drive with more room.";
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
