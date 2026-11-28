package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import io.github.dcc5480.dragonbackup.platform.ServerTaskQueue;

import java.lang.reflect.Field;
import java.util.function.BooleanSupplier;

/**
 * Forge 1.5.2-1.12.2: the world stands still while a singleplayer restore is prepared under its
 * screen, as it does from 1.14 on, where the screen pauses the game. Before 1.14 a paused
 * integrated server runs none of the mod's tasks (they run as server ticks end; 1.8.9-1.12.2's
 * own task queue runs while paused, but 1.7.10 and older have none), and the pre-restore backup
 * needs one to save the world. So instead the server thread, once the screen is up, runs the
 * restore's tasks as they come and nothing else, until the restore ends, leaves the world, or
 * the game closes; the screen pauses the game meanwhile (RestoreScreen), so the player's own
 * game stands still too. Only in a world nobody else has joined (open to LAN, the game is not
 * paused either).
 */
public final class ServerHold {
    private static volatile boolean held;

    private ServerHold() {
    }

    /** Client: whether the integrated server's thread is held (the restore screen then pauses the game). */
    public static boolean held() {
        return held;
    }

    /**
     * Server thread, as a server tick ends (after the queued tasks): holds the thread while a
     * restore's screen covers the world. {@code server} is the MinecraftServer; {@code running}
     * its isServerRunning(), false once the game asked it to stop (closing the window).
     */
    public static void atTickEnd(ServerPlatform platform, Object server, ServerTaskQueue tasks, final BooleanSupplier running) {
        if (held || !SingleplayerRestoreFlow.coversWorld() || !platform.isClient() || !platform.isSingleplayer()
                || platform.onlinePlayers().size() > 1) {
            return;
        }
        // Held, the server's loop falls behind, and before 1.13 it then runs every tick it missed
        // in one go (up to 2 s of them, or all if it warned it could not keep up in the last 15 s).
        // 1.8.9-1.12.2: the time of the loop's last pass moves on with the hold, so none are
        // missed. 1.7.10 and older keep that time in a local variable: the time of the last
        // warning is moved back instead, so the loop warns and runs 2 s of them at most (none
        // of them in the world when the restore goes on to leave it: the game is paused).
        Field passTime = SaveKeepAlive.longField(server, "field_175591_ab", "currentTime");
        Field lastWarning = passTime == null ? SaveKeepAlive.longField(server, "field_71299_R", "timeOfLastWarning") : null;
        long passAt = 0;
        try {
            passAt = passTime != null ? passTime.getLong(server) : 0;
        } catch (IllegalAccessException | RuntimeException e) {
            passTime = null;
        }
        long start = System.nanoTime();
        held = true;
        Log.info("The world stands still while the restore is prepared");
        try {
            tasks.runWhile(() -> SingleplayerRestoreFlow.coversWorld() && running.getAsBoolean());
        } finally {
            held = false;
            long ms = (System.nanoTime() - start) / 1_000_000L;
            try {
                if (passTime != null && passTime.getLong(server) < passAt + ms) {
                    passTime.setLong(server, passAt + ms);
                } else if (lastWarning != null) {
                    lastWarning.setLong(server, Long.MIN_VALUE / 2);
                }
            } catch (IllegalAccessException | RuntimeException e) {
                Log.warn("The server may run the ticks it missed during the restore at once ({})", e.toString());
            }
            Log.info("The world goes on after {} ms", ms);
        }
    }
}
