package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.server.MinecraftServer;

/** Server ticks: runs queued server-thread tasks and the backup schedule. */
public class ForgeTicks {
    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        ForgeServerPlatform platform = ForgeServerPlatform.of(server);
        if (platform == null) {
            return;
        }
        platform.tasks.runPending();
        ServerHold.atTickEnd(platform, server, platform.tasks, server::isServerRunning);  // while a restore's screen covers the world
        BackupScheduler.onServerTick(platform);
    }
}
