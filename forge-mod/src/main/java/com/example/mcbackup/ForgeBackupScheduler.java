package com.example.mcbackup;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

public class ForgeBackupScheduler {
    private static final long TICKS_PER_SCHEDULE_HOUR = 72000L;
    private static final long TICKS_PER_SCHEDULE_MINUTE = TICKS_PER_SCHEDULE_HOUR / 60L;
    private static volatile long lastWarningTick = Long.MIN_VALUE;
    private static volatile String lastWarningWorldKey = null;

    public static synchronized Integer setSchedule(MinecraftServer server, int intervalHours, int intervalMinutes) {
        ForgeWorldSettings.ResolvedWorldSettings settings = ForgeWorldSettings.resolve(server);
        Integer previous = settings.schedulerEnabled ? Integer.valueOf(settings.schedulerIntervalMinutes) : null;
        int normalizedHours = Math.max(0, intervalHours);
        int normalizedMinutes = Math.max(0, Math.min(59, intervalMinutes));
        int totalMinutes = Math.max(1, normalizedHours * 60 + normalizedMinutes);
        long currentTick = resolveWorldTick(server);
        ForgeWorldSettings.update(server, worldSettings -> {
            worldSettings.schedulerEnabled = Boolean.TRUE;
            worldSettings.schedulerIntervalHours = Integer.valueOf(totalMinutes / 60);
            worldSettings.schedulerIntervalMinutes = Integer.valueOf(totalMinutes);
            worldSettings.schedulerNextRunTick = Long.valueOf(currentTick >= 0L ? currentTick + minutesToTicks(totalMinutes) : -1L);
        });
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        return previous;
    }

    public static synchronized boolean clearSchedule() {
        return clearSchedule(null);
    }

    public static synchronized boolean clearSchedule(MinecraftServer server) {
        ForgeWorldSettings.ResolvedWorldSettings settings = ForgeWorldSettings.resolve(server);
        boolean wasEnabled = settings.schedulerEnabled;
        ForgeWorldSettings.update(server, worldSettings -> {
            worldSettings.schedulerEnabled = Boolean.FALSE;
            worldSettings.schedulerNextRunTick = Long.valueOf(-1L);
        });
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        return wasEnabled;
    }

    public static String describeSchedule(MinecraftServer server) {
        if (!ForgeWorldSettings.areBackupsAllowed(server)) {
            return "\u00a7e[McBackup] Backups are disabled for this hardcore world by config.";
        }

        ForgeWorldSettings.ResolvedWorldSettings settings = ForgeWorldSettings.resolve(server);
        if (!settings.schedulerEnabled) {
            return "\u00a7e[McBackup] No scheduled backups.";
        }

        long currentTick = resolveWorldTick(server);
        if (currentTick < 0L || settings.schedulerNextRunTick < 0L) {
            return "\u00a7a[McBackup] Scheduled backups every " + formatScheduleInterval(settings.schedulerIntervalMinutes)
                + " in-game; next run will be initialized when world time is available.";
        }

        long ticksUntil = Math.max(0L, settings.schedulerNextRunTick - currentTick);
        return "\u00a7a[McBackup] Scheduled backups every " + formatScheduleInterval(settings.schedulerIntervalMinutes)
            + " in-game; next run in " + formatGameplayDuration(ticksUntil) + ".";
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

        ForgeBackupProcess.onServerTick(server);

        if (!ForgeWorldSettings.areBackupsAllowed(server)) {
            return;
        }

        ForgeWorldSettings.ResolvedWorldSettings settings = ForgeWorldSettings.resolve(server);
        if (!settings.schedulerEnabled) {
            return;
        }

        long currentTick = resolveWorldTick(server);
        if (currentTick < 0L) {
            return;
        }

        int intervalMinutes = Math.max(1, settings.schedulerIntervalMinutes);
        long intervalTicks = minutesToTicks(intervalMinutes);
        if (settings.schedulerNextRunTick < 0L) {
            ForgeWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
            return;
        }

        long maxAllowedNextRunTick = currentTick + intervalTicks;
        if (settings.schedulerNextRunTick > maxAllowedNextRunTick) {
            ForgeWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(maxAllowedNextRunTick));
            settings = ForgeWorldSettings.resolve(server);
        }

        if (currentTick < settings.schedulerNextRunTick) {
            return;
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            if (lastWarningTick != settings.schedulerNextRunTick || (settings.worldKey != null && !settings.worldKey.equals(lastWarningWorldKey))) {
                McBackupMod.LOGGER.warn("Scheduled backup is due but prerequisites are not ready: {}", envIssue);
                lastWarningTick = settings.schedulerNextRunTick;
                lastWarningWorldKey = settings.worldKey;
            }
            return;
        }

        ForgeBackupProcess.ScheduledBackupStartResult startResult = ForgeBackupProcess.startScheduledBackup(server);
        if (startResult == ForgeBackupProcess.ScheduledBackupStartResult.BLOCKED) {
            return;
        }

        ForgeWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        if (startResult == ForgeBackupProcess.ScheduledBackupStartResult.STARTED) {
            McBackupMod.LOGGER.info("Starting scheduled backup (every {})", formatScheduleInterval(intervalMinutes));
        }
    }

    private static long resolveWorldTick(MinecraftServer server) {
        if (server == null || server.worldServers == null || server.worldServers.length == 0) {
            return -1L;
        }

        WorldServer overworld = server.worldServers[0];
        return overworld != null ? overworld.getTotalWorldTime() : -1L;
    }

    private static long minutesToTicks(int minutes) {
        return (long) Math.max(1, minutes) * TICKS_PER_SCHEDULE_MINUTE;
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

    static String formatScheduleInterval(int totalMinutes) {
        int minutes = Math.max(1, totalMinutes);
        int hoursPart = minutes / 60;
        int minutesPart = minutes % 60;

        if (hoursPart > 0 && minutesPart > 0) {
            return hoursPart + "h " + minutesPart + "m";
        }
        if (hoursPart > 0) {
            return hoursPart + "h";
        }
        return minutesPart + "m";
    }
}