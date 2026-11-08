package io.github.dcc5480.dragonbackup;

/**
 * Singleplayer world restores without closing the game. Shared state; each loader's
 * client code calls {@link #takeLeaveRequest}, {@link #screenText} and
 * {@link #takeWorldToReopen} every client tick and performs the actions itself.
 *
 * <ol>
 *   <li>The restore task prepares the restored world, then the platform calls
 *       {@link #requestLeave}.</li>
 *   <li>On the next client tick the client leaves the world, as the pause menu's "Save and
 *       Quit to Title" does, but to a screen saying the world is being restored (no buttons:
 *       nothing on the title screen may open a world or quit meanwhile).</li>
 *   <li>When the integrated server has finished shutting down, while the client still
 *       shows the saving screen, {@link BackupProcess#onServerShutdownComplete} swaps the
 *       restored world into place and calls {@link #swapFinished}. If Windows still finds
 *       the world in use, the swap is tried again for a few seconds, and then the game
 *       closes ({@link #closing}) so that a helper swaps it in once the game has exited.</li>
 *   <li>The restored world is opened again (config {@code reopenWorldAfterRestore}), or the
 *       title screen comes back; after a failed swap, the screen first says so for a while.</li>
 * </ol>
 */
public final class SingleplayerRestoreFlow {
    // Short: the game's message screen shows one line, cut off at the window's edges.
    static final String RESTORING = "Restoring the world...";
    static final String FAILED = "Restore failed, world unchanged: see the game log";
    /** How long a failure stays on the screen before the title screen comes back. */
    private static final long FAILURE_SHOWN_MS = 8000L;

    private static volatile boolean leaveRequested;
    private static volatile boolean waiting;
    private static volatile boolean swapPending;
    private static volatile boolean swapSucceeded;
    private static volatile String reopenWorldFolder;
    private static volatile String text = RESTORING;
    private static volatile boolean textChanged;
    private static volatile long failedAt;

    private SingleplayerRestoreFlow() {
    }

    /** Asks the client to leave the current world; {@code worldFolder} is reopened if {@code reopen}. */
    public static void requestLeave(String worldFolder, boolean reopen) {
        reopenWorldFolder = reopen ? worldFolder : null;
        swapSucceeded = false;
        swapPending = true;
        failedAt = 0L;
        setText(RESTORING);
        waiting = true;
        leaveRequested = true;
    }

    /** Called after the integrated server stopped, whether or not a swap ran. */
    static void swapFinished(boolean succeeded) {
        swapSucceeded = succeeded;
        if (!succeeded && waiting) {
            failedAt = System.currentTimeMillis();
            setText(FAILED);
        }
        swapPending = false;
    }

    /** The world is still in use and the game closes to finish the restore: the screen says so until it does. */
    static void closing(String message) {
        setText(message);
    }

    private static void setText(String message) {
        text = message;
        textChanged = true;
    }

    /** Client tick: true once after {@link #requestLeave}; the client then leaves its world. */
    public static boolean takeLeaveRequest() {
        if (!leaveRequested) {
            return false;
        }
        leaveRequested = false;
        return true;
    }

    /** Client tick, out of a world: whether a restore keeps its screen up (or is about to reopen the world). */
    public static boolean waiting() {
        return waiting;
    }

    /**
     * Client tick, out of a world while {@link #waiting}: the text the restore screen should
     * show if it has to be shown (again), or null. It has to when the text changed, and when
     * the game put up the title screen of its own accord ({@code atTitle}).
     */
    public static String screenText(boolean atTitle) {
        if (!waiting || !(textChanged || atTitle)) {
            return null;
        }
        textChanged = false;
        return text;
    }

    /**
     * While {@link #waiting}, out of a world, the game is about to put up its title screen of
     * its own accord (a loader's screen-opening event): the restore screen's text to show in
     * its place, or null to let it.
     */
    public static String textInsteadOfTitle() {
        if (!waiting) {
            return null;
        }
        textChanged = false;
        return text;
    }

    /**
     * Client tick, out of a world while {@link #waiting}: the world folder to open again
     * once the swap has finished, or null. Once this has returned null after the swap (no
     * reopening, or a failure shown long enough), {@link #waiting} is false and the client
     * shows the title screen. Returns a folder at most once.
     */
    public static String takeWorldToReopen() {
        if (!waiting || swapPending || (failedAt != 0L && System.currentTimeMillis() - failedAt < FAILURE_SHOWN_MS)) {
            return null;
        }
        String folder = reopenWorldFolder;
        reopenWorldFolder = null;
        waiting = false;
        if (folder == null) {
            return null;
        }
        if (!swapSucceeded) {
            Log.warn("Not reopening {}: the restore swap did not complete", folder);
            return null;
        }
        Log.info("Opening the restored world {}", folder);
        return folder;
    }
}
