package io.github.dcc5480.dragonbackup;

import net.minecraft.server.MinecraftServer;

/** Entry points for the mixins (they may only reference public members). */
public final class FabricHooks {
    private FabricHooks() {
    }

    public static void onServerStopping(MinecraftServer server) {
        BackupProcess.onServerStopping(FabricServerPlatform.of(server));
    }

    public static void onServerShutdownComplete(MinecraftServer server) {
        BackupProcess.onServerShutdownComplete(FabricServerPlatform.of(server));
        FabricServerPlatform.forget();
    }
}
