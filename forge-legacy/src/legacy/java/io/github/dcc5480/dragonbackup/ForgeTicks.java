package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.ITickHandler;
import cpw.mods.fml.common.TickType;
import net.minecraft.server.MinecraftServer;

import java.util.EnumSet;

/** Server ticks: runs queued server-thread tasks and the backup schedule. */
public class ForgeTicks implements ITickHandler {
    @Override
    public void tickStart(EnumSet<TickType> type, Object... tickData) {
    }

    @Override
    public void tickEnd(EnumSet<TickType> type, Object... tickData) {
        final MinecraftServer server = MinecraftServer.getServer();
        ForgeServerPlatform platform = ForgeServerPlatform.of(server);
        if (platform == null) {
            return;
        }
        platform.tasks.runPending();
        ServerHold.atTickEnd(platform, server, platform.tasks, server::isServerRunning);  // while a restore's screen covers the world
        BackupScheduler.onServerTick(platform);
    }

    @Override
    public EnumSet<TickType> ticks() {
        return EnumSet.of(TickType.SERVER);
    }

    @Override
    public String getLabel() {
        return "dragonbackup-server";
    }
}
