package com.example.mcbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

final class McBackupWorldSettings {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "mcbackup-worlds.json";
    private static final String[] SERVER_WORLD_METHOD_NAMES = new String[] {"getWorlds", "method_3738", "method_28304"};
    private static final String[] SERVER_OVERWORLD_METHOD_NAMES = new String[] {"getOverworld", "method_30002"};
    private static final String[] WORLD_PROPERTIES_METHOD_NAMES = new String[] {"getLevelProperties", "method_8401", "method_9003", "getSaveProperties"};
    private static McBackupWorldSettings instance;
    private static Path filePath;

    private Map<String, StoredWorldSettings> worlds = new LinkedHashMap<String, StoredWorldSettings>();

    static synchronized ResolvedWorldSettings resolve(MinecraftServer server) {
        McBackupConfig defaults = McBackupConfig.load();
        String worldKey = BackupProcess.getCurrentWorldKey(server);
        if (worldKey == null) {
            return ResolvedWorldSettings.fromDefaults(null, defaults);
        }
        return loadStore().resolveForWorld(worldKey, defaults);
    }

    static synchronized void update(MinecraftServer server, Consumer<StoredWorldSettings> updater) {
        McBackupConfig defaults = McBackupConfig.load();
        String worldKey = BackupProcess.getCurrentWorldKey(server);
        if (worldKey == null) {
            return;
        }
        McBackupWorldSettings store = loadStore();
        StoredWorldSettings settings = store.ensureWorldSettings(worldKey, defaults);
        updater.accept(settings);
        store.save();
    }

    static boolean isSingleplayerServer(MinecraftServer server) {
        if (server == null) {
            return false;
        }

        Boolean dedicated = invokeBooleanMethod(server, "isDedicated", "isDedicatedServer", "method_3816");
        if (dedicated != null) {
            return !dedicated.booleanValue();
        }

        Boolean singleplayer = invokeBooleanMethod(server, "isSingleplayer", "isIntegratedServerRunning", "isHost");
        if (singleplayer != null) {
            return singleplayer.booleanValue();
        }

        String className = server.getClass().getName().toLowerCase();
        if (className.contains("integrated")) {
            return true;
        }
        if (className.contains("dedicated")) {
            return false;
        }
        return false;
    }

    static boolean isHardcoreWorld(MinecraftServer server) {
        Object properties = resolveWorldProperties(server);
        if (properties == null) {
            return false;
        }

        Boolean hardcore = invokeBooleanMethod(properties, "isHardcore", "isHardcoreMode", "isHardcoreEnabled");
        if (hardcore != null) {
            return hardcore.booleanValue();
        }

        for (Method method : properties.getClass().getMethods()) {
            if (method.getParameterCount() != 0 || method.getReturnType() != boolean.class) {
                continue;
            }
            if (!method.getName().toLowerCase().contains("hardcore")) {
                continue;
            }
            try {
                method.setAccessible(true);
                return ((Boolean) method.invoke(properties)).booleanValue();
            } catch (Exception ignored) {
            }
        }

        for (Field field : properties.getClass().getDeclaredFields()) {
            if (field.getType() != boolean.class || !field.getName().toLowerCase().contains("hardcore")) {
                continue;
            }
            try {
                field.setAccessible(true);
                return field.getBoolean(properties);
            } catch (Exception ignored) {
            }
        }

        return false;
    }

    static boolean areBackupsAllowed(MinecraftServer server) {
        return !isHardcoreWorld(server) || McBackupConfig.load().allowBackupsInHardcore;
    }

    static boolean shouldNotifyOpsOnly(MinecraftServer server) {
        return McBackupConfig.load().notifyOpsOnly && !isSingleplayerServer(server);
    }

    private static synchronized McBackupWorldSettings loadStore() {
        if (instance != null) {
            return instance;
        }

        Path configDir = FabricLoader.getInstance().getConfigDir();
        Path legacyPath = configDir.resolve(FILE_NAME);
        filePath = configDir.resolve("mcbackup").resolve(FILE_NAME);
        migrateLegacyStoreIfNeeded(legacyPath, filePath);
        if (!Files.exists(filePath) && Files.exists(legacyPath)) {
            filePath = legacyPath;
        }
        if (Files.exists(filePath)) {
            try (FileReader reader = new FileReader(filePath.toFile())) {
                instance = GSON.fromJson(reader, McBackupWorldSettings.class);
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to load world settings from {}: {}", filePath, e.getMessage());
                instance = new McBackupWorldSettings();
            }
        } else {
            instance = new McBackupWorldSettings();
        }

        if (instance.worlds == null) {
            instance.worlds = new LinkedHashMap<String, StoredWorldSettings>();
        }
        return instance;
    }

    private synchronized ResolvedWorldSettings resolveForWorld(String worldKey, McBackupConfig defaults) {
        return ensureWorldSettings(worldKey, defaults).resolve(worldKey, defaults);
    }

    private synchronized StoredWorldSettings ensureWorldSettings(String worldKey, McBackupConfig defaults) {
        StoredWorldSettings settings = worlds.get(worldKey);
        if (settings == null) {
            settings = StoredWorldSettings.fromDefaults(defaults);
            worlds.put(worldKey, settings);
            save();
            return settings;
        }

        if (settings.backfillMissingDefaults(defaults)) {
            save();
        }
        return settings;
    }

    private synchronized void save() {
        try {
            if (filePath == null) {
                filePath = FabricLoader.getInstance().getConfigDir().resolve("mcbackup").resolve(FILE_NAME);
            }
            Files.createDirectories(filePath.getParent());
            try (FileWriter writer = new FileWriter(filePath.toFile())) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Failed to save world settings to {}: {}", filePath, e.getMessage());
        }
    }

    private static void migrateLegacyStoreIfNeeded(Path legacyPath, Path newPath) {
        if (!Files.exists(legacyPath) || Files.exists(newPath)) {
            return;
        }

        try {
            Files.createDirectories(newPath.getParent());
            Files.move(legacyPath, newPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            McBackupMod.LOGGER.info("Moved legacy world settings from {} to {}", legacyPath, newPath);
        } catch (IOException e) {
            McBackupMod.LOGGER.warn("Failed to move legacy world settings from {} to {}: {}", legacyPath, newPath, e.getMessage());
        }
    }

    private static Object resolveWorldProperties(MinecraftServer server) {
        if (server == null) {
            return null;
        }

        for (String methodName : WORLD_PROPERTIES_METHOD_NAMES) {
            try {
                Method method = server.getClass().getMethod(methodName);
                method.setAccessible(true);
                Object result = method.invoke(server);
                if (result != null) {
                    return result;
                }
            } catch (Exception ignored) {
            }
        }

        Object world = resolvePrimaryWorld(server);
        if (world == null) {
            return null;
        }

        for (String methodName : WORLD_PROPERTIES_METHOD_NAMES) {
            try {
                Method method = world.getClass().getMethod(methodName);
                method.setAccessible(true);
                Object result = method.invoke(world);
                if (result != null) {
                    return result;
                }
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private static Object resolvePrimaryWorld(MinecraftServer server) {
        for (String methodName : SERVER_OVERWORLD_METHOD_NAMES) {
            try {
                Method method = server.getClass().getMethod(methodName);
                method.setAccessible(true);
                Object result = method.invoke(server);
                if (result != null) {
                    return result;
                }
            } catch (Exception ignored) {
            }
        }

        for (String methodName : SERVER_WORLD_METHOD_NAMES) {
            try {
                Method method = server.getClass().getMethod(methodName);
                method.setAccessible(true);
                Object result = method.invoke(server);
                if (result instanceof Collection<?>) {
                    Collection<?> worlds = (Collection<?>) result;
                    if (!worlds.isEmpty()) {
                        return worlds.iterator().next();
                    }
                }
                if (result instanceof Iterable<?>) {
                    for (Object world : (Iterable<?>) result) {
                        return world;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        for (Field field : server.getClass().getDeclaredFields()) {
            try {
                field.setAccessible(true);
                Object result = field.get(server);
                if (result instanceof Iterable<?>) {
                    for (Object world : (Iterable<?>) result) {
                        return world;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private static Boolean invokeBooleanMethod(Object target, String... methodNames) {
        for (String methodName : methodNames) {
            try {
                Method method = target.getClass().getMethod(methodName);
                if (method.getParameterCount() != 0 || method.getReturnType() != boolean.class) {
                    continue;
                }
                method.setAccessible(true);
                return (Boolean) method.invoke(target);
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static final class ResolvedWorldSettings {
        final String worldKey;
        final boolean schedulerEnabled;
        final int schedulerIntervalHours;
        final int schedulerIntervalMinutes;
        final long schedulerNextRunTick;
        final long lastSuccessfulBackupCompletedAtMs;
        final long lastSuccessfulBackupWorldTick;
        final int scheduledBackupConsecutiveFailures;

        private ResolvedWorldSettings(
            String worldKey,
            boolean schedulerEnabled,
            int schedulerIntervalHours,
            int schedulerIntervalMinutes,
            long schedulerNextRunTick,
            long lastSuccessfulBackupCompletedAtMs,
            long lastSuccessfulBackupWorldTick,
            int scheduledBackupConsecutiveFailures
        ) {
            this.worldKey = worldKey;
            this.schedulerEnabled = schedulerEnabled;
            this.schedulerIntervalHours = schedulerIntervalHours;
            this.schedulerIntervalMinutes = schedulerIntervalMinutes;
            this.schedulerNextRunTick = schedulerNextRunTick;
            this.lastSuccessfulBackupCompletedAtMs = lastSuccessfulBackupCompletedAtMs;
            this.lastSuccessfulBackupWorldTick = lastSuccessfulBackupWorldTick;
            this.scheduledBackupConsecutiveFailures = scheduledBackupConsecutiveFailures;
        }

        static ResolvedWorldSettings fromDefaults(String worldKey, McBackupConfig defaults) {
            return new ResolvedWorldSettings(
                worldKey,
                defaults.schedulerEnabled,
                defaults.schedulerIntervalHours,
                Math.max(1, defaults.schedulerIntervalHours * 60),
                defaults.schedulerNextRunTick,
                defaults.lastSuccessfulBackupCompletedAtMs,
                defaults.lastSuccessfulBackupWorldTick,
                0
            );
        }
    }

    static final class StoredWorldSettings {
        Boolean schedulerEnabled;
        Integer schedulerIntervalHours;
        Integer schedulerIntervalMinutes;
        Long schedulerNextRunTick;
        Long lastSuccessfulBackupCompletedAtMs;
        Long lastSuccessfulBackupWorldTick;
        Integer scheduledBackupConsecutiveFailures;

        static StoredWorldSettings fromDefaults(McBackupConfig defaults) {
            StoredWorldSettings settings = new StoredWorldSettings();
            settings.schedulerEnabled = Boolean.valueOf(defaults.schedulerEnabled);
            settings.schedulerIntervalHours = Integer.valueOf(defaults.schedulerIntervalHours);
            settings.schedulerIntervalMinutes = Integer.valueOf(Math.max(1, defaults.schedulerIntervalHours * 60));
            settings.schedulerNextRunTick = Long.valueOf(defaults.schedulerNextRunTick);
            settings.lastSuccessfulBackupCompletedAtMs = Long.valueOf(defaults.lastSuccessfulBackupCompletedAtMs);
            settings.lastSuccessfulBackupWorldTick = Long.valueOf(defaults.lastSuccessfulBackupWorldTick);
            settings.scheduledBackupConsecutiveFailures = Integer.valueOf(0);
            return settings;
        }

        boolean backfillMissingDefaults(McBackupConfig defaults) {
            boolean changed = false;
            if (schedulerEnabled == null) {
                schedulerEnabled = Boolean.valueOf(defaults.schedulerEnabled);
                changed = true;
            }
            if (schedulerIntervalHours == null) {
                schedulerIntervalHours = Integer.valueOf(defaults.schedulerIntervalHours);
                changed = true;
            }
            if (schedulerIntervalMinutes == null) {
                int baseHours = schedulerIntervalHours != null ? schedulerIntervalHours.intValue() : defaults.schedulerIntervalHours;
                schedulerIntervalMinutes = Integer.valueOf(Math.max(1, baseHours * 60));
                changed = true;
            }
            if (schedulerNextRunTick == null) {
                schedulerNextRunTick = Long.valueOf(defaults.schedulerNextRunTick);
                changed = true;
            }
            if (lastSuccessfulBackupCompletedAtMs == null) {
                lastSuccessfulBackupCompletedAtMs = Long.valueOf(defaults.lastSuccessfulBackupCompletedAtMs);
                changed = true;
            }
            if (lastSuccessfulBackupWorldTick == null) {
                lastSuccessfulBackupWorldTick = Long.valueOf(defaults.lastSuccessfulBackupWorldTick);
                changed = true;
            }
            if (scheduledBackupConsecutiveFailures == null) {
                scheduledBackupConsecutiveFailures = Integer.valueOf(0);
                changed = true;
            }
            return changed;
        }

        ResolvedWorldSettings resolve(String worldKey, McBackupConfig defaults) {
            int resolvedHours = schedulerIntervalHours != null ? schedulerIntervalHours.intValue() : defaults.schedulerIntervalHours;
            int fallbackMinutes = Math.max(1, resolvedHours * 60);
            return new ResolvedWorldSettings(
                worldKey,
                schedulerEnabled != null ? schedulerEnabled.booleanValue() : defaults.schedulerEnabled,
                resolvedHours,
                schedulerIntervalMinutes != null ? Math.max(1, schedulerIntervalMinutes.intValue()) : fallbackMinutes,
                schedulerNextRunTick != null ? schedulerNextRunTick.longValue() : defaults.schedulerNextRunTick,
                lastSuccessfulBackupCompletedAtMs != null ? lastSuccessfulBackupCompletedAtMs.longValue() : defaults.lastSuccessfulBackupCompletedAtMs,
                lastSuccessfulBackupWorldTick != null ? lastSuccessfulBackupWorldTick.longValue() : defaults.lastSuccessfulBackupWorldTick,
                scheduledBackupConsecutiveFailures != null ? Math.max(0, scheduledBackupConsecutiveFailures.intValue()) : 0
            );
        }
    }
}