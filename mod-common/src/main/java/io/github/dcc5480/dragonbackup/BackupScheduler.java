package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

/**
 * Scheduled backups, counted in world ticks (so they follow play time, not wall time).
 * The platform calls {@link #onServerTick} every server tick.
 */
public final class BackupScheduler {
    private static final long TICKS_PER_SCHEDULE_HOUR = 72000L;
    private static final long TICKS_PER_SCHEDULE_MINUTE = TICKS_PER_SCHEDULE_HOUR / 60L;
    private static volatile boolean tickAvailable = false;
    private static volatile long lastWarningTick = Long.MIN_VALUE;
    private static volatile String lastWarningWorldKey = null;

    /** Ticks between looks at whether anyone is online. */
    private static final int LOOK_EVERY = 20;
    private static int ticksToLook = 0;
    /**
     * Whether anyone has been online since the last scheduled backup started (skipIfNobodyPlayed).
     * True after a start: who played before it is not recorded, so its first backup is made.
     */
    static volatile boolean playedSinceBackup = true;

    private BackupScheduler() {
    }

    /** The platform delivers server ticks (so schedules can run). */
    public static void setTickAvailable(boolean available) {
        tickAvailable = available;
    }

    static void onServerStarted() {
        playedSinceBackup = true;
        ticksToLook = 0;
    }

    /** A scheduled backup that did not succeed: the next is made even if nobody comes online before it. */
    static void backupStillDue() {
        playedSinceBackup = true;
    }

    public static synchronized Integer setSchedule(ServerPlatform server, int intervalHours, int intervalMinutes) {
        DragonBackupWorldSettings.ResolvedWorldSettings settings = DragonBackupWorldSettings.resolve(server);
        Integer previous = settings.schedulerEnabled ? Integer.valueOf(settings.schedulerIntervalMinutes) : null;
        int normalizedHours = Math.max(0, intervalHours);
        int normalizedMinutes = Math.max(0, Math.min(59, intervalMinutes));
        int totalMinutes = Math.max(1, normalizedHours * 60 + normalizedMinutes);
        long currentTick = server.worldTime();
        DragonBackupWorldSettings.update(server, worldSettings -> {
            worldSettings.schedulerEnabled = Boolean.TRUE;
            worldSettings.schedulerIntervalHours = Integer.valueOf(totalMinutes / 60);
            worldSettings.schedulerIntervalMinutes = Integer.valueOf(totalMinutes);
            worldSettings.schedulerNextRunTick = Long.valueOf(currentTick >= 0L ? currentTick + minutesToTicks(totalMinutes) : -1L);
        });
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        return previous;
    }

    public static synchronized boolean clearSchedule(ServerPlatform server) {
        DragonBackupWorldSettings.ResolvedWorldSettings settings = DragonBackupWorldSettings.resolve(server);
        boolean wasEnabled = settings.schedulerEnabled;
        DragonBackupWorldSettings.update(server, worldSettings -> {
            worldSettings.schedulerEnabled = Boolean.FALSE;
            worldSettings.schedulerNextRunTick = Long.valueOf(-1L);
        });
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        return wasEnabled;
    }

    public static String describeSchedule(ServerPlatform server) {
        if (!tickAvailable) {
            return "§eScheduled backups are unavailable on this loader version.";
        }

        if (!DragonBackupConfig.isEnabled()) {
            return "§eBackups are turned off (backupEnabled is false in Dragon Backup's settings), scheduled ones too.";
        }

        if (!DragonBackupWorldSettings.areBackupsAllowed(server)) {
            return "§eBackups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).";
        }

        DragonBackupWorldSettings.ResolvedWorldSettings settings = DragonBackupWorldSettings.resolve(server);
        if (!settings.schedulerEnabled) {
            return "§eNo scheduled backups.";
        }

        long currentTick = server.worldTime();
        if (currentTick < 0L || settings.schedulerNextRunTick < 0L) {
            return String.format(
                "§aScheduled backups every %s of play; the first is timed once the world is running.",
                formatScheduleInterval(settings.schedulerIntervalMinutes)
            );
        }

        long ticksUntil = Math.max(0L, settings.schedulerNextRunTick - currentTick);
        return String.format(
            "§aScheduled backups every %s of play; next in %s of play%s.",
            formatScheduleInterval(settings.schedulerIntervalMinutes),
            formatGameplayDuration(ticksUntil),
            playedSinceBackup || !DragonBackupConfig.load().skipIfNobodyPlayed ? ""
                : ", if anyone comes online by then (nobody has since the last one)"
        );
    }

    /** Called by the platform once per server tick, on the server thread. */
    public static void onServerTick(ServerPlatform server) {
        LagMeter.tick(server.isSingleplayer() && server.isClient());
        BackupProcess.onServerTick(server);

        if (!DragonBackupConfig.isEnabled() || !DragonBackupWorldSettings.areBackupsAllowed(server)) {
            return;
        }

        if (--ticksToLook <= 0) {
            ticksToLook = LOOK_EVERY;
            playedSinceBackup |= !server.onlinePlayers().isEmpty();
        }

        DragonBackupWorldSettings.ResolvedWorldSettings settings = DragonBackupWorldSettings.resolve(server);
        if (!settings.schedulerEnabled) {
            return;
        }

        long currentTick = server.worldTime();
        if (currentTick < 0L) {
            return;
        }

        int intervalMinutes = Math.max(1, settings.schedulerIntervalMinutes);
        long intervalTicks = minutesToTicks(intervalMinutes);
        if (settings.schedulerNextRunTick < 0L) {
            DragonBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
            return;
        }

        long maxAllowedNextRunTick = currentTick + intervalTicks;
        if (settings.schedulerNextRunTick > maxAllowedNextRunTick) {
            DragonBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(maxAllowedNextRunTick));
            settings = DragonBackupWorldSettings.resolve(server);
        }

        if (currentTick < settings.schedulerNextRunTick) {
            return;
        }

        if (!playedSinceBackup && DragonBackupConfig.load().skipIfNobodyPlayed) {
            DragonBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
            Log.info("Scheduled backup skipped: nobody has been online since the last one (skipIfNobodyPlayed)");
            return;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            if (lastWarningTick != settings.schedulerNextRunTick || (settings.worldKey != null && !settings.worldKey.equals(lastWarningWorldKey))) {
                Log.warn("Scheduled backup is due but prerequisites are not ready: {}", envIssue);
                lastWarningTick = settings.schedulerNextRunTick;
                lastWarningWorldKey = settings.worldKey;
            }
            return;
        }

        BackupProcess.ScheduledBackupStartResult startResult = BackupProcess.startScheduledBackup(server);
        if (startResult == BackupProcess.ScheduledBackupStartResult.BLOCKED) {
            return;
        }

        DragonBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        if (startResult == BackupProcess.ScheduledBackupStartResult.STARTED) {
            playedSinceBackup = !server.onlinePlayers().isEmpty();  // they play on while it is made
            Log.info("Starting scheduled backup (every {})", formatScheduleInterval(intervalMinutes));
        }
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
        return String.format("%dh %dm", hours, minutes);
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
