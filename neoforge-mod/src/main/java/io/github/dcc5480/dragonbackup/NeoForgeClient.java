package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;

/**
 * Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}): leaving the
 * world to the title screen and opening it again. Only loaded on clients.
 */
final class NeoForgeClient {
    private NeoForgeClient() {
    }

    static void register() {
        NeoForgeClientTicks.afterClientTick(() -> tick(Minecraft.getInstance()));
    }

    private static void tick(Minecraft client) {
        if (SingleplayerRestoreFlow.takeLeaveRequest()) {
            if (client.level != null) {
                Log.info("Leaving the singleplayer world to swap in the restored world");
                SingleplayerCompat.leaveToTitle(client);
            }
            return;
        }
        if (SingleplayerCompat.isAtTitleScreen(client)) {
            String folder = SingleplayerRestoreFlow.takeWorldToReopen();
            if (folder != null) {
                SingleplayerCompat.openWorld(client, folder);
            }
        }
    }

    /**
     * Asks the client to leave its main loop and exit normally (safe from any thread; the
     * render thread then stops the integrated server and exits, running shutdown hooks).
     */
    static boolean requestStop() {
        Minecraft client = Minecraft.getInstance();
        if (client == null) {
            return false;
        }
        client.stop();
        return true;
    }
}
