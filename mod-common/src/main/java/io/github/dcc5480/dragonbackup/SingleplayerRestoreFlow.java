package io.github.dcc5480.dragonbackup;

/**
 * Singleplayer world restores without closing the game. Shared state; each loader's
 * client code calls {@link #takeLeaveRequest}, {@link #screenText} and
 * {@link #takeWorldToReopen} every client tick and performs the actions itself.
 *
 * <ol>
 *   <li>From the moment the restore starts, its screen covers the world ({@link #coversWorld}),
 *       with the progress and a Cancel button: nothing done in the world meanwhile would be
 *       kept. The screen pauses the game: from 1.14 on, the paused server still runs the
 *       mod's tasks; before, it would not, so there the server thread runs those tasks and
 *       nothing else until the restore ends or leaves the world ({@link ServerHold}).</li>
 *   <li>The restore task prepares the restored world, then the platform calls
 *       {@link #requestLeave}.</li>
 *   <li>On the next client tick the client leaves the world, as the pause menu's "Save and
 *       Quit to Title" does, but to the restore screen (no buttons: nothing on the title
 *       screen may open a world or quit meanwhile). Until the integrated server has saved and
 *       stopped, the game draws one frame and nothing else: its own saving screen saying
 *       {@link #LEAVING} (Forge 1.7.10-1.12.2: their loading screen, with the restore's title
 *       and {@link #SAVING_FIRST}).</li>
 *   <li>When the integrated server has finished shutting down,
 *       {@link BackupProcess#onServerShutdownComplete} swaps the restored world into place on
 *       a thread of its own, the game drawing the restore screen meanwhile
 *       ({@link #SWAPPING}, "(please wait)" after {@link #PLEASE_WAIT_AFTER_MS}), and calls
 *       {@link #swapFinished}. If Windows still finds the world in use, the swap is tried
 *       again for a few seconds, and then the game closes ({@link #closing}) so that a helper
 *       swaps it in once the game has exited.</li>
 *   <li>The restored world is opened again (config {@code reopenWorldAfterRestore}), or the
 *       title screen comes back; after a failed swap, the screen first says so for a while.</li>
 *   <li>If the reopened world is disconnected within a minute (where a loader reports it,
 *       {@link #reopenAfterDisconnect}), it is opened once more: some older mods handle their
 *       first packet before the game has made the player, and fail when that race is lost.</li>
 * </ol>
 */
public final class SingleplayerRestoreFlow {
    // Short: the game's message screen shows one line, cut off at the window's edges.
    static final String RESTORING = "Restoring the world...";
    static final String FAILED = "Restore failed, world unchanged: see the game log";
    /** Forge 1.7.10-1.12.2: the line under the title while the game waits for the integrated server to save and stop (drawn once: the game is waiting). */
    static final String SAVING_FIRST = "Saving the world first (please wait)";
    /**
     * From 1.14 on, the one line of the game's own saving screen while a restore leaves the world:
     * the game draws it, unchanged, until the integrated server has saved and stopped.
     */
    public static final String LEAVING = "Restoring the world: saving it first (please wait)";
    /** The line under the title while the restored world is swapped in. */
    static final String SWAPPING = "Putting the restored world in place";
    /** When a stage the screen keeps drawing adds "(please wait)". */
    static final long PLEASE_WAIT_AFTER_MS = 10_000L;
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
    /** What the restore does while the world is closed for it (the line under the title), or null; and since when. */
    private static volatile String stage;
    private static volatile long stageSince;
    /** Whether the stage's screen keeps being drawn, so that "(please wait)" can be added later. */
    private static volatile boolean stageLive;
    /** A restore is being prepared in the open world: its screen covers the world. */
    private static volatile boolean preparing;
    /** Cancels the restore being prepared (null: nothing to cancel). */
    private static volatile Runnable canceller;
    /** Whether the restore is prepared, and so can no longer be cancelled. */
    private static volatile java.util.function.BooleanSupplier committed;
    private static volatile boolean cancelling;
    /** The world a restore last reopened, and when: opened once more if disconnected soon after. */
    private static volatile String reopened;
    private static volatile long reopenedAt;
    /** Opening a reopened world again after a disconnect: the server stopping meanwhile is no failed swap. */
    private static volatile boolean reopeningAgain;
    static final long REOPEN_AGAIN_WITHIN_MS = 60_000L;

    private SingleplayerRestoreFlow() {
    }

    /** The restore task started in a singleplayer world: its screen covers the world until it closes or the restore ends. */
    static void preparing(Runnable cancel, java.util.function.BooleanSupplier isCommitted) {
        canceller = cancel;
        committed = isCommitted;
        cancelling = false;
        preparing = true;
    }

    /** The restore ended (failed, or cancelled) without the world closing for it: back to the world. */
    static void ended() {
        preparing = false;
        canceller = null;
    }

    /** Client tick, in a world: whether the restore screen should cover it. */
    public static boolean coversWorld() {
        return preparing && !waiting;
    }

    /** Whether the screen offers Cancel: the restore is still being prepared and not already being cancelled. */
    public static boolean cancellable() {
        java.util.function.BooleanSupplier isCommitted = committed;
        return preparing && !waiting && canceller != null && !cancelling && (isCommitted == null || !isCommitted.getAsBoolean());
    }

    /** The screen's Cancel button. */
    public static void cancel() {
        Runnable cancel = canceller;
        if (cancel != null && !cancelling) {
            cancelling = true;
            cancel.run();
        }
    }

    /** The restore's progress for the screen's bar, 0 to 1, or -1 when there is none to show. */
    public static double progress() {
        ProgressTracker tracker = ProgressTracker.current();
        return preparing && !waiting && tracker != null && tracker.isRestore() ? tracker.fraction() : -1;
    }

    /** The screen's title: what is happening as a whole. */
    public static String title() {
        if (preparing && !waiting) {
            return cancelling ? "Cancelling the restore..." : RESTORING;
        }
        return text;
    }

    /** The line under the title: "Backing up the world first: 42%, about 1 min left", or "" when there is none. */
    public static String detail() {
        if (waiting) {
            String current = stage;
            if (current == null) {
                return "";
            }
            return stageLive && System.currentTimeMillis() - stageSince >= PLEASE_WAIT_AFTER_MS ? current + " (please wait)" : current;
        }
        ProgressTracker tracker = ProgressTracker.current();
        if (!preparing || waiting || cancelling || tracker == null || !tracker.isRestore()) {
            return "";
        }
        String activity = tracker.activity();
        return Character.toUpperCase(activity.charAt(0)) + activity.substring(1) + ": " + tracker.describe();
    }

    /** Asks the client to leave the current world; {@code worldFolder} is reopened if {@code reopen}. */
    public static void requestLeave(String worldFolder, boolean reopen) {
        canceller = null;
        reopenWorldFolder = reopen ? worldFolder : null;
        swapSucceeded = false;
        swapPending = true;
        failedAt = 0L;
        setText(RESTORING);
        setStage(SAVING_FIRST, false);
        waiting = true;
        leaveRequested = true;
    }

    /** The integrated server stopped and the restored world is being swapped in (BackupProcess, on the swap's thread). */
    static void swapping() {
        Log.info("The world saved and closed {} ms after the restore asked to leave it", System.currentTimeMillis() - stageSince);
        setStage(SWAPPING, true);
    }

    private static void setStage(String text, boolean live) {
        stageSince = System.currentTimeMillis();
        stageLive = live;
        stage = text;
    }

    /** Called after the integrated server stopped, whether or not a swap ran. */
    static void swapFinished(boolean succeeded) {
        preparing = false;
        stage = null;
        if (reopeningAgain) {
            return;
        }
        swapSucceeded = succeeded;
        if (!succeeded && waiting) {
            failedAt = System.currentTimeMillis();
            setText(FAILED);
        }
        swapPending = false;
    }

    /** The world is still in use and the game closes to finish the restore: the screen says so until it does. */
    static void closing(String message) {
        stage = null;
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
        reopened = reopeningAgain ? null : folder;
        reopenedAt = System.currentTimeMillis();
        reopeningAgain = false;
        return folder;
    }

    /**
     * Out of a world, the game is about to show its "disconnected" screen: if a restore
     * reopened this session's world less than a minute ago, and has not reopened it again
     * yet, it is opened once more instead (the restore screen showing meanwhile), and this
     * returns true. Otherwise false, and the game shows its screen.
     */
    public static boolean reopenAfterDisconnect() {
        String folder = reopened;
        reopened = null;
        if (folder == null || System.currentTimeMillis() - reopenedAt > REOPEN_AGAIN_WITHIN_MS) {
            return false;
        }
        Log.warn("The restored world {} was disconnected as it opened (see the errors above: most likely another mod's);"
                + " opening it once more", folder);
        reopeningAgain = true;
        reopenWorldFolder = folder;
        swapSucceeded = true;
        swapPending = false;
        failedAt = 0L;
        stage = null;
        setText("Opening the restored world again...");
        waiting = true;
        return true;
    }
}
