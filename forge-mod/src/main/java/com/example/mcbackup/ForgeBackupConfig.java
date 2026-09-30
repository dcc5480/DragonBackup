package com.example.mcbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * JSON configuration for the Forge 1.7.10 McBackup mod.
 *
 * Config is stored at config/mcbackup/mcbackup.json relative to the server root.
 * Parallels McBackupConfig.java in the Fabric mod.
 */
public class ForgeBackupConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String WORLD_POLICY_FILE_NAME = ".mcbackupignore";
    private static final String ENVIRONMENT_POLICY_FILE_NAME = ".mcbackupignore.environment";
    private static final String WORLD_RESTORE_POLICY_FILE_NAME = ".mcbackupignore.restore";
    private static final String ENVIRONMENT_RESTORE_POLICY_FILE_NAME = ".mcbackupignore.environment.restore";
    private static final String[] DEFAULT_WORLD_PATTERNS = {
        "mc_backups/",
        ".temp-copies/",
        "_environments/",
        "__pycache__/",
        ".pytest_cache/",
        "[Cc]ache/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "latest.log"
    };
    private static final String[] DEFAULT_ENVIRONMENT_PATTERNS = {
        "mc_backups/",
        ".temp-copies/",
        "_environments/",
        "__pycache__/",
        ".pytest_cache/",
        "[Cc]ache/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "latest.log",
        "saves/",
        "world/",
        "world_nether/",
        "world_the_end/"
    };
    private static final String[] DEFAULT_WORLD_RESTORE_PATTERNS = {
        ".temp-copies/",
        "__pycache__/",
        ".pytest_cache/",
        "[Cc]ache/"
    };
    private static final String[] DEFAULT_ENVIRONMENT_RESTORE_PATTERNS = {
        ".temp-copies/",
        "__pycache__/",
        ".pytest_cache/",
        "[Cc]ache/"
    };
    private static final String WORLD_POLICY_TEMPLATE = buildPolicyTemplate(
        "# Additional McBackup world exclusions for the mod.",
        "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.",
        DEFAULT_WORLD_PATTERNS,
        "# logs/"
    );
    private static final String ENVIRONMENT_POLICY_TEMPLATE = buildPolicyTemplate(
        "# Additional McBackup environment exclusions for the mod.",
        "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.",
        DEFAULT_ENVIRONMENT_PATTERNS,
        "# mods/some-large-cache/"
    );
    private static final String WORLD_RESTORE_POLICY_TEMPLATE = buildPolicyTemplate(
        "# Additional McBackup world restore-preserve exclusions.",
        "# Paths matched here stay excluded during restore preservation, even if they were ignored for backups.",
        DEFAULT_WORLD_RESTORE_PATTERNS,
        "# session.lock"
    );
    private static final String ENVIRONMENT_RESTORE_POLICY_TEMPLATE = buildPolicyTemplate(
        "# Additional McBackup environment restore-preserve exclusions.",
        "# Environment restore preservation is reserved for a future round; this file is created now for convenience.",
        DEFAULT_ENVIRONMENT_RESTORE_PATTERNS,
        "# logs/"
    );
    private static ForgeBackupConfig instance;
    private static File configFileRef;

    // ── Backup settings ────────────────────────────────────────────
    public boolean backupEnabled   = true;
    /** Explicit world path override. If null, the mod auto-detects from server API. */
    public String  worldPath       = null;
    public String  backupStore     = "./mc_backups";
    public String  tempCopyBase    = null;
    public boolean validate        = true;
    public String  diffChain       = "jump";
    public boolean verbose         = true;
    public boolean notifyOpsOnly   = true;
    public boolean autoPruneTempCopies = true;
    public boolean backupAllWorldsBeforeEnvironmentRestore = true;
    public boolean allowBackupsInHardcore = false;
    /** Singleplayer: open the world again after a world restore (the game stays open either way). */
    public boolean reopenWorldAfterRestore = true;

    // ── Backup engine ─────────────────────────────────────────────
    /** "java" (built into the mod, default) or "python" (external Python engine; uses the settings below). */
    public String  backupEngine     = "java";
    /** Worker threads for the Java engine: 0 = automatic (the core count, at most 8). */
    public int     backupThreads    = 0;

    // ── Python process settings (only used when backupEngine is "python") ──
    /** Python executable or full path (e.g. "python3", "/usr/bin/python3"). */
    public String  pythonExecutable = "python3";
    /** Optional PYTHONPATH env var. Set if mcbackup is not on the system path. */
    public String  pythonPath       = null;
    public boolean autoSetupVenv    = false;
    public String  venvPath         = null;
    public String  projectRoot      = null;
    public boolean autoCloneRepo    = false;
    public String  gitExecutable    = "git";
    public String  repositoryUrl    = "https://github.com/dcc5480/Minecraft-Compression.git";

    // ── Scheduler settings ───────────────────────────────────────
    public boolean schedulerEnabled = false;
    public int     schedulerIntervalHours = 6;
    public long    schedulerNextRunTick = -1L;

    // ── Status tracking ─────────────────────────────────────────
    public long    lastSuccessfulBackupCompletedAtMs = -1L;
    public long    lastSuccessfulBackupWorldTick = -1L;

    // ──────────────────────────────────────────────────────────────

    public static synchronized ForgeBackupConfig load() {
        if (instance != null) return instance;

        File configDir  = new File("config");
        File legacyConfigFile = new File(configDir, "mcbackup.json");
        File configFile = getConfigFile(configDir);
        migrateLegacyConfigIfNeeded(legacyConfigFile, configFile);
        if (!configFile.exists() && legacyConfigFile.exists()) {
            configFile = legacyConfigFile;
        }
        configFileRef = configFile;

        if (configFile.exists()) {
            try (FileReader reader = new FileReader(configFile)) {
                instance = GSON.fromJson(reader, ForgeBackupConfig.class);
                if (instance == null) {
                    instance = new ForgeBackupConfig();
                }
                McBackupMod.LOGGER.info("Loaded McBackup config from {}", configFile);
                ensureDefaultPolicyFiles();
                instance.save();
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to load config, using defaults: {}", e.getMessage());
                instance = new ForgeBackupConfig();
                ensureDefaultPolicyFiles();
            }
        } else {
            instance = new ForgeBackupConfig();
            saveDefault(configFile);
        }

        return instance;
    }

    private static void saveDefault(File configFile) {
        configFile.getParentFile().mkdirs();
        try (FileWriter writer = new FileWriter(configFile)) {
            GSON.toJson(instance, writer);
            McBackupMod.LOGGER.info("Created default McBackup config at {}", configFile);
            ensureDefaultPolicyFiles();
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Could not write default config: {}", e.getMessage());
        }
    }

    private static void ensureDefaultPolicyFiles() {
        try {
            writePolicyFileIfMissing(getWorldPolicyFileStatic(), WORLD_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentPolicyFileStatic(), ENVIRONMENT_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getWorldRestorePolicyFileStatic(), WORLD_RESTORE_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentRestorePolicyFileStatic(), ENVIRONMENT_RESTORE_POLICY_TEMPLATE);
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Could not create default policy files: {}", e.getMessage());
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

    private static File getConfigDirectory(File rootConfigDir) {
        return new File(rootConfigDir, "mcbackup");
    }

    private static File getConfigFile(File rootConfigDir) {
        return new File(getConfigDirectory(rootConfigDir), "mcbackup.json");
    }

    private static void migrateLegacyConfigIfNeeded(File legacyConfigFile, File newConfigFile) {
        if (!legacyConfigFile.exists() || newConfigFile.exists()) {
            return;
        }

        try {
            File parent = newConfigFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.move(legacyConfigFile.toPath(), newConfigFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            McBackupMod.LOGGER.info("Moved legacy McBackup config from {} to {}", legacyConfigFile, newConfigFile);
        } catch (IOException e) {
            McBackupMod.LOGGER.warn("Failed to move legacy McBackup config from {} to {}: {}", legacyConfigFile, newConfigFile, e.getMessage());
        }
    }

    private static void writePolicyFileIfMissing(File file, String content) throws IOException {
        if (file.exists()) {
            return;
        }
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(content);
        }
        McBackupMod.LOGGER.info("Created default McBackup policy file at {}", file);
    }

    private static File getPolicyDirectoryStatic() {
        return new File(new File("config"), "mcbackup");
    }

    private static File getWorldPolicyFileStatic() {
        return new File(getPolicyDirectoryStatic(), WORLD_POLICY_FILE_NAME);
    }

    private static File getEnvironmentPolicyFileStatic() {
        return new File(getPolicyDirectoryStatic(), ENVIRONMENT_POLICY_FILE_NAME);
    }

    private static File getWorldRestorePolicyFileStatic() {
        return new File(getPolicyDirectoryStatic(), WORLD_RESTORE_POLICY_FILE_NAME);
    }

    private static File getEnvironmentRestorePolicyFileStatic() {
        return new File(getPolicyDirectoryStatic(), ENVIRONMENT_RESTORE_POLICY_FILE_NAME);
    }

    public synchronized void save() {
        File configFile = configFileRef != null ? configFileRef : getConfigFile(new File("config"));
        File parent = configFile.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }

        try (FileWriter writer = new FileWriter(configFile)) {
            GSON.toJson(this, writer);
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Could not save config: {}", e.getMessage());
        }
    }

    public File getBackupStoreDir() {
        Path store = Paths.get(backupStore);
        if (!store.isAbsolute() && backupStore.equals("./mc_backups")) {
            Path cwd = Paths.get(System.getProperty("user.dir")).normalize();
            if (cwd.getFileName() != null && "bin".equals(cwd.getFileName().toString())) {
                Path parent = cwd.getParent();
                if (parent != null) {
                    return parent.resolve("mc_backups").toFile();
                }
            }
        }
        return store.isAbsolute() ? store.toFile() : new File(System.getProperty("user.dir"), backupStore);
    }

    public File getTempCopyBaseDir() {
        if (tempCopyBase == null || tempCopyBase.isEmpty()) {
            return new File(getBackupStoreDir(), ".temp-copies");
        }

        Path temp = Paths.get(tempCopyBase);
        return temp.isAbsolute() ? temp.toFile() : new File(System.getProperty("user.dir"), tempCopyBase);
    }

    public File getProjectRootDir() {
        if (projectRoot != null && !projectRoot.isEmpty()) {
            Path path = Paths.get(projectRoot);
            return path.isAbsolute() ? path.toFile() : new File(System.getProperty("user.dir"), projectRoot);
        }
        return new File(System.getProperty("user.dir"), "Minecraft-Compression");
    }

    public File getWorldPolicyFile() {
        return getWorldPolicyFileStatic();
    }

    public File getEnvironmentPolicyFile() {
        return getEnvironmentPolicyFileStatic();
    }

    public File getWorldRestorePolicyFile() {
        return getWorldRestorePolicyFileStatic();
    }

    public File getEnvironmentRestorePolicyFile() {
        return getEnvironmentRestorePolicyFileStatic();
    }

    public File getStoreLogsDir(String worldName) {
        File logsDir = new File(new File(getBackupStoreDir(), worldName), "logs");
        if (!logsDir.exists()) {
            logsDir.mkdirs();
        }
        return logsDir;
    }

    public File getNotifyDirectory(String worldName) {
        File notifyDir = new File(getStoreLogsDir(worldName), "notify");
        if (!notifyDir.exists()) {
            notifyDir.mkdirs();
        }
        return notifyDir;
    }
}
