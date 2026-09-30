package com.example.mcbackup;

import com.example.mcbackup.compat.SingleplayerCompat;
import net.minecraft.client.MinecraftClient;

/**
 * Singleplayer world restores without closing the game.
 *
 * <ol>
 *   <li>The restore task prepares the restored world, then calls {@link #requestLeave}.</li>
 *   <li>On the next client tick the client leaves the world to the title screen, as the
 *       pause menu's "Save and Quit to Title" does.</li>
 *   <li>At the end of the integrated server's shutdown, while the client still shows the
 *       saving screen, {@link BackupProcess#onServerShutdownComplete} swaps the restored
 *       world into place and calls {@link #swapFinished}.</li>
 *   <li>Once the title screen is showing, the restored world is opened again (config
 *       {@code reopenWorldAfterRestore}).</li>
 * </ol>
 *
 * Only client code calls into this class, so it never loads on a dedicated server.
 */
public final class SingleplayerRestoreFlow {
    private static volatile boolean leaveRequested;
    private static volatile boolean swapPending;
    private static volatile boolean swapSucceeded;
    private static volatile String reopenWorldFolder;

    private SingleplayerRestoreFlow() {
    }

    /** Asks the client to leave the current world; {@code reopenWorldFolder} may be null. */
    static void requestLeave(String worldFolder, boolean reopen) {
        reopenWorldFolder = reopen ? worldFolder : null;
        swapSucceeded = false;
        swapPending = true;
        leaveRequested = true;
    }

    static boolean isSwapPending() {
        return swapPending;
    }

    /** Called after the integrated server stopped, whether or not a swap ran. */
    static void swapFinished(boolean succeeded) {
        swapSucceeded = succeeded;
        swapPending = false;
    }

    public static void clientTick(MinecraftClient client) {
        if (leaveRequested) {
            leaveRequested = false;
            if (client.world != null) {
                McBackupMod.LOGGER.info("Leaving the singleplayer world to swap in the restored world");
                SingleplayerCompat.leaveToTitle(client);
            }
            return;
        }
        String folder = reopenWorldFolder;
        if (folder != null && !swapPending && SingleplayerCompat.isAtTitleScreen(client)) {
            reopenWorldFolder = null;
            if (swapSucceeded) {
                McBackupMod.LOGGER.info("Opening the restored world {}", folder);
                SingleplayerCompat.openWorld(client, folder);
            } else {
                McBackupMod.LOGGER.warn("Not reopening {}: the restore swap did not complete", folder);
            }
        }
    }
}
