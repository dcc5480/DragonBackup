package com.example.mcbackup;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

public class ForgeBackupScheduler {
    private static final long TICKS_PER_SCHEDULE_HOUR = 72000L;
    private static volatile long lastWarningTick = Long.MIN_VALUE;

    public static synchronized Integer setSchedule(MinecraftServer server, int intervalHours) {
        ForgeBackupConfig config = ForgeBackupConfig.load();
        Integer previous = config.schedulerEnabled ? Integer.valueOf(config.schedulerIntervalHours) : null;
        int normalizedHours = Math.max(1, intervalHours);
        config.schedulerEnabled = true;
        config.schedulerIntervalHours = normalizedHours;
        long currentTick = resolveWorldTick(server);
        config.schedulerNextRunTick = currentTick >= 0L ? currentTick + hoursToTicks(normalizedHours) : -1L;
        config.save();
        lastWarningTick = Long.MIN_VALUE;
        return previous;
    }

    public static synchronized boolean clearSchedule() {
        ForgeBackupConfig config = ForgeBackupConfig.load();
        boolean wasEnabled = config.schedulerEnabled;
        config.schedulerEnabled = false;
        config.schedulerNextRunTick = -1L;
        config.save();
        lastWarningTick = Long.MIN_VALUE;
        return wasEnabled;
    }

    public static String describeSchedule(MinecraftServer server) {
        ForgeBackupConfig config = ForgeBackupConfig.load();
        if (!config.schedulerEnabled) {
            return "\u00a7e[McBackup] No scheduled backups.";
        }

        long currentTick = resolveWorldTick(server);
        if (currentTick < 0L || config.schedulerNextRunTick < 0L) {
            return "\u00a7a[McBackup] Scheduled backups every " + Math.max(1, config.schedulerIntervalHours)
                + "h in-game; next run will be initialized when world time is available.";
        }

        long ticksUntil = Math.max(0L, config.schedulerNextRunTick - currentTick);
        return "\u00a7a[McBackup] Scheduled backups every " + Math.max(1, config.schedulerIntervalHours)
            + "h in-game; next run in " + formatGameplayDuration(ticksUntil) + ".";
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }

        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }

        ForgeBackupConfig config = ForgeBackupConfig.load();
        if (!config.schedulerEnabled) {
            return;
        }

        long currentTick = resolveWorldTick(server);
        if (currentTick < 0L) {
            return;
        }

        int intervalHours = Math.max(1, config.schedulerIntervalHours);
        long intervalTicks = hoursToTicks(intervalHours);
        if (config.schedulerNextRunTick < 0L) {
            config.schedulerNextRunTick = currentTick + intervalTicks;
            config.save();
            return;
        }

        if (currentTick < config.schedulerNextRunTick) {
            return;
        }

        if (ForgeBackupProcess.isRunning()) {
            return;
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            if (lastWarningTick != config.schedulerNextRunTick) {
                McBackupMod.LOGGER.warn("Scheduled backup is due but prerequisites are not ready: {}", envIssue);
                lastWarningTick = config.schedulerNextRunTick;
            }
            return;
        }

        config.schedulerNextRunTick = currentTick + intervalTicks;
        config.save();
        lastWarningTick = Long.MIN_VALUE;
        McBackupMod.LOGGER.info("Starting scheduled backup (every {} gameplay hour(s))", intervalHours);
        ForgeBackupProcess.startBackup(server);
    }

    private static long resolveWorldTick(MinecraftServer server) {
        if (server == null || server.worldServers == null || server.worldServers.length == 0) {
            return -1L;
        }

        WorldServer overworld = server.worldServers[0];
        return overworld != null ? overworld.getTotalWorldTime() : -1L;
    }

    private static long hoursToTicks(int hours) {
        return (long) Math.max(1, hours) * TICKS_PER_SCHEDULE_HOUR;
    }

    static String formatGameplayDuration(long ticksUntil) {
        long hours = ticksUntil / TICKS_PER_SCHEDULE_HOUR;
        long remainingTicks = ticksUntil % TICKS_PER_SCHEDULE_HOUR;
        long minutes = remainingTicks / 1200L;
        if (hours <= 0L && minutes <= 0L) {
            return "0m";
        }
        if (hours <= 0L) {
            return minutes + "m";
        }
        if (minutes == 0L) {
            return hours + "h";
        }
        return hours + "h " + minutes + "m";
    }
}