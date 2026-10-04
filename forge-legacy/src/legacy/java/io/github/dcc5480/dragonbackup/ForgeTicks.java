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
        ForgeServerPlatform platform = ForgeServerPlatform.of(MinecraftServer.getServer());
        if (platform == null) {
            return;
        }
        platform.tasks.runPending();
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
