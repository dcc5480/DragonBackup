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
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile long lastWarningTick = Long.MIN_VALUE;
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
        if (!REGISTERED.get()) {
            return "§eScheduled backups are unavailable on this Fabric API version.";
        }

        McBackupConfig config = McBackupConfig.load();
        if (!config.schedulerEnabled) {
            return "§eNo scheduled backups.";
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
            formatGameplayDuration(ticksUntil)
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

    static long resolveCurrentWorldTick(MinecraftServer server) {
        return resolveWorldTick(server);
    }

    static String formatGameplayDuration(long ticksUntil) {
        long hours = ticksUntil / TICKS_PER_SCHEDULE_HOUR;
        long remainingTicks = ticksUntil % TICKS_PER_SCHEDULE_HOUR;
        long minutes = remainingTicks / 1200L;
        if (hours <= 0L && minutes <= 0L) {
            return "under 1 gameplay minute";
        }
        if (hours <= 0L) {
            return minutes + " gameplay minute(s)";
        }
        if (minutes == 0L) {
            return hours + " gameplay hour(s)";
        }
        return String.format("%d gameplay hour(s) + %d minute(s)", hours, minutes);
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