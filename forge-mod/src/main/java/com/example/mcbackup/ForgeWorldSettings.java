package com.example.mcbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

final class ForgeWorldSettings {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "mcbackup-worlds.json";
    private static ForgeWorldSettings instance;
    private static File fileRef;

    private Map<String, StoredWorldSettings> worlds = new LinkedHashMap<String, StoredWorldSettings>();

    static synchronized ResolvedWorldSettings resolve(MinecraftServer server) {
        ForgeBackupConfig defaults = ForgeBackupConfig.load();
        String worldKey = ForgeBackupProcess.getCurrentWorldKey(server);
        if (worldKey == null) {
            return ResolvedWorldSettings.fromDefaults(null, defaults);
        }
        return loadStore().resolveForWorld(worldKey, defaults);
    }

    static synchronized void update(MinecraftServer server, Consumer<StoredWorldSettings> updater) {
        ForgeBackupConfig defaults = ForgeBackupConfig.load();
        String worldKey = ForgeBackupProcess.getCurrentWorldKey(server);
        if (worldKey == null) {
            return;
        }
        ForgeWorldSettings store = loadStore();
        StoredWorldSettings settings = store.ensureWorldSettings(worldKey, defaults);
        updater.accept(settings);
        store.save();
    }

    static boolean isSingleplayerServer(MinecraftServer server) {
        return server != null && server.isSinglePlayer();
    }

    static boolean isHardcoreWorld(MinecraftServer server) {
        if (server == null || server.worldServers == null || server.worldServers.length == 0) {
            return false;
        }
        WorldServer overworld = server.worldServers[0];
        return overworld != null && overworld.getWorldInfo() != null && overworld.getWorldInfo().isHardcoreModeEnabled();
    }

    static boolean areBackupsAllowed(MinecraftServer server) {
        return !isHardcoreWorld(server) || ForgeBackupConfig.load().allowBackupsInHardcore;
    }

    static boolean shouldNotifyOpsOnly(MinecraftServer server) {
        return ForgeBackupConfig.load().notifyOpsOnly && !isSingleplayerServer(server);
    }

    private static synchronized ForgeWorldSettings loadStore() {
        if (instance != null) {
            return instance;
        }

        File rootConfigDir = new File("config");
        File legacyFile = new File(rootConfigDir, FILE_NAME);
        fileRef = new File(new File(rootConfigDir, "mcbackup"), FILE_NAME);
        migrateLegacyStoreIfNeeded(legacyFile, fileRef);
        if (!fileRef.exists() && legacyFile.exists()) {
            fileRef = legacyFile;
        }
        if (fileRef.exists()) {
            try (FileReader reader = new FileReader(fileRef)) {
                instance = GSON.fromJson(reader, ForgeWorldSettings.class);
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to load world settings from {}: {}", fileRef, e.getMessage());
                instance = new ForgeWorldSettings();
            }
        } else {
            instance = new ForgeWorldSettings();
        }

        if (instance.worlds == null) {
            instance.worlds = new LinkedHashMap<String, StoredWorldSettings>();
        }
        return instance;
    }

    private synchronized ResolvedWorldSettings resolveForWorld(String worldKey, ForgeBackupConfig defaults) {
        return ensureWorldSettings(worldKey, defaults).resolve(worldKey, defaults);
    }

    private synchronized StoredWorldSettings ensureWorldSettings(String worldKey, ForgeBackupConfig defaults) {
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
            if (fileRef == null) {
                fileRef = new File(new File(new File("config"), "mcbackup"), FILE_NAME);
            }
            File parent = fileRef.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            try (FileWriter writer = new FileWriter(fileRef)) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Failed to save world settings to {}: {}", fileRef, e.getMessage());
        }
    }

    private static void migrateLegacyStoreIfNeeded(File legacyFile, File newFile) {
        if (!legacyFile.exists() || newFile.exists()) {
            return;
        }

        try {
            File parent = newFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.move(legacyFile.toPath(), newFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            McBackupMod.LOGGER.info("Moved legacy world settings from {} to {}", legacyFile, newFile);
        } catch (IOException e) {
            McBackupMod.LOGGER.warn("Failed to move legacy world settings from {} to {}: {}", legacyFile, newFile, e.getMessage());
        }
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

        static ResolvedWorldSettings fromDefaults(String worldKey, ForgeBackupConfig defaults) {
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

        static StoredWorldSettings fromDefaults(ForgeBackupConfig defaults) {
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

        boolean backfillMissingDefaults(ForgeBackupConfig defaults) {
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

        ResolvedWorldSettings resolve(String worldKey, ForgeBackupConfig defaults) {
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