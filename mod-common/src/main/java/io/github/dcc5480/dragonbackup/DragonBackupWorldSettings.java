package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.ServerPlatform;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Per-world settings (schedule, last backup, progress history) in dragonbackup/dragonbackup-worlds.json. */
final class DragonBackupWorldSettings {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "dragonbackup-worlds.json";
    private static DragonBackupWorldSettings instance;

    /** Read from the file again at the next use. */
    static synchronized void forget() {
        instance = null;
    }
    private static Path filePath;

    private Map<String, StoredWorldSettings> worlds = new LinkedHashMap<String, StoredWorldSettings>();

    static synchronized ResolvedWorldSettings resolve(ServerPlatform server) {
        DragonBackupConfig defaults = DragonBackupConfig.load();
        String worldKey = BackupProcess.getCurrentWorldKey(server);
        if (worldKey == null) {
            return ResolvedWorldSettings.fromDefaults(null, defaults);
        }
        return loadStore().resolveForWorld(worldKey, defaults);
    }

    static synchronized void update(ServerPlatform server, Consumer<StoredWorldSettings> updater) {
        DragonBackupConfig defaults = DragonBackupConfig.load();
        String worldKey = BackupProcess.getCurrentWorldKey(server);
        if (worldKey == null) {
            return;
        }
        DragonBackupWorldSettings store = loadStore();
        StoredWorldSettings settings = store.ensureWorldSettings(worldKey, defaults);
        updater.accept(settings);
        store.save();
    }

    /** What earlier operations in this world measured, for progress estimates. */
    static final class ProgressHistory {
        /** Work per second by phase. */
        final Map<String, Double> rates;
        /** The last backup's work (-1: none yet). */
        final long backupWork;
        /** How long copying the world took (0: unknown). */
        final double copySeconds;

        ProgressHistory(Map<String, Double> rates, long backupWork, double copySeconds) {
            this.rates = rates;
            this.backupWork = backupWork;
            this.copySeconds = copySeconds;
        }
    }

    static synchronized ProgressHistory progressHistory(ServerPlatform server) {
        String worldKey = BackupProcess.getCurrentWorldKey(server);
        StoredWorldSettings settings = worldKey == null ? null : loadStore().worlds.get(worldKey);
        Map<String, Double> rates = new LinkedHashMap<String, Double>();
        if (settings != null && settings.workRates != null) {
            rates.putAll(settings.workRates);
        }
        long work = settings != null && settings.lastBackupWork != null ? settings.lastBackupWork.longValue() : -1L;
        double copy = settings != null && settings.lastCopySeconds != null ? settings.lastCopySeconds.doubleValue() : 0;
        return new ProgressHistory(rates, work, copy);
    }

    /** Records what an operation measured, averaged with what earlier ones did (see {@link #progressHistory}). */
    static void recordProgress(ServerPlatform server, final Map<String, Double> rates, final long backupWork, final double copySeconds) {
        update(server, settings -> {
            if (settings.workRates == null) {
                settings.workRates = new LinkedHashMap<String, Double>();
            }
            for (Map.Entry<String, Double> e : rates.entrySet()) {
                Double old = settings.workRates.get(e.getKey());
                settings.workRates.put(e.getKey(), old == null || old <= 0 ? e.getValue() : (old + e.getValue()) / 2);
            }
            if (backupWork >= 0) {
                settings.lastBackupWork = Long.valueOf(backupWork);
            }
            if (copySeconds >= 0) {
                settings.lastCopySeconds = Double.valueOf(copySeconds);
            }
        });
    }

    static boolean isSingleplayerServer(ServerPlatform server) {
        return server != null && server.isSingleplayer();
    }

    static boolean areBackupsAllowed(ServerPlatform server) {
        return !server.isHardcore() || DragonBackupConfig.load().allowBackupsInHardcore;
    }

    /** Notifications go only to players with Dragon Backup permission level 0 or more (a singleplayer host always has it). */
    static boolean shouldNotifyOpsOnly(ServerPlatform server) {
        return DragonBackupConfig.load().notifyOpsOnly;
    }

    private static synchronized DragonBackupWorldSettings loadStore() {
        if (instance != null) {
            return instance;
        }

        Path configDir = DragonBackupConfig.getConfigDirectory();
        Path legacyPath = configDir.resolve(FILE_NAME);
        filePath = DragonBackupConfig.getModDirectory().resolve(FILE_NAME);
        migrateLegacyStoreIfNeeded(legacyPath, filePath);
        if (!Files.exists(filePath) && Files.exists(legacyPath)) {
            filePath = legacyPath;
        }
        if (Files.exists(filePath)) {
            String problem;
            try (java.io.Reader reader = Files.newBufferedReader(filePath, java.nio.charset.StandardCharsets.UTF_8)) {
                instance = GSON.fromJson(reader, DragonBackupWorldSettings.class);
                problem = instance == null ? "it is empty" : null;
            } catch (IOException | RuntimeException e) {
                problem = String.valueOf(e.getMessage());
            }
            if (problem != null) {
                instance = new DragonBackupWorldSettings();
                Path aside = filePath.resolveSibling(FILE_NAME + ".damaged");
                Log.error("Failed to load world settings from {}: {}. Every world has the default schedule again; the file is kept as {}",
                    filePath, problem, aside.getFileName());
                try {
                    Files.move(filePath, aside, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    Log.warn("Could not rename {}: {}", filePath, e.getMessage());
                }
            }
        } else {
            instance = new DragonBackupWorldSettings();
        }

        if (instance.worlds == null) {
            instance.worlds = new LinkedHashMap<String, StoredWorldSettings>();
        }
        return instance;
    }

    private synchronized ResolvedWorldSettings resolveForWorld(String worldKey, DragonBackupConfig defaults) {
        return ensureWorldSettings(worldKey, defaults).resolve(worldKey, defaults);
    }

    private synchronized StoredWorldSettings ensureWorldSettings(String worldKey, DragonBackupConfig defaults) {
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
                filePath = DragonBackupConfig.getModDirectory().resolve(FILE_NAME);
            }
            BackupProcess.writeDurably(filePath, GSON.toJson(this));  // whole or not at all
        } catch (IOException e) {
            Log.error("Failed to save world settings to {}: {}", filePath, e.getMessage());
        }
    }

    private static void migrateLegacyStoreIfNeeded(Path legacyPath, Path newPath) {
        if (!Files.exists(legacyPath) || Files.exists(newPath)) {
            return;
        }

        try {
            Files.createDirectories(newPath.getParent());
            Files.move(legacyPath, newPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Log.info("Moved legacy world settings from {} to {}", legacyPath, newPath);
        } catch (IOException e) {
            Log.warn("Failed to move legacy world settings from {} to {}: {}", legacyPath, newPath, e.getMessage());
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

        static ResolvedWorldSettings fromDefaults(String worldKey, DragonBackupConfig defaults) {
            return new ResolvedWorldSettings(
                worldKey,
                defaults.schedulerEnabled,
                defaults.schedulerIntervalHours,
                Math.max(1, defaults.schedulerIntervalHours * 60),
                -1L,
                -1L,
                -1L,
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
        /** For progress estimates (see progressHistory). */
        Map<String, Double> workRates;
        Long lastBackupWork;
        Double lastCopySeconds;

        static StoredWorldSettings fromDefaults(DragonBackupConfig defaults) {
            StoredWorldSettings settings = new StoredWorldSettings();
            settings.schedulerEnabled = Boolean.valueOf(defaults.schedulerEnabled);
            settings.schedulerIntervalHours = Integer.valueOf(defaults.schedulerIntervalHours);
            settings.schedulerIntervalMinutes = Integer.valueOf(Math.max(1, defaults.schedulerIntervalHours * 60));
            settings.schedulerNextRunTick = Long.valueOf(-1L);
            settings.lastSuccessfulBackupCompletedAtMs = Long.valueOf(-1L);
            settings.lastSuccessfulBackupWorldTick = Long.valueOf(-1L);
            settings.scheduledBackupConsecutiveFailures = Integer.valueOf(0);
            return settings;
        }

        boolean backfillMissingDefaults(DragonBackupConfig defaults) {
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
                schedulerNextRunTick = Long.valueOf(-1L);
                changed = true;
            }
            if (lastSuccessfulBackupCompletedAtMs == null) {
                lastSuccessfulBackupCompletedAtMs = Long.valueOf(-1L);
                changed = true;
            }
            if (lastSuccessfulBackupWorldTick == null) {
                lastSuccessfulBackupWorldTick = Long.valueOf(-1L);
                changed = true;
            }
            if (scheduledBackupConsecutiveFailures == null) {
                scheduledBackupConsecutiveFailures = Integer.valueOf(0);
                changed = true;
            }
            return changed;
        }

        ResolvedWorldSettings resolve(String worldKey, DragonBackupConfig defaults) {
            int resolvedHours = schedulerIntervalHours != null ? schedulerIntervalHours.intValue() : defaults.schedulerIntervalHours;
            int fallbackMinutes = Math.max(1, resolvedHours * 60);
            return new ResolvedWorldSettings(
                worldKey,
                schedulerEnabled != null ? schedulerEnabled.booleanValue() : defaults.schedulerEnabled,
                resolvedHours,
                schedulerIntervalMinutes != null ? Math.max(1, schedulerIntervalMinutes.intValue()) : fallbackMinutes,
                schedulerNextRunTick != null ? schedulerNextRunTick.longValue() : -1L,
                lastSuccessfulBackupCompletedAtMs != null ? lastSuccessfulBackupCompletedAtMs.longValue() : -1L,
                lastSuccessfulBackupWorldTick != null ? lastSuccessfulBackupWorldTick.longValue() : -1L,
                scheduledBackupConsecutiveFailures != null ? Math.max(0, scheduledBackupConsecutiveFailures.intValue()) : 0
            );
        }
    }
}