package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.MinecraftClient;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}). */
public final class FabricClientHooks {
    private FabricClientHooks() {
    }

    public static void clientTick(MinecraftClient client) {
        if (SingleplayerRestoreFlow.takeLeaveRequest()) {
            if (client.world != null) {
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
}
