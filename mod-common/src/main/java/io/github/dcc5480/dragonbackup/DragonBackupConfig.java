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
    // Rule files, in <mod directory>/rules/ (gitignore syntax). Early development versions kept
    // them as dot files in the mod directory; they are moved once.
    private static final String RULES_DIRECTORY = "rules";
    private static final String WORLD_POLICY_FILE_NAME = "world-backup.txt";
    private static final String ENVIRONMENT_POLICY_FILE_NAME = "environment-backup.txt";
    private static final String WORLD_RESTORE_POLICY_FILE_NAME = "world-restore.txt";
    private static final String ENVIRONMENT_RESTORE_POLICY_FILE_NAME = "environment-restore.txt";
    private static final String[][] LEGACY_RULE_FILES = {
        {".dragonbackupignore", WORLD_POLICY_FILE_NAME},
        {".dragonbackupignore.environment", ENVIRONMENT_POLICY_FILE_NAME},
        {".dragonbackupignore.restore", WORLD_RESTORE_POLICY_FILE_NAME},
        {".dragonbackupignore.environment.restore", ENVIRONMENT_RESTORE_POLICY_FILE_NAME},
    };
    /** A world's own rules (core's ScanPolicy.FOLDER_RULES, Preserve.FOLDER_RESTORE_RULES). */
    private static final String WORLD_OWN_RULES = "dragonbackup/rules/backup.txt";
    private static final String WORLD_OWN_RESTORE_RULES = "dragonbackup/rules/restore.txt";
    private static final String[] DEFAULT_WORLD_PATTERNS = {
        "?*.log",
        "?*.log.gz",
        "?/playerdata/",
        "?/players/",
        "?/advancements/",
        "?/stats/",
        "dragon_backups/",
        ".temp-copies/",
        "_environments/",
        "[Bb]ackup/",
        "[Bb]ackups/",
        "*DO_NOT_SEND*",
        "*DO_NOT_SHARE*",
        "*do_not_send*",
        "*do_not_share*"
    };
    private static final String[] DEFAULT_ENVIRONMENT_PATTERNS = {
        "?*.log",
        "?*.log.gz",
        "?logs/",
        "?crash-reports/",
        "?/debug/",
        "?/usercache.json",
        "?/usernamecache.json",
        "?/ops.json",
        "?/whitelist.json",
        "?/banned-players.json",
        "?/banned-ips.json",
        "?/ops.txt",
        "?/white-list.txt",
        "?/banned-players.txt",
        "?/banned-ips.txt",
        "?/servers.dat",
        "?/servers.dat_old",
        "?/command_history.txt",
        "?/screenshots/",
        "?/journeymap/data/mp/",
        "?/XaeroWaypoints/Multiplayer_*",
        "?/XaeroWorldMap/Multiplayer_*",
        "?/xaero/minimap/Multiplayer_*",
        "?/xaero/world-map/Multiplayer_*",
        "?/mods/VoxelMods/voxelMap/cache/",
        "?/voxelmap/cache/",
        "?/plugins/Essentials/userdata/",
        "?/plugins/AuthMe/",
        "?/config/dragonbackup/",
        "?/plugins/DragonBackup/",
        "dragon_backups/",
        ".temp-copies/",
        "_environments/",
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
        "/cache/",
        "/coretweaks/cache/",
        "/config/dragonbackup/cli/",
        "/plugins/DragonBackup/cli/",
        "/xaero/world-map/*/*/cache*/",
        "/xaero/world-map/*/*/caves/*/cache*/",
        "/launcher_*",
        ".ReAuth.cfg",
        "/config/oauth.cfg",
        "/.dragonbackup-restore-sessions/"
    };
    // Restore rules (see core's Preserve.java): kept through a restore, then dropped ("!").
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
        "/dragonbackup/",
        "!.temp-copies/"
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
        "/dragonbackup/",
        "/saves/",
        "/world/",
        "/world_nether/",
        "/world_the_end/",
        "/launcher_*",
        ".ReAuth.cfg",
        "/config/oauth.cfg",
        "/config/dragonbackup/",
        "/plugins/DragonBackup/",
        "/.dragonbackup-restore-sessions/",
        "!.temp-copies/",
        "!/coretweaks/cache/",
        "!/xaero/world-map/*/*/cache*/",
        "!/xaero/world-map/*/*/caves/*/cache*/"
    };
    /**
     * The version whose defaults and syntax the rule files' comments describe. Files are
     * written once and never updated, so the line says which version wrote them (a test keeps
     * this equal to every build's mod_version).
     */
    static final String RULES_VERSION = "0.9.0";
    private static final String WRITTEN_BY =
        "# Written by Dragon Backup " + RULES_VERSION + ": the comments describe that version's defaults and syntax\n"
        + "# (this file is not updated by later versions; see the guide for the current ones).\n";
    private static final String SYNTAX =
        "# One pattern per line, as in a .gitignore file: \"cache/\" is a folder of that name anywhere,\n"
        + "# \"/logs/\" only at the top, \"*.zip\" files by name. A line starting with \"!\" makes an\n"
        + "# exception: it takes back what an earlier pattern (or a built-in default) said. Order\n"
        + "# matters: when several lines match a path, the last one decides, so an exception must\n"
        + "# come after the line it overrides. Lines starting with # are comments.\n";
    private static final String ALWAYS_LEFT_OUT =
        "# Always left out, whatever the rules: session.lock (the game's lock) and .DS_Store,\n"
        + "# Thumbs.db and desktop.ini (the system's folder views).\n";
    private static final String NEVER_CARRIED_OVER =
        "# Backups never hold session.lock (the game's lock) or .DS_Store, Thumbs.db and\n"
        + "# desktop.ini (the system's folder views), and a restore does not carry them over:\n"
        + "# the game and the system make them again.\n";
    private static final String PRIVATE_SYNTAX =
        "# A line starting with \"?\" backs a path up in the store's private part instead\n"
        + "# (private/store, beside the store's other private data): a copy of the store without\n"
        + "# private/ restores everything else. \"!?\" backs it up in the store itself again; a\n"
        + "# later \"!\" un-ignores without changing which. Write \"\\?\" for a name starting with \"?\".\n";
    private static final String CHUNK_NAMES =
        "# Region files (also a world copy's, or a map mod's) and level.dat stay in the store itself\n"
        + "# unless a \"?\" rule names them, and their chunks can hold player names and UUIDs (signs,\n"
        + "# books, item names, pets' owners); the command-line tool's rewrite replaces them.\n";
    private static final String FOLLOW_SYNTAX =
        "# Symbolic links (and Windows junctions) are backed up as links, not what they lead to.\n"
        + "# A line starting with \">\" names links to back up through instead, as if what they lead\n"
        + "# to were here (\">region\", \">/mods\"); a restore then makes a folder or file in the link's\n"
        + "# place, or with restoreThroughLinks restores through the link. Only these shared rule\n"
        + "# files go through links, never a world's own. Write \"\\>\" for a name starting with \">\".\n";
    private static final String WORLD_POLICY_TEMPLATE = buildPolicyTemplate(
        "# What Dragon Backup leaves out of world backups, in every world.",
        SYNTAX + ALWAYS_LEFT_OUT + PRIVATE_SYNTAX + CHUNK_NAMES + FOLLOW_SYNTAX
            + "#\n"
            + "# Each world also has its own rules, which come after these and can override them:\n"
            + "# <world folder>/dragonbackup/rules/backup.txt (and restore.txt). Environment backups use\n"
            + "# environment-backup.txt; what a restore keeps is in the *-restore.txt files.",
        DEFAULT_WORLD_PATTERNS,
        "# logs/"
    );
    private static final String ENVIRONMENT_POLICY_TEMPLATE = buildPolicyTemplate(
        "# What Dragon Backup leaves out of game folder (environment) backups: the folder holding\n"
            + "# mods/ and config/, or the server folder. World folders are always left out (worlds\n"
            + "# have their own backups).",
        SYNTAX + ALWAYS_LEFT_OUT + PRIVATE_SYNTAX + CHUNK_NAMES + FOLLOW_SYNTAX
            + "#\n"
            + "# World backups use world-backup.txt; what a restore keeps is in environment-restore.txt.",
        DEFAULT_ENVIRONMENT_PATTERNS,
        "# mods/some-large-cache/"
    );
    private static final String RESTORE_RULES =
        "# A restore puts the backup in place of the current folder, then carries over from the\n"
        + "# current folder everything backups leave out, and every path a pattern here names (even\n"
        + "# though backups keep it: the current version wins). A line starting with \"!\" drops a path\n"
        + "# instead, even one backups leave out. What is carried over replaces the backup's copy\n"
        + "# whole; nothing is ever merged.\n";
    private static final String WORLD_RESTORE_POLICY_TEMPLATE = buildPolicyTemplate(
        "# What persists through a world restore, in every world.",
        RESTORE_RULES + SYNTAX + NEVER_CARRIED_OVER
            + "#\n"
            + "# Each world can add its own: <world folder>/dragonbackup/rules/restore.txt.",
        DEFAULT_WORLD_RESTORE_PATTERNS,
        "# data/somemod_settings.dat"
    );
    private static final String ENVIRONMENT_RESTORE_POLICY_TEMPLATE = buildPolicyTemplate(
        "# What persists through a game folder (environment) restore.",
        RESTORE_RULES + SYNTAX + NEVER_CARRIED_OVER,
        DEFAULT_ENVIRONMENT_RESTORE_PATTERNS,
        "# config/somemod/accounts.json"
    );
    private static final String WORLD_OWN_RULES_TEMPLATE =
        "# What Dragon Backup leaves out of this world's backups, besides the rules for every\n"
        + "# world (world-backup.txt in Dragon Backup's config folder, config/dragonbackup/rules/ or\n"
        + "# plugins/DragonBackup/rules/), which come first: a rule here can override them. This\n"
        + "# file is backed up with the world, so the rules travel with it.\n"
        + WRITTEN_BY
        + SYNTAX + ALWAYS_LEFT_OUT + PRIVATE_SYNTAX + CHUNK_NAMES + FOLLOW_SYNTAX
        + "#\n"
        + "# Example:\n"
        + "# data/somemod_cache/\n";
    private static final String WORLD_OWN_RESTORE_RULES_TEMPLATE =
        "# What persists through a restore of this world, besides the rules for every world\n"
        + "# (world-restore.txt in Dragon Backup's config folder), which come first.\n"
        + WRITTEN_BY
        + RESTORE_RULES + SYNTAX + NEVER_CARRIED_OVER
        + "#\n"
        + "# Example:\n"
        + "# data/somemod_settings.dat\n";
    private static DragonBackupConfig instance;
    private static Path configFilePath;
    private static volatile Path configDirectory = java.nio.file.Paths.get("config");
    private static volatile Path modDirectory;

    // Backup configuration
    public boolean backupEnabled = true;
    public String worldPath = null;  // Unused; actual world path comes from server API
    public String backupStore = "./dragon_backups";
    public String tempCopyBase = null;
    // Set once the one-time note that backups inside the game folder go with it (a launcher's
    // "Delete Pack" or reinstall) has been shown.
    public boolean storeLocationNoticeShown = false;
    public boolean validate = true;
    // Read every file at every backup. By default a file whose size and modification time are
    // as the last backup found them is not read again, except in turn (each backup reads
    // about 1/24 of such files, those read longest ago), when it was modified shortly before
    // that backup, or after a validation found a difference.
    public boolean readAllFiles = false;
    // A backup cut off before it finished (the game or computer stopped mid-backup): false
    // deletes what it wrote; true keeps it as a partial snapshot ("Partial: cut-off backup"),
    // the backup before it with what it wrote, which only the command line restores.
    public boolean keepCutOffBackups = false;
    // Folders that each hold a mirror of every store: a second, complete copy (another drive,
    // a network share, a synced folder), brought up to date after each backup and restorable
    // as the store is. Laid out as backupStore (<folder>/<world>, <folder>/_environments/<name>);
    // relative to the game folder, or elsewhere in a folder per game as backupStore is. A mirror
    // that cannot be updated (a drive not connected) is a warning; the next backup catches up.
    public java.util.List<String> mirrorFolders = new java.util.ArrayList<String>();
    // Every this many hours, a mirror is checked in the background after its sync (verify all
    // --deep: every snapshot rebuilt and checked against its recorded hashes); 0: never.
    public int mirrorVerifyHours = 24;
    // After a backup, in the background at low priority: the jar entries it kept as they are in
    // the jar (those the store had no older version of) are stored decompressed instead, about
    // 15% less space for a large modpack's game folder; restoring those jars then takes longer
    // (each entry is compressed again). false: kept as they are (restores as fast as copies).
    public boolean recompressJars = true;
    public float diffThreshold = 0.5f;
    public boolean verbose = true;
    // Notifications in chat only for players with Dragon Backup permission level 0 (false: everyone).
    public boolean notifyOpsOnly = true;
    // Scheduled backups tell no one when they start and finish (problems are still shown);
    // /dragonbackup quiet on|off changes it. Manual backups always say.
    public boolean quietScheduledBackups = false;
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
    // /dragonbackup info names the player who asked for each backup or restore. Off: only
    // whether a player, the console or the schedule did. The name and UUID are recorded
    // either way, in the store's private/ folder.
    public boolean showInitiator = true;
    // Symbolic links (and junctions, as links) in a backup that point outside the restored
    // folder. "off": the restore is refused, naming them, so none is lost unnoticed; "ignore":
    // restored without them; "on": made again too. Links that stay inside it are always made
    // again; "on" only for your own backups, as a store from someone else could point the
    // game at a file elsewhere.
    public String restoreOutsideLinks = "off";
    // A world folder that is itself a symbolic link (or junction) to a folder elsewhere. A
    // link that came with a world or pack from someone else could lead anywhere, and a
    // restore would move aside, and later delete, the folder it leads to. "off": backups and
    // restores of such a world are refused, naming the link; "backup": it is backed up
    // through the link, restores are refused; "on": restores too, into the folder the link
    // leads to, and the link stays. Only for links you made yourself.
    public String linkedWorlds = "off";
    // Links (and junctions) a ">" rule in the shared rule files names, which backups go
    // through: off, a restore puts a folder (or file) of its own in the link's place and
    // leaves what the link leads to as it was; on, it restores what the link leads to, and
    // the link stays. Rules in a world's or game folder's own rule files never count. Only
    // for links you made yourself.
    public boolean restoreThroughLinks = false;
    // Before 2026-11: true is linkedWorlds "on". Read once, then left out of the file.
    private Boolean restoreLinkedWorlds;
    public boolean autoPruneTempCopies = true;
    public boolean backupAllWorldsBeforeEnvironmentRestore = true;
    public boolean allowBackupsInHardcore = false;
    // Singleplayer: open the world again after a world restore (the game stays open either way).
    public boolean reopenWorldAfterRestore = true;

    // Worker threads for the backup engine during backups: 0 = automatic (2, or 1 on a computer
    // with fewer than 4 cores, so the game keeps up).
    public int backupThreads = 0;
    // Worker threads for the backup engine during restores: 0 = automatic (half the CPU cores,
    // at most 8: nobody plays during a restore, and more threads restore diffs much faster).
    public int restoreThreads = 0;
    // The backup engine's memory limit in MB (it runs as its own Java process, which ends after
    // each backup or restore): 0 = Java's default, a quarter of the computer's memory.
    public int engineMemoryMB = 1024;

    // Scheduler configuration
    public boolean schedulerEnabled = true;
    public int schedulerIntervalHours = 1;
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
                if (Boolean.TRUE.equals(instance.restoreLinkedWorlds) && "off".equals(instance.linkedWorlds)) {
                    instance.linkedWorlds = "on";
                }
                instance.restoreLinkedWorlds = null;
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
            for (String[] names : LEGACY_RULE_FILES) {
                moveIfMissing(getModDirectory().resolve(names[0]), getRulesDirectory().resolve(names[1]));
            }
            writePolicyFileIfMissing(getWorldPolicyFile(), WORLD_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentPolicyFile(), ENVIRONMENT_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getWorldRestorePolicyFile(), WORLD_RESTORE_POLICY_TEMPLATE);
            writePolicyFileIfMissing(getEnvironmentRestorePolicyFile(), ENVIRONMENT_RESTORE_POLICY_TEMPLATE);
        } catch (IOException e) {
            Log.error("Failed to create default DragonBackup policy files: {}", e.getMessage());
        }
    }

    /**
     * Creates a world's own rule files (and moves its rule files from before they moved into
     * dragonbackup/rules/). Run before each backup and restore of the world.
     */
    public static void ensureWorldRuleFiles(Path worldRoot) {
        if (worldRoot == null) {
            return;
        }
        try {
            moveIfMissing(worldRoot.resolve(".dragonbackupignore"), worldRoot.resolve(WORLD_OWN_RULES));
            moveIfMissing(worldRoot.resolve(".dragonbackupignore.restore"), worldRoot.resolve(WORLD_OWN_RESTORE_RULES));
            writePolicyFileIfMissing(worldRoot.resolve(WORLD_OWN_RULES), WORLD_OWN_RULES_TEMPLATE);
            writePolicyFileIfMissing(worldRoot.resolve(WORLD_OWN_RESTORE_RULES), WORLD_OWN_RESTORE_RULES_TEMPLATE);
        } catch (IOException e) {
            Log.warn("Could not create the world's rule files in {}: {}", worldRoot, e.getMessage());
        }
    }

    /**
     * Moves a rule file from its old name. One holding only comments (an untouched template)
     * has no rules: it is deleted, and the current template is written instead.
     */
    private static void moveIfMissing(Path from, Path to) throws IOException {
        if (!Files.isRegularFile(from) || Files.exists(to)) {
            return;
        }
        boolean rules = false;
        for (String line : Files.readAllLines(from, StandardCharsets.UTF_8)) {
            String t = line.trim();
            rules |= !t.isEmpty() && !t.startsWith("#");
        }
        if (!rules) {
            Files.delete(from);
            return;
        }
        Files.createDirectories(to.getParent());
        Files.move(from, to);
        Log.info("Moved DragonBackup rule file {} to {}", from, to);
    }

    private static String buildPolicyTemplate(String title, String description, String[] defaultPatterns, String exampleLine) {
        StringBuilder builder = new StringBuilder();
        builder.append(title).append("\n");
        builder.append(WRITTEN_BY);
        builder.append(description.endsWith("\n") ? description : description + "\n");
        builder.append("#\n");
        builder.append("# Built-in defaults (always applied first; a \"!\" rule here can take one back):\n");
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

    /** The config file (dragonbackup.json), once loaded. */
    public static synchronized Path getConfigFile() {
        load();
        return configFilePath;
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
     * Where the backups are: the folder store-location.json records, or else where
     * backupStore says (see StoreLocation; a changed backupStore is moved by StoreMove).
     */
    public File getBackupStoreDir() {
        Path inUse = StoreLocation.inUse();
        return (inUse != null ? inUse : getConfiguredStoreDir()).toFile();
    }

    /**
     * Where backupStore says the backups go: relative to the game or server folder, or an
     * absolute path, which outside the game folder gets a folder per game folder.
     */
    public Path getConfiguredStoreDir() {
        return StoreLocation.configured(backupStore);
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
        // The store's private folder (core's PrivateData): status files name folders on this machine.
        File logsDir = new File(new File(new File(getBackupStoreDir(), worldName), "private"), "logs");
        // Never inside a missing store outside the game folder: that would make it again (StoreLocation.unavailable).
        if (!logsDir.exists() && StoreLocation.unavailable() == null) {
            logsDir.mkdirs();
        }
        return logsDir;
    }

    /** Notification and progress files kept per store; older ones are deleted. */
    static final int KEPT_NOTIFY_FILES = 20;

    public File getNotifyDirectory(String worldName) {
        File notifyDir = new File(getStoreLogsDir(worldName), "notify");
        if (!notifyDir.exists() && notifyDir.getParentFile().isDirectory()) {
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

    /** restoreOutsideLinks as the engine takes it: off, ignore or on (true and false as on and off; anything else, off). */
    /** --mirror FOLDER for each mirrorFolders entry, resolved (StoreLocation.mirror). */
    public java.util.List<String> mirrorArguments() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (mirrorFolders != null) {
            for (String folder : mirrorFolders) {
                if (folder != null && !folder.trim().isEmpty()) {
                    out.add("--mirror");
                    out.add(StoreLocation.mirror(folder.trim()).toAbsolutePath().toString());
                }
            }
        }
        return out;
    }

    public String outsideLinksMode() {
        String mode = restoreOutsideLinks == null ? "off" : restoreOutsideLinks.trim().toLowerCase(java.util.Locale.ROOT);
        if (mode.equals("true")) {
            return "on";
        }
        if (mode.equals("ignore") || mode.equals("on")) {
            return mode;
        }
        if (!mode.equals("off") && !mode.equals("false")) {
            Log.warn("restoreOutsideLinks is \"{}\", not off, ignore or on: taken as off", restoreOutsideLinks);
        }
        return "off";
    }

    /** linkedWorlds: off, backup or on (true and false as on and off; anything else, off). */
    public String linkedWorldsMode() {
        String mode = linkedWorlds == null ? "off" : linkedWorlds.trim().toLowerCase(java.util.Locale.ROOT);
        if (mode.equals("true")) {
            return "on";
        }
        if (mode.equals("backup") || mode.equals("on")) {
            return mode;
        }
        if (!mode.equals("off") && !mode.equals("false")) {
            Log.warn("linkedWorlds is \"{}\", not off, backup or on: taken as off", linkedWorlds);
        }
        return "off";
    }

    /** The loader's config directory; the mod's files go in its dragonbackup/ subfolder. */
    public static synchronized void setConfigDirectory(Path directory) {
        configDirectory = directory;
        modDirectory = null;
        instance = null;
        StoreLocation.reset();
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
        StoreLocation.reset();
    }

    public static Path getConfigDirectory() {
        return configDirectory;
    }

    /** Where the mod's own files (configuration, policies, world settings) live. */
    public static Path getModDirectory() {
        Path dir = modDirectory;
        return dir != null ? dir : configDirectory.resolve("dragonbackup");
    }

    /** Where the rule files are: rules/ in the mod directory. */
    public static Path getRulesDirectory() {
        return getModDirectory().resolve(RULES_DIRECTORY);
    }

    public static Path getWorldPolicyFile() {
        return getRulesDirectory().resolve(WORLD_POLICY_FILE_NAME);
    }

    public static Path getEnvironmentPolicyFile() {
        return getRulesDirectory().resolve(ENVIRONMENT_POLICY_FILE_NAME);
    }

    public static Path getWorldRestorePolicyFile() {
        return getRulesDirectory().resolve(WORLD_RESTORE_POLICY_FILE_NAME);
    }

    public static Path getEnvironmentRestorePolicyFile() {
        return getRulesDirectory().resolve(ENVIRONMENT_RESTORE_POLICY_FILE_NAME);
    }
}
