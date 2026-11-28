package io.github.dcc5480.dragonbackup;

import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraft.server.MinecraftServer;

/** Server ticks: runs queued server-thread tasks and the backup schedule. */
public class ForgeTicks {
    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        ForgeServerPlatform platform = ForgeServerPlatform.of(server);
        if (platform == null) {
            return;
        }
        platform.tasks.runPending();
        ServerHold.atTickEnd(platform, server, platform.tasks, server::isServerRunning);  // while a restore's screen covers the world
        BackupScheduler.onServerTick(platform);
    }
}
