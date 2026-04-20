package com.example.mcbackup;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;

public final class FabricBackupScheduler {
    private static final long TICKS_PER_SCHEDULE_HOUR = 72000L;
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile long lastWarningTick = Long.MIN_VALUE;

    private FabricBackupScheduler() {
    }

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        ServerTickEvents.END_SERVER_TICK.register(FabricBackupScheduler::onServerTick);
    }

    public static synchronized Integer setSchedule(MinecraftServer server, int intervalHours) {
        McBackupConfig config = McBackupConfig.load();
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
        McBackupConfig config = McBackupConfig.load();
        boolean wasEnabled = config.schedulerEnabled;
        config.schedulerEnabled = false;
        config.schedulerNextRunTick = -1L;
        config.save();
        lastWarningTick = Long.MIN_VALUE;
        return wasEnabled;
    }

    public static String describeSchedule(MinecraftServer server) {
        McBackupConfig config = McBackupConfig.load();
        if (!config.schedulerEnabled) {
            return "§eScheduled backups are disabled.";
        }

        long currentTick = resolveWorldTick(server);
        if (currentTick < 0L || config.schedulerNextRunTick < 0L) {
            return String.format(
                "§aScheduled backups every %d gameplay hour(s); next run will be initialized when the world ticks.",
                Math.max(1, config.schedulerIntervalHours)
            );
        }

        long ticksUntil = Math.max(0L, config.schedulerNextRunTick - currentTick);
        return String.format(
            "§aScheduled backups every %d gameplay hour(s); next run in %s.",
            Math.max(1, config.schedulerIntervalHours),
            formatTicksUntil(ticksUntil)
        );
    }

    private static void onServerTick(MinecraftServer server) {
        McBackupConfig config = McBackupConfig.load();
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

        if (BackupProcess.isBackupRunning()) {
            return;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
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
        BackupProcess.startBackup(server);
    }

    private static long hoursToTicks(int hours) {
        return (long) Math.max(1, hours) * TICKS_PER_SCHEDULE_HOUR;
    }

    private static String formatTicksUntil(long ticksUntil) {
        long hours = ticksUntil / TICKS_PER_SCHEDULE_HOUR;
        long remainingTicks = ticksUntil % TICKS_PER_SCHEDULE_HOUR;
        long minutes = remainingTicks / 1200L;
        if (minutes == 0L) {
            return hours + " gameplay hour(s)";
        }
        return String.format("%d gameplay hour(s) + %d minute(s)", hours, minutes);
    }

    private static long resolveWorldTick(MinecraftServer server) {
        if (server == null) {
            return -1L;
        }

        Object world = invokeNoArg(server, "getOverworld");
        if (world == null) {
            Object worlds = invokeNoArg(server, "getWorlds");
            if (worlds instanceof Collection && !((Collection<?>) worlds).isEmpty()) {
                world = ((Collection<?>) worlds).iterator().next();
            }
        }
        if (world == null) {
            return -1L;
        }

        Object time = invokeNoArg(world, "getTime");
        if (time instanceof Long) {
            return ((Long) time).longValue();
        }

        time = invokeNoArg(world, "getTimeOfDay");
        if (time instanceof Long) {
            return ((Long) time).longValue();
        }

        return -1L;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (Exception ignored) {
            return null;
        }
    }
}