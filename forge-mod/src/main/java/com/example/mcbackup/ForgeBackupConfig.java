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
    private static ForgeBackupConfig instance;

    // ── Backup settings ────────────────────────────────────────────
    public boolean backupEnabled   = true;
    /** Explicit world path override. If null, the mod auto-detects from server API. */
    public String  worldPath       = null;
    public String  backupStore     = "./backups";
    public String  tempCopyBase    = null;
    public boolean validate        = true;
    public String  diffChain       = "jump";
    public boolean verbose         = false;
    public boolean notifyOpsOnly   = true;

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

    // ──────────────────────────────────────────────────────────────

    public static synchronized ForgeBackupConfig load() {
        if (instance != null) return instance;

        File configDir  = new File("config");
        File configFile = new File(configDir, "mcbackup.json");

        if (configFile.exists()) {
            try (FileReader reader = new FileReader(configFile)) {
                instance = GSON.fromJson(reader, ForgeBackupConfig.class);
                McBackupMod.LOGGER.info("Loaded McBackup config from {}", configFile);
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to load config, using defaults: {}", e.getMessage());
                instance = new ForgeBackupConfig();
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
        } catch (IOException e) {
            McBackupMod.LOGGER.error("Could not write default config: {}", e.getMessage());
        }
    }

    public File getBackupStoreDir() {
        Path store = Paths.get(backupStore);
        if (!store.isAbsolute() && backupStore.equals("./backups")) {
            Path cwd = Paths.get(System.getProperty("user.dir")).normalize();
            if (cwd.getFileName() != null && "bin".equals(cwd.getFileName().toString())) {
                Path parent = cwd.getParent();
                if (parent != null) {
                    return parent.resolve("backups").toFile();
                }
            }
        }
        return store.isAbsolute() ? store.toFile() : new File(System.getProperty("user.dir"), backupStore);
    }

    public File getTempCopyBaseDir() {
        // If tempCopyBase is null/empty, or points to system temp dir, use backup-local temp
        String tmpDir = System.getProperty("java.io.tmpdir");
        if (tempCopyBase == null || tempCopyBase.isEmpty() || 
            (tmpDir != null && tempCopyBase.startsWith(tmpDir))) {
            return new File(getBackupStoreDir(), "temp-copies");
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
}
