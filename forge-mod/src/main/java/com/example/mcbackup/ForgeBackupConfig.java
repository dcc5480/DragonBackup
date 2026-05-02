package com.example.mcbackup;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * JSON configuration for the Forge 1.7.10 McBackup mod.
 *
 * Config is stored at config/mcbackup.json relative to the server root.
 * Parallels McBackupConfig.java in the Fabric mod.
 */
public class ForgeBackupConfig {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String WORLD_POLICY_FILE_NAME = ".mcbackupignore";
    private static final String ENVIRONMENT_POLICY_FILE_NAME = ".mcbackupignore.environment";
    private static final String WORLD_POLICY_TEMPLATE = "# Additional McBackup world exclusions for the mod.\n"
        + "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.\n"
        + "# Later negated patterns can override earlier defaults, for example: !cache/\n"
        + "# Example:\n"
        + "# logs/\n";
    private static final String ENVIRONMENT_POLICY_TEMPLATE = "# Additional McBackup environment exclusions for the mod.\n"
        + "# Patterns use gitignore syntax and are applied in addition to the CLI defaults.\n"
        + "# Later negated patterns can override earlier defaults, for example: !cache/\n"
        + "# Example:\n"
        + "# mods/some-large-cache/\n";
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
    public boolean verbose         = false;
    public boolean notifyOpsOnly   = true;
    public boolean allowBackupsInHardcore = false;

    // ── Python process settings ────────────────────────────────────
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
        File configFile = new File(configDir, "mcbackup.json");
        configFileRef = configFile;

        if (configFile.exists()) {
            try (FileReader reader = new FileReader(configFile)) {
                instance = GSON.fromJson(reader, ForgeBackupConfig.class);
                McBackupMod.LOGGER.info("Loaded McBackup config from {}", configFile);
                ensureDefaultPolicyFiles();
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
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Could not create default policy files: {}", e.getMessage());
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

    public synchronized void save() {
        File configFile = configFileRef != null ? configFileRef : new File(new File("config"), "mcbackup.json");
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
}
