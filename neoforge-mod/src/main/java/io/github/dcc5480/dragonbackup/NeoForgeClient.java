package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;

/**
 * Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}): leaving the
 * world for the restore screen and opening it again. Only loaded on clients.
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
                SingleplayerCompat.leaveToMessage(client, SingleplayerRestoreFlow.screenText(true));
            }
            return;
        }
        if (client.level != null && !SingleplayerRestoreFlow.waiting()) {
            // A restore being prepared: its screen covers the world, and goes once the restore ends.
            if (SingleplayerRestoreFlow.coversWorld()) {
                if (!SingleplayerCompat.showsRestoreScreen(client)) {
                    SingleplayerCompat.showRestoreScreen(client);
                }
            } else if (SingleplayerCompat.isRestoreScreen(client)) {
                SingleplayerCompat.closeScreen(client);
            }
            return;
        }
        if (client.level == null && SingleplayerRestoreFlow.waiting()) {
            String text = SingleplayerRestoreFlow.screenText(SingleplayerCompat.isAtTitleScreen(client));
            if (text != null) {
                SingleplayerCompat.showMessage(client, text);
            }
            String folder = SingleplayerRestoreFlow.takeWorldToReopen();
            if (folder != null) {
                SingleplayerCompat.openWorld(client, folder);
            } else if (!SingleplayerRestoreFlow.waiting()) {
                SingleplayerCompat.showTitle(client);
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
