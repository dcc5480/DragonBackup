package com.example.mcbackup;

import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class FabricBackupScheduler {
    private static final long TICKS_PER_SCHEDULE_HOUR = 72000L;
    private static final long TICKS_PER_SCHEDULE_MINUTE = TICKS_PER_SCHEDULE_HOUR / 60L;
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile long lastWarningTick = Long.MIN_VALUE;
    private static volatile String lastWarningWorldKey = null;
    private static final String[] SERVER_OVERWORLD_METHOD_NAMES = new String[] {"getOverworld", "method_30002"};
    private static final String[] SERVER_WORLDS_METHOD_NAMES = new String[] {"getWorlds", "method_3738", "method_28304"};
    private static final String[] WORLD_TICK_METHOD_NAMES = new String[] {
        "getTime",
        "method_8510",
        "method_188",
        "method_11871",
        "getTimeOfDay",
        "method_8532",
        "method_217",
        "method_11873",
        "dayTime"
    };
    private static final String[] WORLD_TICK_FIELD_NAMES = new String[] {
        "time",
        "timeOfDay",
        "dayTime",
        "field_12620",
        "field_198",
        "field_24439",
        "comp_3220"
    };
    private static final String[] LEVEL_PROPERTIES_METHOD_NAMES = new String[] {"getLevelProperties", "method_8401", "method_9003"};

    private FabricBackupScheduler() {
    }

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }

        if (!registerTickCallback(
            "net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents",
            "END_SERVER_TICK"
        ) && !registerTickCallback(
            "net.fabricmc.fabric.api.event.server.ServerTickCallback",
            "EVENT"
        )) {
            REGISTERED.set(false);
            McBackupMod.LOGGER.warn("No compatible Fabric server tick event API found; scheduled backups disabled.");
        }
    }

    private static boolean registerTickCallback(String ownerClassName, String fieldName) {
        try {
            Class<?> ownerClass = Class.forName(ownerClassName);
            Field field = ownerClass.getField(fieldName);
            Object event = field.get(null);

            Method registerMethod = null;
            for (Method method : event.getClass().getMethods()) {
                if (method.getName().equals("register") && method.getParameterCount() == 1) {
                    registerMethod = method;
                    break;
                }
            }
            if (registerMethod == null) {
                return false;
            }

            Class<?> callbackType = resolveCallbackType(field, ownerClass, registerMethod);
            if (callbackType == null || !callbackType.isInterface()) {
                McBackupMod.LOGGER.warn(
                    "Could not determine a Fabric tick callback interface for {}.{}; scheduled backups disabled for this API path.",
                    ownerClassName,
                    fieldName
                );
                return false;
            }

            InvocationHandler handler = (proxy, method, args) -> {
                if (args != null && args.length > 0 && args[0] instanceof MinecraftServer) {
                    onServerTick((MinecraftServer) args[0]);
                }
                return null;
            };

            Object callback = Proxy.newProxyInstance(
                callbackType.getClassLoader(),
                new Class<?>[] { callbackType },
                handler
            );
            registerMethod.setAccessible(true);
            registerMethod.invoke(event, callback);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        } catch (Exception e) {
            McBackupMod.LOGGER.warn("Failed to register Fabric scheduler tick callback", e);
            return false;
        }
    }

    private static Class<?> resolveCallbackType(Field field, Class<?> ownerClass, Method registerMethod) {
        Type genericType = field.getGenericType();
        if (genericType instanceof ParameterizedType) {
            Type[] actualTypeArguments = ((ParameterizedType) genericType).getActualTypeArguments();
            if (actualTypeArguments.length == 1 && actualTypeArguments[0] instanceof Class<?>) {
                return (Class<?>) actualTypeArguments[0];
            }
        }

        Class<?> callbackType = registerMethod.getParameterTypes()[0];
        if (callbackType != Object.class) {
            return callbackType;
        }
        if (ownerClass.isInterface()) {
            return ownerClass;
        }
        for (Class<?> nestedClass : ownerClass.getDeclaredClasses()) {
            if (nestedClass.isInterface()) {
                return nestedClass;
            }
        }
        return null;
    }

    public static synchronized Integer setSchedule(MinecraftServer server, int intervalHours, int intervalMinutes) {
        McBackupWorldSettings.ResolvedWorldSettings settings = McBackupWorldSettings.resolve(server);
        Integer previous = settings.schedulerEnabled ? Integer.valueOf(settings.schedulerIntervalMinutes) : null;
        int normalizedHours = Math.max(0, intervalHours);
        int normalizedMinutes = Math.max(0, Math.min(59, intervalMinutes));
        int totalMinutes = Math.max(1, normalizedHours * 60 + normalizedMinutes);
        long currentTick = resolveWorldTick(server);
        McBackupWorldSettings.update(server, worldSettings -> {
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
        McBackupWorldSettings.ResolvedWorldSettings settings = McBackupWorldSettings.resolve(server);
        boolean wasEnabled = settings.schedulerEnabled;
        McBackupWorldSettings.update(server, worldSettings -> {
            worldSettings.schedulerEnabled = Boolean.FALSE;
            worldSettings.schedulerNextRunTick = Long.valueOf(-1L);
        });
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        return wasEnabled;
    }

    public static String describeSchedule(MinecraftServer server) {
        if (!REGISTERED.get()) {
            return "§eScheduled backups are unavailable on this Fabric API version.";
        }

        if (!McBackupWorldSettings.areBackupsAllowed(server)) {
            return "§eBackups are disabled for this hardcore world by config.";
        }

        McBackupWorldSettings.ResolvedWorldSettings settings = McBackupWorldSettings.resolve(server);
        if (!settings.schedulerEnabled) {
            return "§eNo scheduled backups.";
        }

        long currentTick = resolveWorldTick(server);
        if (currentTick < 0L || settings.schedulerNextRunTick < 0L) {
            return String.format(
                "§aScheduled backups every %s in-game; next run will be initialized when world time is available.",
                formatScheduleInterval(settings.schedulerIntervalMinutes)
            );
        }

        long ticksUntil = Math.max(0L, settings.schedulerNextRunTick - currentTick);
        return String.format(
            "§aScheduled backups every %s in-game; next run in %s.",
            formatScheduleInterval(settings.schedulerIntervalMinutes),
            formatGameplayDuration(ticksUntil)
        );
    }

    private static void onServerTick(MinecraftServer server) {
        BackupProcess.onServerTick(server);

        if (!McBackupWorldSettings.areBackupsAllowed(server)) {
            return;
        }

        McBackupWorldSettings.ResolvedWorldSettings settings = McBackupWorldSettings.resolve(server);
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
            McBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
            return;
        }

        long maxAllowedNextRunTick = currentTick + intervalTicks;
        if (settings.schedulerNextRunTick > maxAllowedNextRunTick) {
            McBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(maxAllowedNextRunTick));
            settings = McBackupWorldSettings.resolve(server);
        }

        if (currentTick < settings.schedulerNextRunTick) {
            return;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            if (lastWarningTick != settings.schedulerNextRunTick || (settings.worldKey != null && !settings.worldKey.equals(lastWarningWorldKey))) {
                McBackupMod.LOGGER.warn("Scheduled backup is due but prerequisites are not ready: {}", envIssue);
                lastWarningTick = settings.schedulerNextRunTick;
                lastWarningWorldKey = settings.worldKey;
            }
            return;
        }

        BackupProcess.ScheduledBackupStartResult startResult = BackupProcess.startScheduledBackup(server);
        if (startResult == BackupProcess.ScheduledBackupStartResult.BLOCKED) {
            return;
        }

        McBackupWorldSettings.update(server, worldSettings -> worldSettings.schedulerNextRunTick = Long.valueOf(currentTick + intervalTicks));
        lastWarningTick = Long.MIN_VALUE;
        lastWarningWorldKey = settings.worldKey;
        if (startResult == BackupProcess.ScheduledBackupStartResult.STARTED) {
            McBackupMod.LOGGER.info("Starting scheduled backup (every {})", formatScheduleInterval(intervalMinutes));
        }
    }

    private static long minutesToTicks(int minutes) {
        return (long) Math.max(1, minutes) * TICKS_PER_SCHEDULE_MINUTE;
    }

    static long resolveCurrentWorldTick(MinecraftServer server) {
        return resolveWorldTick(server);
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

    private static long resolveWorldTick(MinecraftServer server) {
        if (server == null) {
            return -1L;
        }

        for (Object world : getWorlds(server)) {
            long tick = extractWorldTick(world);
            if (tick >= 0L) {
                return tick;
            }
        }

        Object world = invokeNoArg(server, "getOverworld");
        if (world == null) {
            return -1L;
        }

        return extractWorldTick(world);
    }

    private static Iterable<Object> getWorlds(MinecraftServer server) {
        List<Object> worlds = new ArrayList<Object>();

        Object directWorld = unwrapValue(invokeNoArg(server, SERVER_OVERWORLD_METHOD_NAMES));
        if (directWorld != null) {
            worlds.add(directWorld);
        }

        Object worldContainer = unwrapValue(invokeNoArg(server, SERVER_WORLDS_METHOD_NAMES));
        if (worldContainer instanceof Iterable) {
            for (Object world : (Iterable<?>) worldContainer) {
                if (world != null && !worlds.contains(world)) {
                    worlds.add(world);
                }
            }
            return worlds;
        }

        if (worldContainer != null && worldContainer.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(worldContainer);
            for (int i = 0; i < length; i++) {
                Object world = java.lang.reflect.Array.get(worldContainer, i);
                if (world != null && !worlds.contains(world)) {
                    worlds.add(world);
                }
            }
        }

        if (worldContainer instanceof Collection) {
            for (Object world : (Collection<?>) worldContainer) {
                if (world != null && !worlds.contains(world)) {
                    worlds.add(world);
                }
            }
        }

        return worlds;
    }

    private static long extractWorldTick(Object world) {
        if (world == null) {
            return -1L;
        }

        long time = extractLongMember(world, WORLD_TICK_METHOD_NAMES, WORLD_TICK_FIELD_NAMES);
        if (time >= 0L) {
            return time;
        }

        Object properties = unwrapValue(invokeNoArg(world, LEVEL_PROPERTIES_METHOD_NAMES));
        if (properties != null) {
            time = extractLongMember(properties, WORLD_TICK_METHOD_NAMES, WORLD_TICK_FIELD_NAMES);
            if (time >= 0L) {
                return time;
            }
        }

        return -1L;
    }

    private static long extractLongMember(Object target, String[] methodNames, String[] fieldNames) {
        if (target == null) {
            return -1L;
        }

        for (String methodName : methodNames) {
            Object value = unwrapValue(invokeNoArg(target, methodName));
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
        }

        for (String fieldName : fieldNames) {
            Object value = unwrapValue(readField(target, fieldName));
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
        }

        return -1L;
    }

    private static Object invokeNoArg(Object target, String... methodNames) {
        if (target == null) {
            return null;
        }

        for (String methodName : methodNames) {
            Method method = findNoArgMethod(target.getClass(), methodName);
            if (method == null) {
                continue;
            }
            try {
                method.setAccessible(true);
                return method.invoke(target);
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private static Method findNoArgMethod(Class<?> type, String methodName) {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredMethod(methodName);
            } catch (NoSuchMethodException ignored) {
            }
            current = current.getSuperclass();
        }

        try {
            return type.getMethod(methodName);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Object readField(Object target, String fieldName) {
        Class<?> current = target.getClass();
        while (current != null) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (Exception ignored) {
            }
            current = current.getSuperclass();
        }

        return null;
    }

    private static Object unwrapValue(Object value) {
        if (value instanceof java.util.Optional) {
            java.util.Optional<?> optional = (java.util.Optional<?>) value;
            return optional.isPresent() ? optional.get() : null;
        }
        return value;
    }
}