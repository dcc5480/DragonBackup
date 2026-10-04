package io.github.dcc5480.dragonbackup;

/**
 * Singleplayer world restores without closing the game. Shared state; each loader's
 * client code calls {@link #takeLeaveRequest} and {@link #takeWorldToReopen} every client
 * tick and performs the actions itself.
 *
 * <ol>
 *   <li>The restore task prepares the restored world, then the platform calls
 *       {@link #requestLeave}.</li>
 *   <li>On the next client tick the client leaves the world to the title screen, as the
 *       pause menu's "Save and Quit to Title" does.</li>
 *   <li>When the integrated server has finished shutting down, while the client still
 *       shows the saving screen, {@link BackupProcess#onServerShutdownComplete} swaps the
 *       restored world into place and calls {@link #swapFinished}.</li>
 *   <li>Once the title screen is showing, the restored world is opened again (config
 *       {@code reopenWorldAfterRestore}).</li>
 * </ol>
 */
public final class SingleplayerRestoreFlow {
    private static volatile boolean leaveRequested;
    private static volatile boolean swapPending;
    private static volatile boolean swapSucceeded;
    private static volatile String reopenWorldFolder;

    private SingleplayerRestoreFlow() {
    }

    /** Asks the client to leave the current world; {@code worldFolder} is reopened if {@code reopen}. */
    public static void requestLeave(String worldFolder, boolean reopen) {
        reopenWorldFolder = reopen ? worldFolder : null;
        swapSucceeded = false;
        swapPending = true;
        leaveRequested = true;
    }

    /** Called after the integrated server stopped, whether or not a swap ran. */
    static void swapFinished(boolean succeeded) {
        swapSucceeded = succeeded;
        swapPending = false;
    }

    /** Client tick: true once after {@link #requestLeave}; the client then leaves its world. */
    public static boolean takeLeaveRequest() {
        if (!leaveRequested) {
            return false;
        }
        leaveRequested = false;
        return true;
    }

    /**
     * Client tick, while the title screen is showing: the world folder to open again once
     * the swap has finished, or null. Returns a folder at most once.
     */
    public static String takeWorldToReopen() {
        String folder = reopenWorldFolder;
        if (folder == null || swapPending) {
            return null;
        }
        reopenWorldFolder = null;
        if (!swapSucceeded) {
            Log.warn("Not reopening {}: the restore swap did not complete", folder);
            return null;
        }
        Log.info("Opening the restored world {}", folder);
        return folder;
    }
}
