package com.example.mcbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Configuration for the McBackup mod.
 * 
 * Loads from config/mcbackup.json in the server directory.
 */
public class McBackupConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String WORLD_POLICY_FILE_NAME = ".mcbackupignore";
    private static final String ENVIRONMENT_POLICY_FILE_NAME = ".mcbackupignore.environment";
    private static final String WORLD_POLICY_TEMPLATE = String.join("\n",
        "# Additional McBackup world exclusions for the mod.",
        "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.",
        "# Later negated patterns can override earlier defaults, for example: !cache/",
        "# Example:",
        "# logs/",
        ""
    );
    private static final String ENVIRONMENT_POLICY_TEMPLATE = String.join("\n",
        "# Additional McBackup environment exclusions for the mod.",
        "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.",
        "# Later negated patterns can override earlier defaults, for example: !cache/",
        "# Example:",
        "# mods/some-large-cache/",
        ""
    );
    private static McBackupConfig instance;
    private static Path configFilePath;

    // Backup configuration
    public boolean backupEnabled = true;
    public String worldPath = null;  // Unused; actual world path comes from server API
    public String backupStore = "./mc_backups";
    public String tempCopyBase = null;
    public boolean validate = true;
    public String diffChain = "jump";
    public float diffThreshold = 0.5f;
    public boolean verbose = false;
    public boolean notifyOpsOnly = true;
    public boolean allowBackupsInHardcore = false;

    // Python process configuration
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
    public static synchronized McBackupConfig load() {
        if (instance != null) {
            return instance;
        }

        Path configDir = FabricLoader.getInstance().getConfigDir();
        Path configFile = configDir.resolve("mcbackup.json");
        configFilePath = configFile;

        if (Files.exists(configFile)) {
            try (FileReader reader = new FileReader(configFile.toFile())) {
                instance = GSON.fromJson(reader, McBackupConfig.class);
                McBackupMod.LOGGER.info("Loaded McBackup config from: {}", configFile);
                ensureDefaultPolicyFiles();
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to load McBackup config from {}: {}", configFile, e.getMessage());
                instance = new McBackupConfig();
                ensureDefaultPolicyFiles();
            }
        } else {
            instance = new McBackupConfig();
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
                McBackupMod.LOGGER.info("Created default McBackup config at: {}", configFile);
            }
            ensureDefaultPolicyFiles();
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Failed to save default McBackup config: {}", e.getMessage());
        }
    }

    private static void ensureDefaultPolicyFiles() {
        try {
            writePolicyFileIfMissing(getWorldPolicyFile(), WORLD_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentPolicyFile(), ENVIRONMENT_POLICY_TEMPLATE);
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Failed to create default McBackup policy files: {}", e.getMessage());
        }
    }

    private static void writePolicyFileIfMissing(Path path, String content) throws IOException {
        if (Files.exists(path)) {
            return;
        }
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        McBackupMod.LOGGER.info("Created default McBackup policy file at: {}", path);
    }

    public synchronized void save() {
        Path configFile = configFilePath;
        if (configFile == null) {
            Path configDir = FabricLoader.getInstance().getConfigDir();
            configFile = configDir.resolve("mcbackup.json");
            configFilePath = configFile;
        }

        try {
            Files.createDirectories(configFile.getParent());
            try (FileWriter writer = new FileWriter(configFile.toFile())) {
                GSON.toJson(this, writer);
            }
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Failed to save McBackup config to {}: {}", configFile, e.getMessage());
        }
    }

    /**
     * Get the backup store directory path.
     * Handles relative paths (relative to server root).
     */
    public File getBackupStoreDir() {
        Path store = Paths.get(backupStore);
        if (!store.isAbsolute() && backupStore.equals("./mc_backups")) {
            Path cwd = Paths.get(System.getProperty("user.dir")).normalize();
            if (cwd.getFileName() != null && cwd.getFileName().toString().equals("bin")) {
                Path parent = cwd.getParent();
                if (parent != null) {
                    return parent.resolve("mc_backups").toFile();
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

    public static String getDiffChain() {
        return load().diffChain;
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

    public static Path getPolicyDirectory() {
        return FabricLoader.getInstance().getConfigDir().resolve("mcbackup");
    }

    public static Path getWorldPolicyFile() {
        return getPolicyDirectory().resolve(WORLD_POLICY_FILE_NAME);
    }

    public static Path getEnvironmentPolicyFile() {
        return getPolicyDirectory().resolve(ENVIRONMENT_POLICY_FILE_NAME);
    }
}
