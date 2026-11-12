package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}). */
public final class FabricClientHooks {
    private FabricClientHooks() {
    }

    public static void clientTick(Minecraft client) {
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
}
