package io.github.dcc5480.dragonbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * Configuration for the DragonBackup mod.
 *
 * Loads from dragonbackup/dragonbackup.json in the loader's config directory (config/ on modded
 * servers and clients; the plugin's data folder on Bukkit), set by the platform at startup.
 */
public class DragonBackupConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String WORLD_POLICY_FILE_NAME = ".dragonbackupignore";
    private static final String ENVIRONMENT_POLICY_FILE_NAME = ".dragonbackupignore.environment";
    private static final String WORLD_RESTORE_POLICY_FILE_NAME = ".dragonbackupignore.restore";
    private static final String ENVIRONMENT_RESTORE_POLICY_FILE_NAME = ".dragonbackupignore.environment.restore";
    private static final String[] DEFAULT_WORLD_PATTERNS = {
        "dragon_backups/",
        ".temp-copies/",
        "_environments/",
        "__pycache__/",
        ".pytest_cache/",
        "[Cc]ache/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "*DO_NOT_SEND*",
        "*DO_NOT_SHARE*",
        "*do_not_send*",
        "*do_not_share*"
    };
    private static final String[] DEFAULT_ENVIRONMENT_PATTERNS = {
        "dragon_backups/",
        ".temp-copies/",
        "_environments/",
        "__pycache__/",
        ".pytest_cache/",
        "[Cc]ache/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "*DO_NOT_SEND*",
        "*DO_NOT_SHARE*",
        "*do_not_send*",
        "*do_not_share*",
        "/saves/",
        "/world/",
        "/world_nether/",
        "/world_the_end/",
        "/launcher_accounts*.json",
        "/launcher_msa_credentials*.bin",
        "/launcher_profiles*.json"
    };
    // Restore rules (see backup_policy.py): kept through a restore, then dropped ("!").
    private static final String[] DEFAULT_WORLD_RESTORE_PATTERNS = {
        "dragon_backups/",
        "_environments/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "*DO_NOT_SEND*",
        "*DO_NOT_SHARE*",
        "*do_not_send*",
        "*do_not_share*",
        "dragonbackup-ops.json",
        "!.temp-copies/",
        "!__pycache__/",
        "!.pytest_cache/",
        "![Cc]ache/"
    };
    private static final String[] DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = {
        "dragon_backups/",
        "_environments/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "*DO_NOT_SEND*",
        "*DO_NOT_SHARE*",
        "*do_not_send*",
        "*do_not_share*",
        "dragonbackup-ops.json",
        "/saves/",
        "/world/",
        "/world_nether/",
        "/world_the_end/",
        "/launcher_accounts*.json",
        "/launcher_msa_credentials*.bin",
        "/launcher_profiles*.json",
        "/config/dragonbackup/",
        "/plugins/DragonBackup/",
        "!.temp-copies/",
        "!__pycache__/",
        "!.pytest_cache/",
        "![Cc]ache/"
    };
    private static final String WORLD_POLICY_TEMPLATE = buildPolicyTemplate(
        "# Additional DragonBackup world exclusions for the mod.",
        "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.",
        DEFAULT_WORLD_PATTERNS,
        "# logs/"
    );
    private static final String ENVIRONMENT_POLICY_TEMPLATE = buildPolicyTemplate(
        "# Additional DragonBackup environment exclusions for the mod.",
        "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.",
        DEFAULT_ENVIRONMENT_PATTERNS,
        "# mods/some-large-cache/"
    );
    private static final String WORLD_RESTORE_POLICY_TEMPLATE = buildPolicyTemplate(
        "# What persists through a world restore: everything backups leave out, and the paths named here (the current",
        "# ones replace the snapshot's, even if backups keep them). !pattern drops a path instead.",
        DEFAULT_WORLD_RESTORE_PATTERNS,
        "# data/somemod_settings.dat"
    );
    private static final String ENVIRONMENT_RESTORE_POLICY_TEMPLATE = buildPolicyTemplate(
        "# What persists through an environment restore: everything backups leave out, and the paths named here (the current",
        "# ones replace the snapshot's, even if backups keep them). !pattern drops a path instead.",
        DEFAULT_ENVIRONMENT_RESTORE_PATTERNS,
        "# config/somemod/accounts.json"
    );
    private static DragonBackupConfig instance;
    private static Path configFilePath;
    private static volatile Path configDirectory = java.nio.file.Paths.get("config");
    private static volatile Path modDirectory;

    // Backup configuration
    public boolean backupEnabled = true;
    public String worldPath = null;  // Unused; actual world path comes from server API
    public String backupStore = "./dragon_backups";
    public String tempCopyBase = null;
    public boolean validate = true;
    public float diffThreshold = 0.5f;
    public boolean verbose = true;
    // Notifications in chat only for players with Dragon Backup permission level 0 (false: everyone).
    public boolean notifyOpsOnly = true;
    // Permissions: the lowest Minecraft op level for each Dragon Backup permission level, 0 to 4
    // (0 info and notifications, 1 chunk range backups, 2 backups, 3 chunk range restores,
    // 4 restores and pruning; -1 or 5: no op level reaches that level or those above it).
    // dragonbackup-ops.json overrides it per player; see docs/guide.md.
    public int[] minecraftOpLevels = {2, 3, 3, 4, 4};
    // Singleplayer instead: the level of a player who joins a world opened to LAN with cheats
    // allowed (Minecraft makes them all op level 4); without cheats they have none.
    public int lanGuestLevel = 0;
    // Largest side, in chunks, of a chunk range backup by a level 1 player (-1: no limit).
    public int chunkRangeBackupLimit = 32;
    // Largest side, in chunks, of a chunk range restore by a level 3 player (-1: no limit).
    public int chunkRangeRestoreLimit = 32;
    // Record the name and UUID of the player who asked for each backup or restore in the
    // backup (shown by /dragonbackup info). Off: only whether a player, the console or the
    // schedule did.
    public boolean recordInitiator = true;
    public boolean autoPruneTempCopies = true;
    public boolean backupAllWorldsBeforeEnvironmentRestore = true;
    public boolean allowBackupsInHardcore = false;
    // Singleplayer: open the world again after a world restore (the game stays open either way).
    public boolean reopenWorldAfterRestore = true;

    // Backup engine: "java" (built into the mod, default) or "python" (external Python
    // engine from the Minecraft-Compression repository; uses the Python settings below).
    public String backupEngine = "java";
    // Worker threads for the Java engine: 0 = automatic (half the CPU cores, at most 8).
    public int backupThreads = 0;

    // Python process configuration (only used when backupEngine is "python")
    public String pythonExecutable = "python3";  // python executable (or full path)
    public String pythonPath = null;             // PYTHONPATH env var, if needed
    public boolean autoSetupVenv = false;        // create/use venv automatically on first backup
    public String venvPath = null;               // optional absolute/relative path to venv dir
    public String projectRoot = null;            // optional path to Minecraft-Compression repository root
    public boolean autoCloneRepo = false;        // clone Minecraft-Compression automatically if missing
    public String gitExecutable = "git";        // git executable used for auto-clone
    public String repositoryUrl = "https://github.com/dcc5480/Minecraft-Compression.git";

    // Scheduler configuration
    public boolean schedulerEnabled = false;
    public int schedulerIntervalHours = 6;
    public long schedulerNextRunTick = -1L;

    // Status tracking
    public long lastSuccessfulBackupCompletedAtMs = -1L;
    public long lastSuccessfulBackupWorldTick = -1L;

    /**
     * Load configuration from config file.
     * Creates default config if file doesn't exist.
     */
    public static synchronized DragonBackupConfig load() {
        if (instance != null) {
            return instance;
        }

        Path configDir = configDirectory;
        Path legacyConfigFile = configDir.resolve("dragonbackup.json");
        Path configFile = getConfigFilePath(configDir);
        migrateLegacyConfigIfNeeded(legacyConfigFile, configFile);
        if (!Files.exists(configFile) && Files.exists(legacyConfigFile)) {
            configFile = legacyConfigFile;
        }
        configFilePath = configFile;

        if (Files.exists(configFile)) {
            try (FileReader reader = new FileReader(configFile.toFile())) {
                instance = GSON.fromJson(reader, DragonBackupConfig.class);
                if (instance == null) {
                    instance = new DragonBackupConfig();
                }
                Log.info("Loaded DragonBackup config from: {}", configFile);
                ensureDefaultPolicyFiles();
                instance.save();
            } catch (IOException e) {
                Log.error("Failed to load DragonBackup config from {}: {}", configFile, e.getMessage());
                instance = new DragonBackupConfig();
                ensureDefaultPolicyFiles();
            }
        } else {
            instance = new DragonBackupConfig();
            saveDefault(configFile);
        }

        return instance;
    }

    /**
     * Save default configuration to config file.
     */
    private static void saveDefault(Path configFile) {
        try {
            Files.createDirectories(configFile.getParent());
            try (FileWriter writer = new FileWriter(configFile.toFile())) {
                GSON.toJson(instance, writer);
                Log.info("Created default DragonBackup config at: {}", configFile);
            }
            ensureDefaultPolicyFiles();
        } catch (IOException e) {
            Log.error("Failed to save default DragonBackup config: {}", e.getMessage());
        }
    }

    private static void ensureDefaultPolicyFiles() {
        try {
            writePolicyFileIfMissing(getWorldPolicyFile(), WORLD_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentPolicyFile(), ENVIRONMENT_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getWorldRestorePolicyFile(), WORLD_RESTORE_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentRestorePolicyFile(), ENVIRONMENT_RESTORE_POLICY_TEMPLATE);
        } catch (IOException e) {
            Log.error("Failed to create default DragonBackup policy files: {}", e.getMessage());
        }
    }

    private static String buildPolicyTemplate(String title, String description, String[] defaultPatterns, String exampleLine) {
        StringBuilder builder = new StringBuilder();
        builder.append(title).append("\n");
        builder.append(description).append("\n");
        builder.append("# Later negated patterns can override earlier defaults, for example: !cache/\n");
        builder.append("# Built-in defaults (commented out for reference):\n");
        for (String pattern : defaultPatterns) {
            builder.append("# ").append(pattern).append("\n");
        }
        builder.append("# Example:\n");
        builder.append(exampleLine).append("\n");
        return builder.toString();
    }

    private static Path getConfigFilePath(Path configDir) {
        return getModDirectory().resolve("dragonbackup.json");
    }

    private static void migrateLegacyConfigIfNeeded(Path legacyConfigFile, Path newConfigFile) {
        if (!Files.exists(legacyConfigFile) || Files.exists(newConfigFile)) {
            return;
        }

        try {
            Files.createDirectories(newConfigFile.getParent());
            Files.move(legacyConfigFile, newConfigFile, StandardCopyOption.REPLACE_EXISTING);
            Log.info("Moved legacy DragonBackup config from {} to {}", legacyConfigFile, newConfigFile);
        } catch (IOException e) {
            Log.warn("Failed to move legacy DragonBackup config from {} to {}: {}", legacyConfigFile, newConfigFile, e.getMessage());
        }
    }

    private static void writePolicyFileIfMissing(Path path, String content) throws IOException {
        if (Files.exists(path)) {
            return;
        }
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        Log.info("Created default DragonBackup policy file at: {}", path);
    }

    public synchronized void save() {
        Path configFile = configFilePath;
        if (configFile == null) {
            Path configDir = configDirectory;
            configFile = getConfigFilePath(configDir);
            configFilePath = configFile;
        }

        try {
            Files.createDirectories(configFile.getParent());
            try (FileWriter writer = new FileWriter(configFile.toFile())) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            Log.error("Failed to save DragonBackup config to {}: {}", configFile, e.getMessage());
        }
    }

    /**
     * Get the backup store directory path.
     * Handles relative paths (relative to server root).
     */
    public File getBackupStoreDir() {
        Path store = Paths.get(backupStore);
        if (!store.isAbsolute() && backupStore.equals("./dragon_backups")) {
            Path cwd = Paths.get(System.getProperty("user.dir")).normalize();
            if (cwd.getFileName() != null && cwd.getFileName().toString().equals("bin")) {
                Path parent = cwd.getParent();
                if (parent != null) {
                    return parent.resolve("dragon_backups").toFile();
                }
            }
        }

        if (store.isAbsolute()) {
            return store.toFile();
        } else {
            // Relative to server dir
            return new File(System.getProperty("user.dir"), backupStore);
        }
    }

    /**
     * Get the temp copy base directory.
     */
    public File getTempCopyBaseDir() {
        if (tempCopyBase == null || tempCopyBase.isEmpty()) {
            return new File(getBackupStoreDir(), ".temp-copies");
        }

        Path temp = Paths.get(tempCopyBase);
        if (temp.isAbsolute()) {
            return temp.toFile();
        } else {
            return new File(System.getProperty("user.dir"), tempCopyBase);
        }
    }

    // Getters for convenience
    public static boolean isEnabled() {
        return load().backupEnabled;
    }

    public static String getBackupStore() {
        return load().getBackupStoreDir().getAbsolutePath();
    }

    public static String getTempCopyBase() {
        return load().getTempCopyBaseDir().getAbsolutePath();
    }

    public static boolean shouldValidate() {
        return load().validate;
    }

    public static boolean isVerbose() {
        return load().verbose;
    }

    public static boolean shouldNotifyOpsOnly() {
        return load().notifyOpsOnly;
    }

    public File getStoreLogsDir(String worldName) {
        File logsDir = new File(new File(getBackupStoreDir(), worldName), "logs");
        if (!logsDir.exists()) {
            logsDir.mkdirs();
        }
        return logsDir;
    }

    /** Notification and progress files kept per store; older ones are deleted. */
    static final int KEPT_NOTIFY_FILES = 20;

    public File getNotifyDirectory(String worldName) {
        File notifyDir = new File(getStoreLogsDir(worldName), "notify");
        if (!notifyDir.exists()) {
            notifyDir.mkdirs();
        }
        pruneNotifyFiles(notifyDir);
        return notifyDir;
    }

    /**
     * Each backup and restore leaves a small JSON file here for the game to read. Keep the
     * newest successful runs only; a failure's file (any other status, or unreadable) is
     * kept for good, since nobody may notice the failure until much later. Every run's
     * outcome is also in the store log.
     */
    static void pruneNotifyFiles(File notifyDir) {
        File[] files = notifyDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null || files.length <= KEPT_NOTIFY_FILES) {
            return;
        }
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        int kept = 0;
        for (File file : files) {
            if (!isSuccessNotification(file)) {
                continue;
            }
            if (++kept > KEPT_NOTIFY_FILES) {
                file.delete();
            }
        }
    }

    private static boolean isSuccessNotification(File file) {
        try (FileReader reader = new FileReader(file)) {
            com.google.gson.JsonElement json = new com.google.gson.JsonParser().parse(reader);
            return json.isJsonObject() && json.getAsJsonObject().has("status")
                && "success".equals(json.getAsJsonObject().get("status").getAsString());
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean shouldAutoSetupVenv() {
        return load().autoSetupVenv;
    }

    public static String getVenvPath() {
        return load().venvPath;
    }

    public static String getProjectRoot() {
        return load().projectRoot;
    }

    public static boolean shouldAutoCloneRepo() {
        return load().autoCloneRepo;
    }

    public static String getGitExecutable() {
        return load().gitExecutable;
    }

    public static String getRepositoryUrl() {
        return load().repositoryUrl;
    }

    /** The loader's config directory; the mod's files go in its dragonbackup/ subfolder. */
    public static synchronized void setConfigDirectory(Path directory) {
        configDirectory = directory;
        modDirectory = null;
        instance = null;
    }

    /**
     * Puts the mod's files directly in this folder instead of {@code <config>/dragonbackup/}
     * (a Bukkit plugin's data folder). The config directory becomes its parent.
     */
    public static synchronized void setModDirectory(Path directory) {
        Path parent = directory.toAbsolutePath().getParent();
        configDirectory = parent != null ? parent : directory;
        modDirectory = directory;
        instance = null;
    }

    public static Path getConfigDirectory() {
        return configDirectory;
    }

    /** Where the mod's own files (configuration, policies, world settings) live. */
    public static Path getModDirectory() {
        Path dir = modDirectory;
        return dir != null ? dir : configDirectory.resolve("dragonbackup");
    }

    public static Path getPolicyDirectory() {
        return getModDirectory();
    }

    public static Path getWorldPolicyFile() {
        return getPolicyDirectory().resolve(WORLD_POLICY_FILE_NAME);
    }

    public static Path getEnvironmentPolicyFile() {
        return getPolicyDirectory().resolve(ENVIRONMENT_POLICY_FILE_NAME);
    }

    public static Path getWorldRestorePolicyFile() {
        return getPolicyDirectory().resolve(WORLD_RESTORE_POLICY_FILE_NAME);
    }

    public static Path getEnvironmentRestorePolicyFile() {
        return getPolicyDirectory().resolve(ENVIRONMENT_RESTORE_POLICY_FILE_NAME);
    }
}
