package io.github.dcc5480.dragonbackup;

import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/** Server ticks: runs queued server-thread tasks and the backup schedule. */
public class ForgeTicks {
    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        ForgeServerPlatform platform = ForgeServerPlatform.of(FMLCommonHandler.instance().getMinecraftServerInstance());
        if (platform == null) {
            return;
        }
        platform.tasks.runPending();
        BackupScheduler.onServerTick(platform);
    }
}
