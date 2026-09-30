package com.example.mcbackup;

import cpw.mods.fml.common.FMLCommonHandler;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.WorldServer;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.TimeUnit;

/**
 * Backup lifecycle for Forge 1.7.10.
 *
 * Mirrors the Fabric BackupProcess but uses 1.7.10 MCP/Forge APIs:
 *  - MinecraftServer.getServer()   (static accessor)
 *  - server.worldServers[]         (array of loaded WorldServer instances)
 *  - world.disableLevelSaving      (boolean field — pauses chunk writes)
 *  - server.saveAllWorlds(false)   (flush dirty chunks before copy)
 *  - ServerConfigurationManager    (player list + ops check)
 *
 * NOTE: In 1.7.10 Forge, the /mcbackup command is dispatched from the MAIN
 * server thread, so the save-off/flush can happen synchronously here before
 * handing off to the background thread — no CompletableFuture is needed.
 */
public class ForgeBackupProcess {
    enum ScheduledBackupStartResult {
        STARTED,
        SKIPPED_ALREADY_RUNNING,
        BLOCKED
    }

    private static volatile BackupTask currentTask = null;
    private static volatile AllWorldBackupTask currentAllWorldTask = null;
    private static volatile EnvironmentBackupTask currentEnvironmentTask = null;
    private static volatile RestoreTask currentRestoreTask = null;
    private static final String RESTORE_STATE_FILE_PREFIX = "mcbackup_restore_state_";
    private static final String ORPHAN_MANIFEST_FILE_NAME = "orphaned-data.json";
    private static volatile long lastSuccessfulBackupCompletedAtMs = -1L;
    private static volatile long lastSuccessfulBackupWorldTick = -1L;
    private static final double SPACE_WARNING_FRACTION = 0.25;
    private static final long SPACE_WARNING_HEADROOM = 5L * 1024L * 1024L * 1024L;
    private static final List<String> pendingStartupNotifications = new ArrayList<String>();
    private static final long RESTORE_PROGRESS_POLL_INTERVAL_MS = 5000L;
    private static final long RESTORE_PROGRESS_ANNOUNCE_INTERVAL_MS = 60000L;
    private static final String RESTORE_PROGRESS_FILE_PREFIX = "mcbackup_progress_";
    private static final int SCHEDULED_BACKUP_FAILURE_WARNING_THRESHOLD = 3;
    private static final String SCHEDULED_BACKUP_SKIP_MESSAGE = "\u00a7e[McBackup] Scheduled backup skipped because another backup is already running. It will try again at the next scheduled time.";
    private static final String SCHEDULED_BACKUP_FAILURE_WARNING = "\u00a7c[McBackup] Warning: the last three scheduled backups have failed. Stopping the game/server during a backup will cancel it.";

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            BackupTask task = currentTask;
            if (task != null) {
                task.abortForShutdown();
            }
        }, "McBackup-Forge-Shutdown"));
    }

    public static synchronized void startBackup(MinecraftServer server) {
        startBackup(server, null);
    }

    public static synchronized void startBackup(MinecraftServer server, String snapshotName) {
        if (currentRestoreTask != null && currentRestoreTask.isRunning()) return;
        if (currentAllWorldTask != null && currentAllWorldTask.isRunning()) return;
        if (currentEnvironmentTask != null && currentEnvironmentTask.isRunning()) return;
        if (currentTask != null && currentTask.isAlive()) return;
        currentTask = new BackupTask(server, snapshotName, false);
        currentTask.disableSaving();
        currentTask.start();
    }

    static synchronized ScheduledBackupStartResult startScheduledBackup(MinecraftServer server) {
        if (isRunning()) {
            broadcastServerMessage(server, SCHEDULED_BACKUP_SKIP_MESSAGE, ForgeWorldSettings.shouldNotifyOpsOnly(server));
            McBackupMod.LOGGER.warn("Scheduled backup skipped because another backup is already running.");
            return ScheduledBackupStartResult.SKIPPED_ALREADY_RUNNING;
        }
        if (isRestoreRunning()) {
            return ScheduledBackupStartResult.BLOCKED;
        }

        currentTask = new BackupTask(server, "Scheduled backup", true);
        currentTask.disableSaving();
        currentTask.start();
        return ScheduledBackupStartResult.STARTED;
    }

    private static void broadcastServerMessage(MinecraftServer server, String message, boolean opsOnly) {
        if (server == null || server.getConfigurationManager() == null || message == null || message.isEmpty()) {
            return;
        }

        for (Object obj : server.getConfigurationManager().playerEntityList) {
            if (obj instanceof EntityPlayerMP) {
                EntityPlayerMP player = (EntityPlayerMP) obj;
                if (!opsOnly || player.canCommandSenderUseCommand(2, "mcbackup")) {
                    player.addChatMessage(McBackupMod.formatChatMessage(message));
                }
            }
        }
    }

    public static synchronized boolean startAllWorldBackups(MinecraftServer server, String snapshotName) {
        if (isOperationRunning()) return false;
        currentAllWorldTask = new AllWorldBackupTask(server, snapshotName);
        currentAllWorldTask.start();
        return true;
    }

    public static synchronized boolean startEnvironmentBackup(MinecraftServer server, String snapshotName) {
        if (isOperationRunning()) return false;
        currentEnvironmentTask = new EnvironmentBackupTask(server, snapshotName);
        currentEnvironmentTask.start();
        return true;
    }

    public static synchronized boolean startRestore(MinecraftServer server, int snapshotVersion, Integer environmentSnapshotVersion) {
        return startRestoreInternal(server, Integer.valueOf(snapshotVersion), environmentSnapshotVersion);
    }

    public static synchronized boolean startEnvironmentRestore(MinecraftServer server, int environmentSnapshotVersion) {
        return startRestoreInternal(server, null, Integer.valueOf(environmentSnapshotVersion));
    }

    private static String buildPreRestoreBackupName(Integer snapshotVersion, Integer environmentSnapshotVersion, boolean currentWorld) {
        if (environmentSnapshotVersion == null) {
            return "Pre-restore world " + snapshotVersion;
        }
        if (snapshotVersion != null && currentWorld) {
            return "Pre-restore both " + snapshotVersion + " " + environmentSnapshotVersion;
        }
        return "Pre-restore env " + environmentSnapshotVersion;
    }

    private static synchronized boolean startRestoreInternal(MinecraftServer server, Integer snapshotVersion, Integer environmentSnapshotVersion) {
        if (isOperationRunning()) return false;
        currentRestoreTask = new RestoreTask(server, snapshotVersion, environmentSnapshotVersion);
        currentRestoreTask.start();
        return true;
    }

    public static void announceBackupStart(MinecraftServer server) {
        BackupTask task = currentTask;
        if (task == null || !task.isAlive()) {
            return;
        }
        task.announceStart();
    }

    public static boolean isRunning() {
        return (currentTask != null && currentTask.isAlive())
            || (currentAllWorldTask != null && currentAllWorldTask.isRunning())
            || (currentEnvironmentTask != null && currentEnvironmentTask.isRunning());
    }

    public static boolean isRestoreRunning() {
        return currentRestoreTask != null && currentRestoreTask.isRunning();
    }

    public static boolean isOperationRunning() {
        return isRunning() || isRestoreRunning();
    }

    public static void onServerStarted(MinecraftServer server) {
        try {
            finalizeDeferredRestoreCleanup(server);
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to finalize deferred restore cleanup", e);
        }
    }

    public static void onServerTick(MinecraftServer server) {
        flushPendingStartupNotifications(server);
    }

    /** FMLServerStoppedEvent: the worlds are saved and closed, so a prepared restore can be swapped in. */
    public static void onServerStopped(MinecraftServer server) {
        boolean swapped = false;
        try {
            swapped = applyDeferredRestoreSwap(server);
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to apply deferred restore swap", e);
        } finally {
            if (ForgeWorldSettings.isSingleplayerServer(server) && FMLCommonHandler.instance().getSide().isClient()) {
                SingleplayerRestoreFlow.swapFinished(swapped);
            }
        }
    }

    public static String getRunningOperationLabel() {
        if (isRestoreRunning()) {
            return "restore";
        }
        if (isRunning()) {
            return "backup";
        }
        return null;
    }

    public static long getRunningOperationDurationMillis() {
        RestoreTask restoreTask = currentRestoreTask;
        if (restoreTask != null && restoreTask.isRunning()) {
            return Math.max(0L, System.currentTimeMillis() - restoreTask.getStartTimeMillis());
        }
        return getRunningBackupDurationMillis();
    }

    public static long getRunningBackupDurationMillis() {
        BackupTask task = currentTask;
        if (task != null && task.isAlive()) {
            long startedAt = task.getStartTimeMillis();
            if (startedAt > 0L) {
                return Math.max(0L, System.currentTimeMillis() - startedAt);
            }
        }

        AllWorldBackupTask allWorldTask = currentAllWorldTask;
        if (allWorldTask != null && allWorldTask.isRunning()) {
            long startedAt = allWorldTask.getStartTimeMillis();
            if (startedAt > 0L) {
                return Math.max(0L, System.currentTimeMillis() - startedAt);
            }
        }

        EnvironmentBackupTask environmentTask = currentEnvironmentTask;
        if (environmentTask == null || !environmentTask.isRunning()) {
            return -1L;
        }

        long startedAt = environmentTask.getStartTimeMillis();
        if (startedAt <= 0L) {
            return -1L;
        }

        return Math.max(0L, System.currentTimeMillis() - startedAt);
    }

    public static long getTimeSinceLastSuccessfulBackupMillis() {
        long completedAt = lastSuccessfulBackupCompletedAtMs;
        if (completedAt <= 0L) {
            completedAt = ForgeBackupConfig.load().lastSuccessfulBackupCompletedAtMs;
        }
        if (completedAt <= 0L) {
            return -1L;
        }
        return Math.max(0L, System.currentTimeMillis() - completedAt);
    }

    public static long getTimeSinceLastSuccessfulBackupTicks(MinecraftServer server) {
        long completedTick = ForgeWorldSettings.resolve(server).lastSuccessfulBackupWorldTick;
        if (completedTick < 0L) {
            return -1L;
        }

        long currentTick = resolveCurrentWorldTick(server);
        if (currentTick < 0L || currentTick < completedTick) {
            return -1L;
        }
        return currentTick - completedTick;
    }

    public static String getCurrentWorldKey(MinecraftServer server) {
        if (server == null) {
            return null;
        }

        try {
            BackupTask probe = new BackupTask(server);
            File worldDir = probe.getWorldDirectory();
            if (worldDir == null || !worldDir.isDirectory()) {
                return null;
            }
            return probe.resolveWorldName(worldDir);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long resolveCurrentWorldTick(MinecraftServer server) {
        if (server == null || server.worldServers == null || server.worldServers.length == 0) {
            return -1L;
        }

        WorldServer overworld = server.worldServers[0];
        return overworld != null ? overworld.getTotalWorldTime() : -1L;
    }

    static boolean usesPythonEngine(ForgeBackupConfig cfg) {
        return cfg.backupEngine != null && cfg.backupEngine.trim().equalsIgnoreCase("python");
    }

    public static String getEnvironmentIssue() {
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        if (!usesPythonEngine(cfg)) {
            return EmbeddedEngine.available() ? null : "The backup engine is missing from the mod jar; reinstall the mod.";
        }
        if (!cfg.autoSetupVenv) {
            if (cfg.pythonPath != null && !cfg.pythonPath.isEmpty()) {
                File pythonPath = new File(cfg.pythonPath);
                if (!pythonPath.isAbsolute()) {
                    pythonPath = new File(System.getProperty("user.dir"), cfg.pythonPath);
                }
                if (!pythonPath.exists()) {
                    return "Configured pythonPath does not exist: " + pythonPath;
                }
                return null;
            }

            File projectRoot = cfg.getProjectRootDir();
            if (new File(projectRoot, "src").isDirectory()) {
                return null;
            }

            return "McBackup Python prerequisites are not configured. Set pythonPath/projectRoot, or enable autoSetupVenv/autoCloneRepo and run /mcbackup setup.";
        }

        File projectRoot = cfg.getProjectRootDir();
        if (!new File(projectRoot, "src").isDirectory() && !cfg.autoCloneRepo) {
            return "Missing project repository at " + projectRoot
                + ". Set projectRoot correctly or enable autoCloneRepo.";
        }

        File venvPython = resolveVenvPythonForConfig(cfg, projectRoot);
        if (!venvPython.exists()) {
            return "Python virtual environment is not initialized (expected " + venvPython + ")";
        }

        return null;
    }

    public static void setupEnvironment() throws IOException, InterruptedException {
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        BackupTask task = new BackupTask(null);
        task.engineCommand(cfg);
    }

    public static List<SnapshotListEntry> listSnapshots(MinecraftServer server, boolean environment) throws IOException, InterruptedException {
        if (server == null) {
            throw new IOException("Failed to resolve server instance");
        }

        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        BackupTask probe = new BackupTask(server);
        File worldDir = probe.getWorldDirectory();
        if (worldDir == null || !worldDir.isDirectory()) {
            throw new IOException("Failed to resolve live world root");
        }

        String worldName = probe.resolveWorldName(worldDir);
        Path storeDir = new File(cfg.getBackupStoreDir(), worldName).toPath();
        if (environment) {
            storeDir = defaultEnvironmentStorePath(storeDir, probe.resolveEnvironmentName(probe.getGameRootDirectory()));
        }

        List<String> enginePrefix = probe.engineCommand(cfg);
        if (enginePrefix == null || enginePrefix.isEmpty()) {
            throw new IOException("The backup engine is unavailable");
        }

        List<String> command = new ArrayList<String>();
        command.addAll(enginePrefix);
        command.add("--store");
        command.add(storeDir.toAbsolutePath().toString());
        command.add("list");
        command.add("--json");

        String output = runStructuredMaintenanceCommand(command, probe.resolvePythonPath(cfg), 5L, "list snapshots");
        return parseSnapshotList(output, environment ? "environment" : "world");
    }

    public static List<String> pruneOrphanedArtifacts(MinecraftServer server, boolean includeAll) throws IOException, InterruptedException {
        if (server == null) {
            throw new IOException("Failed to resolve server instance");
        }
        if (isOperationRunning()) {
            throw new IOException("Cannot prune orphaned artifacts while a backup or restore operation is in progress");
        }

        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        BackupTask task = new BackupTask(server);
        File worldDir = task.getWorldDirectory();
        if (worldDir == null || !worldDir.isDirectory()) {
            throw new IOException("Failed to resolve live world root");
        }

        String worldName = task.resolveWorldName(worldDir);
        File storeDir = new File(cfg.getBackupStoreDir(), worldName);
        storeDir.mkdirs();

        List<String> enginePrefix = task.engineCommand(cfg);
        if (enginePrefix == null || enginePrefix.isEmpty()) {
            throw new IOException("The backup engine is unavailable");
        }

        List<String> command = new ArrayList<String>();
        command.addAll(enginePrefix);
        command.add("--store");
        command.add(storeDir.getAbsolutePath());
        command.add("prune");
        command.add("orphaned");
        command.add(includeAll ? "all" : "tempcopies");
        command.add("--temp-base");
        command.add(cfg.getTempCopyBaseDir().getAbsolutePath());

        return runMaintenanceCommand(command, task.resolvePythonPath(cfg), 5L, "prune orphaned artifacts");
    }

    private static TempCopyQueueSummary advanceTempCopyQueue(BackupTask task, ForgeBackupConfig cfg) throws IOException, InterruptedException {
        if (!cfg.autoPruneTempCopies) {
            return TempCopyQueueSummary.empty();
        }

        List<String> enginePrefix = task.engineCommand(cfg);
        if (enginePrefix == null || enginePrefix.isEmpty()) {
            throw new IOException("The backup engine is unavailable");
        }

        List<String> command = new ArrayList<String>();
        command.addAll(enginePrefix);
        command.add("advance-tempcopy-queue");
        command.add("--temp-base");
        command.add(cfg.getTempCopyBaseDir().getAbsolutePath());
        command.add("--json");

        String output = runStructuredMaintenanceCommand(command, task.resolvePythonPath(cfg), 5L, "advance temp copy queue");
        return TempCopyQueueSummary.fromJson(output);
    }

    private static String runStructuredMaintenanceCommand(
        List<String> command,
        String pythonPath,
        long timeoutMinutes,
        String action
    ) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        if (pythonPath != null && !pythonPath.isEmpty()) {
            pb.environment().put("PYTHONPATH", pythonPath);
        }

        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        try (Scanner scanner = new Scanner(process.getInputStream())) {
            while (scanner.hasNextLine()) {
                output.append(scanner.nextLine()).append('\n');
            }
        }

        boolean finished = process.waitFor(timeoutMinutes, TimeUnit.MINUTES);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("Timed out while attempting to " + action);
        }

        if (process.exitValue() != 0) {
            String detail = output.length() == 0 ? "exit code " + process.exitValue() : output.toString().trim();
            throw new IOException("Failed to " + action + ": " + detail);
        }

        return output.toString();
    }

    private static List<SnapshotListEntry> parseSnapshotList(String json, String requiredKind) {
        if (json == null || json.trim().isEmpty()) {
            return Collections.emptyList();
        }

        List<SnapshotListEntry> entries = new ArrayList<SnapshotListEntry>();
        try {
            JsonElement root = new JsonParser().parse(json);
            if (!root.isJsonArray()) {
                return Collections.emptyList();
            }

            JsonArray array = root.getAsJsonArray();
            for (JsonElement element : array) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject object = element.getAsJsonObject();
                String snapshotKind = object.has("snapshot_kind") && !object.get("snapshot_kind").isJsonNull()
                    ? object.get("snapshot_kind").getAsString()
                    : "world";
                if (requiredKind != null && !requiredKind.equals(snapshotKind)) {
                    continue;
                }
                if (!object.has("version") || object.get("version").isJsonNull()) {
                    continue;
                }
                int version = object.get("version").getAsInt();
                String createdAt = object.has("created_at") && !object.get("created_at").isJsonNull()
                    ? object.get("created_at").getAsString()
                    : null;
                String name = object.has("name") && !object.get("name").isJsonNull()
                    ? object.get("name").getAsString()
                    : null;
                entries.add(new SnapshotListEntry(version, createdAt, name));
            }
        } catch (Exception e) {
            McBackupMod.LOGGER.warn("Failed to parse snapshot list JSON", e);
            return Collections.emptyList();
        }

        Collections.sort(entries, new Comparator<SnapshotListEntry>() {
            @Override
            public int compare(SnapshotListEntry left, SnapshotListEntry right) {
                return Integer.compare(right.version, left.version);
            }
        });
        return entries;
    }

    public static final class SnapshotListEntry {
        public final int version;
        public final String createdAt;
        public final String name;

        private SnapshotListEntry(int version, String createdAt, String name) {
            this.version = version;
            this.createdAt = createdAt;
            this.name = name;
        }
    }

    private static final class TempCopyQueueSummary {
        private final int deletedWorld;
        private final int deletedEnvironment;
        private final int queuedWorld;
        private final int queuedEnvironment;

        private TempCopyQueueSummary(int deletedWorld, int deletedEnvironment, int queuedWorld, int queuedEnvironment) {
            this.deletedWorld = deletedWorld;
            this.deletedEnvironment = deletedEnvironment;
            this.queuedWorld = queuedWorld;
            this.queuedEnvironment = queuedEnvironment;
        }

        private static TempCopyQueueSummary empty() {
            return new TempCopyQueueSummary(0, 0, 0, 0);
        }

        private static TempCopyQueueSummary fromJson(String json) throws IOException {
            try {
                JsonObject object = new JsonParser().parse(json).getAsJsonObject();
                return new TempCopyQueueSummary(
                    jsonInt(object, "deleted_world"),
                    jsonInt(object, "deleted_environment"),
                    jsonInt(object, "queued_world"),
                    jsonInt(object, "queued_environment")
                );
            } catch (Exception e) {
                throw new IOException("Failed to parse temp copy queue summary", e);
            }
        }

        private boolean hasChanges() {
            return deletedWorld > 0 || deletedEnvironment > 0 || queuedWorld > 0 || queuedEnvironment > 0;
        }

        private List<String> toMessages() {
            List<String> messages = new ArrayList<String>();
            String deletedCounts = formatCounts(deletedWorld, deletedEnvironment);
            if (deletedCounts != null) {
                messages.add("Deleted " + deletedCounts + " from the temp copy prune queue.");
            }

            String queuedCounts = formatCounts(queuedWorld, queuedEnvironment);
            if (queuedCounts != null) {
                messages.add("Queued " + queuedCounts + " for deletion at the next backup start.");
                messages.add("Copy them to a safe location before the next backup start if you want to keep them.");
            }

            return messages;
        }

        private static int jsonInt(JsonObject object, String key) {
            if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
                return 0;
            }
            try {
                return object.get(key).getAsInt();
            } catch (Exception ignored) {
                return 0;
            }
        }

        private static String formatCounts(int worldCount, int environmentCount) {
            List<String> parts = new ArrayList<String>();
            if (worldCount > 0) {
                parts.add(worldCount + " world temp " + (worldCount == 1 ? "copy" : "copies"));
            }
            if (environmentCount > 0) {
                parts.add(environmentCount + " environment temp " + (environmentCount == 1 ? "copy" : "copies"));
            }
            if (parts.isEmpty()) {
                return null;
            }
            if (parts.size() == 1) {
                return parts.get(0);
            }
            return parts.get(0) + " and " + parts.get(1);
        }
    }

    private static void finalizeDeferredRestoreCleanup(MinecraftServer server) throws IOException {
        JsonObject state = readRestoreState(server);
        if (state == null) {
            return;
        }

        String status = jsonString(state, "status");
        if ("swap_failed".equals(status)) {
            notifyDeferredRestoreFailure(server, state);
            queueFailedDeferredRestore(server, state);
            deleteRestoreState(server);
            return;
        }
        if ("swapped_preserve_failed".equals(status)) {
            McBackupMod.LOGGER.warn(
                "Deferred restore cleanup is paused because ignored-path preservation failed: {}",
                jsonString(state, "ignored_preserve_error")
            );
            return;
        }
        if (!"swapped".equals(status)) {
            return;
        }

        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");
        Path rollbackEnvironmentRoot = pathFromJson(state, "rollback_environment_path");
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");

        if (liveWorldRoot == null || !Files.exists(liveWorldRoot)) {
            McBackupMod.LOGGER.warn("Deferred restore cleanup skipped because live world path is missing: {}", liveWorldRoot);
            return;
        }

        if (rollbackEnvironmentRoot != null && Files.exists(rollbackEnvironmentRoot)) {
            deleteRecursively(rollbackEnvironmentRoot);
        }
        if (rollbackWorldRoot != null && Files.exists(rollbackWorldRoot)
            && (rollbackEnvironmentRoot == null || !rollbackWorldRoot.startsWith(rollbackEnvironmentRoot))) {
            deleteRecursively(rollbackWorldRoot);
        }
        if (restoreSessionRoot != null && Files.exists(restoreSessionRoot)) {
            deleteRecursively(restoreSessionRoot);
        }
        cleanupRestoreSessionDirectories(server);
        cleanupLegacyRestoreDirectoriesInSaves(liveWorldRoot.getParent());

        deleteRestoreState(server);
        McBackupMod.LOGGER.info("Deferred restore cleanup completed for {}", liveWorldRoot);
    }

    /** Swaps a prepared world restore into place; true if it did. */
    private static boolean applyDeferredRestoreSwap(MinecraftServer server) throws IOException {
        JsonObject state = readRestoreState(server);
        if (state == null) {
            return false;
        }

        String status = jsonString(state, "status");
        if ("prepared_external_swap".equals(status) || "prepared_environment_swap".equals(status)) {
            return false;
        }
        if (!"prepared".equals(status)) {
            return false;
        }
        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path restoredWorldRoot = pathFromJson(state, "restored_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");
        try {
            if (liveWorldRoot == null || restoredWorldRoot == null || rollbackWorldRoot == null) {
                throw new IOException("Deferred restore state is missing required paths");
            }

            if (!Files.exists(restoredWorldRoot)) {
                throw new IOException("Prepared restored world is missing: " + restoredWorldRoot);
            }
            if (!Files.exists(liveWorldRoot)) {
                throw new IOException("Live world path is missing before deferred swap: " + liveWorldRoot);
            }

            List<WorldSwapEntry> swapEntries = worldRestoreSwapEntries(liveWorldRoot, restoredWorldRoot, rollbackWorldRoot);
            for (WorldSwapEntry entry : swapEntries) {
                if (!Files.exists(entry.restoredRoot)) {
                    throw new IOException("Prepared restored world is missing: " + entry.restoredRoot);
                }
                if (!Files.exists(entry.liveRoot)) {
                    throw new IOException("Live world path is missing before deferred swap: " + entry.liveRoot);
                }
                if (Files.exists(entry.rollbackRoot)) {
                    deleteRecursively(entry.rollbackRoot);
                }
                Path rollbackParent = entry.rollbackRoot.getParent();
                if (rollbackParent != null) {
                    Files.createDirectories(rollbackParent);
                }
                Files.move(entry.liveRoot, entry.rollbackRoot, StandardCopyOption.REPLACE_EXISTING);
                Files.move(entry.restoredRoot, entry.liveRoot, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                for (WorldSwapEntry entry : swapEntries) {
                    preserveIgnoredWorldPaths(server, entry.rollbackRoot, entry.liveRoot);
                }
            } catch (Exception e) {
                state.addProperty("status", "swapped_preserve_failed");
                state.addProperty("swapped_at", Instant.now().toString());
                state.addProperty("ignored_preserve_error", e.getMessage());
                writeRestoreState(server, state);
                throw new IOException("Deferred restore swap completed, but ignored-path preservation failed: " + e.getMessage(), e);
            }
            state.addProperty("status", "swapped");
            state.addProperty("swapped_at", Instant.now().toString());
            writeRestoreState(server, state);
            McBackupMod.LOGGER.info("Deferred restore swap completed: {} -> {}", rollbackWorldRoot, liveWorldRoot);
            return true;
        } catch (IOException e) {
            markDeferredRestoreSwapFailed(server, state, e.getMessage());
            throw e;
        }
    }

    private static void markDeferredRestoreSwapFailed(MinecraftServer server, JsonObject state, String message) {
        if (state == null) {
            return;
        }
        state.addProperty("status", "swap_failed");
        state.addProperty("swap_failed_at", Instant.now().toString());
        state.addProperty("swap_failure_reason", message);
        try {
            writeRestoreState(server, state);
        } catch (IOException writeError) {
            McBackupMod.LOGGER.error("Failed to persist deferred restore failure state", writeError);
        }
    }

    private static void notifyDeferredRestoreFailure(MinecraftServer server, JsonObject state) {
        String reason = jsonString(state, "swap_failure_reason");
        enqueueStartupNotification("\u00a7cMcBackup could not finish the previous restore swap: " + (reason != null ? reason : "unknown error."));

        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        Path restoredWorldRoot = pathFromJson(state, "restored_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");

        if (restoredEnvironmentRoot != null && Files.exists(restoredEnvironmentRoot)) {
            enqueueStartupNotification("\u00a7ePrepared restored files remain at: " + restoredEnvironmentRoot.toAbsolutePath());
            enqueueStartupNotification("\u00a7eYou can manually finish the restore by swapping the current game files with that restored copy after Minecraft is closed.");
        } else if (restoredWorldRoot != null && Files.exists(restoredWorldRoot)) {
            enqueueStartupNotification("\u00a7ePrepared restored world remains at: " + restoredWorldRoot.toAbsolutePath());
            enqueueStartupNotification("\u00a7eYou can manually finish the restore by swapping the current save with that restored copy after Minecraft is closed.");
        }

        if (rollbackWorldRoot != null && Files.exists(rollbackWorldRoot)) {
            enqueueStartupNotification("\u00a7eThe previous live world copy was preserved at: " + rollbackWorldRoot.toAbsolutePath());
        }

        enqueueStartupNotification("\u00a7eThe failed restore session has been queued for deletion at the start of a future backup. Copy it somewhere safe first if you want to keep it.");
    }

    private static void queueFailedDeferredRestore(MinecraftServer server, JsonObject state) throws IOException {
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        queueRestoreArtifactsForDeletion(server, liveWorldRoot, restoreSessionRoot, restoredEnvironmentRoot, "Deferred restore swap failed");
    }

    private static void cleanupRestoreSessionDirectories(MinecraftServer server) throws IOException {
        BackupTask helper = new BackupTask(server);
        cleanupRestoreDirectories(helper.getRestoreSessionBaseDirectory(ForgeBackupConfig.load()).toPath());
    }

    private static void cleanupLegacyRestoreDirectoriesInSaves(Path savesDir) throws IOException {
        cleanupRestoreDirectories(savesDir);
    }

    private static void cleanupRestoreDirectories(Path baseDir) throws IOException {
        if (baseDir == null || !Files.isDirectory(baseDir)) {
            return;
        }

        try (java.util.stream.Stream<Path> children = Files.list(baseDir)) {
            List<Path> staleDirs = new ArrayList<Path>();
            children.filter(Files::isDirectory)
                .filter(path -> {
                    String name = path.getFileName() != null ? path.getFileName().toString() : "";
                    return name.startsWith("mcbackup_restore_") || name.startsWith("mcbackup_env_restore_");
                })
                .forEach(staleDirs::add);
            for (Path staleDir : staleDirs) {
                deleteRecursively(staleDir);
            }
        }
    }

    private static void preserveIgnoredWorldPaths(MinecraftServer server, Path sourceRoot, Path destRoot) throws IOException, InterruptedException {
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        BackupTask task = new BackupTask(server);
        List<String> enginePrefix = task.engineCommand(cfg);
        if (enginePrefix == null || enginePrefix.isEmpty()) {
            throw new IOException("The backup engine is unavailable for ignored-path preservation");
        }

        List<String> command = new ArrayList<String>();
        command.addAll(enginePrefix);
        command.add("restore-preserve-ignored");
        command.add("--source-path");
        command.add(sourceRoot.toAbsolutePath().toString());
        command.add("--dest-path");
        command.add(destRoot.toAbsolutePath().toString());
        command.add("--snapshot-kind");
        command.add("world");
        command.add("--backup-policy-file");
        command.add(cfg.getWorldPolicyFile().getAbsolutePath());
        command.add("--restore-policy-file");
        command.add(cfg.getWorldRestorePolicyFile().getAbsolutePath());

        List<String> outputLines = runMaintenanceCommand(
            command,
            task.resolvePythonPath(cfg),
            2,
            "preserve ignored world paths during restore"
        );
        for (String line : outputLines) {
            McBackupMod.LOGGER.info("Restore ignored-path preservation: {}", line);
        }
    }

    private static final class WorldSwapEntry {
        private final Path liveRoot;
        private final Path restoredRoot;
        private final Path rollbackRoot;

        private WorldSwapEntry(Path liveRoot, Path restoredRoot, Path rollbackRoot) {
            this.liveRoot = liveRoot;
            this.restoredRoot = restoredRoot;
            this.rollbackRoot = rollbackRoot;
        }
    }

    private static boolean looksLikeWorldRoot(Path candidate) {
        if (candidate == null || !Files.isDirectory(candidate)) {
            return false;
        }
        return Files.exists(candidate.resolve("level.dat"))
            || Files.isDirectory(candidate.resolve("region"))
            || Files.isDirectory(candidate.resolve("DIM-1"))
            || Files.isDirectory(candidate.resolve("DIM1"));
    }

    private static List<WorldSwapEntry> worldRestoreSwapEntries(Path liveWorldRoot, Path restoredWorldRoot, Path rollbackWorldRoot) throws IOException {
        if (liveWorldRoot == null || restoredWorldRoot == null || rollbackWorldRoot == null) {
            return Collections.emptyList();
        }

        if (!looksLikeWorldRoot(restoredWorldRoot) && Files.isDirectory(restoredWorldRoot)) {
            List<Path> children = new ArrayList<Path>();
            try (java.util.stream.Stream<Path> stream = Files.list(restoredWorldRoot)) {
                stream.filter(Files::isDirectory).forEach(children::add);
            }
            boolean hasPrimaryChild = false;
            for (Path child : children) {
                if (liveWorldRoot.getFileName() != null && liveWorldRoot.getFileName().equals(child.getFileName())) {
                    hasPrimaryChild = true;
                    break;
                }
            }
            if (hasPrimaryChild) {
                List<WorldSwapEntry> entries = new ArrayList<WorldSwapEntry>();
                Path liveParent = liveWorldRoot.getParent();
                Path rollbackParent = rollbackWorldRoot.getParent();
                for (Path child : children) {
                    if (liveParent == null || rollbackParent == null) {
                        continue;
                    }
                    entries.add(new WorldSwapEntry(
                        liveParent.resolve(child.getFileName()),
                        child,
                        rollbackParent.resolve(child.getFileName())
                    ));
                }
                if (!entries.isEmpty()) {
                    return entries;
                }
            }
        }

        return Collections.singletonList(new WorldSwapEntry(liveWorldRoot, restoredWorldRoot, rollbackWorldRoot));
    }

    private static JsonObject readRestoreState(MinecraftServer server) throws IOException {
        Path path = getRestoreStatePath(server);
        if (!Files.exists(path)) {
            return null;
        }

        try (java.io.Reader reader = Files.newBufferedReader(path)) {
            JsonElement element = new JsonParser().parse(reader);
            if (element != null && element.isJsonObject()) {
                return element.getAsJsonObject();
            }
        }
        return null;
    }

    private static void writeRestoreState(MinecraftServer server, JsonObject state) throws IOException {
        Path path = getRestoreStatePath(server);
        Files.createDirectories(path.getParent());
        try (java.io.Writer writer = Files.newBufferedWriter(path)) {
            writer.write(state.toString());
        }
    }

    private static void deleteRestoreState(MinecraftServer server) throws IOException {
        Files.deleteIfExists(getRestoreStatePath(server));
    }

    private static void enqueueStartupNotification(String message) {
        synchronized (pendingStartupNotifications) {
            pendingStartupNotifications.add(message);
        }
    }

    private static void flushPendingStartupNotifications(MinecraftServer server) {
        List<String> messages;
        synchronized (pendingStartupNotifications) {
            if (pendingStartupNotifications.isEmpty()) {
                return;
            }
            if (!hasNotifiablePlayers(server, ForgeWorldSettings.shouldNotifyOpsOnly(server))) {
                return;
            }
            messages = new ArrayList<String>(pendingStartupNotifications);
            pendingStartupNotifications.clear();
        }

        BackupTask helper = new BackupTask(server);
        for (String message : messages) {
            helper.notifyOps(message);
        }
    }

    private static boolean hasNotifiablePlayers(MinecraftServer server, boolean opsOnly) {
        if (server == null || server.getConfigurationManager() == null) {
            return false;
        }

        for (Object obj : server.getConfigurationManager().playerEntityList) {
            if (obj instanceof EntityPlayerMP) {
                EntityPlayerMP player = (EntityPlayerMP) obj;
                if (!opsOnly || player.canCommandSenderUseCommand(2, "mcbackup")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean queueRestoreArtifactsForDeletion(
        MinecraftServer server,
        Path liveWorldRoot,
        Path restoreSessionRoot,
        Path restoredEnvironmentRoot,
        String reason
    ) throws IOException {
        if (liveWorldRoot == null || restoreSessionRoot == null || !Files.exists(restoreSessionRoot)) {
            return false;
        }

        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        BackupTask helper = new BackupTask(server);
        String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
        Path worldStoreDir = new File(cfg.getBackupStoreDir(), worldName).toPath().toAbsolutePath().normalize();
        Path backupRoot = worldStoreDir.getParent() != null ? worldStoreDir.getParent() : worldStoreDir;
        Path manifestPath = backupRoot.resolve(ORPHAN_MANIFEST_FILE_NAME);

        JsonObject manifest = loadOrphanManifest(manifestPath);
        JsonArray entries = manifest.has("entries") && manifest.get("entries").isJsonArray()
            ? manifest.getAsJsonArray("entries")
            : new JsonArray();

        String restorePath = restoreSessionRoot.toAbsolutePath().normalize().toString();
        JsonObject entry = null;
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject object = element.getAsJsonObject();
            if (!"tempcopy".equals(jsonString(object, "category"))) {
                continue;
            }
            String existingPath = jsonString(object, "path");
            if (existingPath != null && restorePath.equals(new File(existingPath).toPath().toAbsolutePath().normalize().toString())) {
                entry = object;
                break;
            }
        }

        if (entry == null) {
            entry = new JsonObject();
            entry.addProperty("first_seen_at", Instant.now().toString());
            entries.add(entry);
        }

        entry.addProperty("category", "tempcopy");
        entry.addProperty("path", restorePath);
        entry.addProperty("status", "orphaned");
        entry.addProperty("reason", reason);
        entry.addProperty("world_name", worldName);
        entry.addProperty("store_path", worldStoreDir.toString());
        entry.addProperty("last_seen_at", Instant.now().toString());
        if (restoredEnvironmentRoot != null) {
            entry.addProperty("temp_environment_copy_path", restoredEnvironmentRoot.toAbsolutePath().normalize().toString());
        }

        manifest.addProperty("version", 1);
        manifest.addProperty("updated_at", Instant.now().toString());
        manifest.add("entries", entries);
        Files.createDirectories(manifestPath.getParent());
        try (java.io.Writer writer = Files.newBufferedWriter(manifestPath)) {
            writer.write(manifest.toString());
        }
        return true;
    }

    private static JsonObject loadOrphanManifest(Path manifestPath) throws IOException {
        if (!Files.exists(manifestPath)) {
            JsonObject manifest = new JsonObject();
            manifest.addProperty("version", 1);
            manifest.addProperty("updated_at", Instant.now().toString());
            manifest.add("entries", new JsonArray());
            return manifest;
        }

        try (java.io.Reader reader = Files.newBufferedReader(manifestPath)) {
            JsonElement element = new JsonParser().parse(reader);
            if (element != null && element.isJsonObject()) {
                JsonObject manifest = element.getAsJsonObject();
                if (!manifest.has("entries") || !manifest.get("entries").isJsonArray()) {
                    manifest.add("entries", new JsonArray());
                }
                return manifest;
            }
        }

        JsonObject manifest = new JsonObject();
        manifest.addProperty("version", 1);
        manifest.addProperty("updated_at", Instant.now().toString());
        manifest.add("entries", new JsonArray());
        return manifest;
    }

    private static Path getRestoreStatePath(MinecraftServer server) {
        BackupTask helper = new BackupTask(server);
        File gameRoot = helper.getGameRootDirectory();
        File parent = gameRoot.getParentFile() != null ? gameRoot.getParentFile() : gameRoot;
        return new File(parent, RESTORE_STATE_FILE_PREFIX + helper.resolveEnvironmentName(gameRoot) + ".json").toPath();
    }

    private static Path pathFromJson(JsonObject state, String key) {
        String value = jsonString(state, key);
        return value == null || value.isEmpty() ? null : new File(value).toPath().normalize();
    }

    private static String jsonString(JsonObject state, String key) {
        if (state == null || !state.has(key) || state.get(key).isJsonNull()) {
            return null;
        }
        try {
            return state.get(key).getAsString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static List<String> runMaintenanceCommand(
        List<String> command,
        String pythonPath,
        long timeoutMinutes,
        String action
    ) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        if (pythonPath != null && !pythonPath.isEmpty()) {
            pb.environment().put("PYTHONPATH", pythonPath);
        }

        Process process = pb.start();
        List<String> outputLines = new ArrayList<String>();
        try (Scanner scanner = new Scanner(process.getInputStream())) {
            while (scanner.hasNextLine()) {
                String line = scanner.nextLine().trim();
                if (!line.isEmpty()) {
                    outputLines.add(line);
                }
            }
        }

        boolean finished = process.waitFor(timeoutMinutes, TimeUnit.MINUTES);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("Timed out while attempting to " + action);
        }

        if (process.exitValue() != 0) {
            String detail = outputLines.isEmpty() ? "exit code " + process.exitValue() : outputLines.get(outputLines.size() - 1);
            throw new IOException("Failed to " + action + ": " + detail);
        }

        return outputLines;
    }

    public static List<String> getBackupSpaceWarnings(MinecraftServer server) {
        List<String> warnings = new ArrayList<String>();
        if (server == null) {
            return warnings;
        }

        try {
            ForgeBackupConfig cfg = ForgeBackupConfig.load();
            BackupTask probe = new BackupTask(server);
            File worldDir = probe.getWorldDirectory();
            if (worldDir == null || !worldDir.isDirectory()) {
                return warnings;
            }

            String worldName = probe.resolveWorldName(worldDir);
            Path storeDir = new File(cfg.getBackupStoreDir(), worldName).toPath();
            File gameRoot = probe.getGameRootDirectory();
            Path environmentStoreDir = defaultEnvironmentStorePath(storeDir, probe.resolveEnvironmentName(gameRoot));
            Path tempBase = cfg.getTempCopyBaseDir().toPath();
            boolean firstBackup = !Files.exists(storeDir.resolve("store.db"));
            long worldSize = estimateIncludedSize(
                cfg,
                worldDir.toPath(),
                "world",
                storeDir,
                cfg.getWorldPolicyFile().toPath(),
                Arrays.<Path>asList()
            );
            if (worldSize <= 0L) {
                return warnings;
            }

            long environmentSize = estimateIncludedSize(
                cfg,
                gameRoot.toPath(),
                "environment",
                environmentStoreDir,
                cfg.getEnvironmentPolicyFile().toPath(),
                Arrays.asList(worldDir.toPath(), tempBase, cfg.getBackupStoreDir().toPath())
            );
            boolean firstEnvironmentBackup = !Files.exists(environmentStoreDir.resolve("store.db"));

            long worldTempRequired = worldSize;
            long environmentTempRequired = environmentSize;
            long worldStoreRequired = firstBackup ? worldSize : 0L;
            long environmentStoreRequired = firstEnvironmentBackup ? environmentSize : 0L;
            if (firstBackup || firstEnvironmentBackup) {
                warnings.add(
                    "First backup estimate: temporary world copy " + formatBytes(worldTempRequired)
                        + " + temporary environment copy " + formatBytes(environmentTempRequired)
                        + " + world backup storage up to " + formatBytes(worldStoreRequired)
                        + " + environment backup storage up to " + formatBytes(environmentStoreRequired)
                        + "; worst-case total about "
                        + formatBytes(worldTempRequired + environmentTempRequired + worldStoreRequired + environmentStoreRequired) + "."
                );
            }

            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            requirements.add(new SpaceRequirement(tempBase, worldTempRequired, "temporary world copy"));
            requirements.add(new SpaceRequirement(tempBase, environmentTempRequired, "temporary environment copy"));
            requirements.add(new SpaceRequirement(storeDir, worldStoreRequired, "world backup store"));
            requirements.add(new SpaceRequirement(environmentStoreDir, environmentStoreRequired, "environment backup store"));
            warnings.addAll(buildGroupedSpaceWarnings(requirements));

            if (!firstBackup) {
                long storeFree = findUsableSpace(storeDir);
                if (storeFree > 0L && storeFree < SPACE_WARNING_HEADROOM) {
                    warnings.add("World backup store filesystem has low free space remaining: " + formatBytes(storeFree) + ".");
                }
            }
            if (!firstEnvironmentBackup) {
                long environmentStoreFree = findUsableSpace(environmentStoreDir);
                if (environmentStoreFree > 0L && environmentStoreFree < SPACE_WARNING_HEADROOM) {
                    warnings.add("Environment backup store filesystem has low free space remaining: " + formatBytes(environmentStoreFree) + ".");
                }
            }
        } catch (Exception e) {
            McBackupMod.LOGGER.warn("Failed to estimate backup disk space: {}", e.getMessage());
        }

        return warnings;
    }

    public static List<String> getAllWorldBackupSpaceWarnings(MinecraftServer server) {
        List<String> warnings = new ArrayList<String>();
        if (server == null) {
            return warnings;
        }

        try {
            ForgeBackupConfig cfg = ForgeBackupConfig.load();
            List<WorldBackupTarget> targets = collectWorldBackupTargets(server);
            if (targets.isEmpty()) {
                return warnings;
            }

            long totalWorldSize = 0L;
            long totalStoreRequired = 0L;
            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            Path tempBase = cfg.getTempCopyBaseDir().toPath();

            for (WorldBackupTarget target : targets) {
                Path storeDir = new File(cfg.getBackupStoreDir(), target.worldName).toPath();
                long worldSize = estimateIncludedSize(
                    cfg,
                    target.worldRoot,
                    "world",
                    storeDir,
                    cfg.getWorldPolicyFile().toPath(),
                    Collections.<Path>emptyList()
                );
                if (worldSize <= 0L) {
                    continue;
                }

                totalWorldSize += worldSize;
                long storeRequired = Files.exists(storeDir.resolve("store.db")) ? 0L : worldSize;
                totalStoreRequired += storeRequired;
                requirements.add(new SpaceRequirement(storeDir, storeRequired, "backup store for world " + target.worldName));
            }

            if (totalWorldSize <= 0L) {
                return warnings;
            }

            warnings.add(
                "All-world backup estimate: temporary world copies " + formatBytes(totalWorldSize)
                    + " + backup storage up to " + formatBytes(totalStoreRequired)
                    + "; worst-case total about " + formatBytes(totalWorldSize + totalStoreRequired) + "."
            );
            requirements.add(0, new SpaceRequirement(tempBase, totalWorldSize, "temporary world copies"));
            warnings.addAll(buildGroupedSpaceWarnings(requirements));
        } catch (Exception e) {
            McBackupMod.LOGGER.warn("Failed to estimate all-world backup disk space: {}", e.getMessage());
        }

        return warnings;
    }

    public static List<String> getEnvironmentBackupSpaceWarnings(MinecraftServer server) {
        List<String> warnings = new ArrayList<String>();
        if (server == null) {
            return warnings;
        }

        try {
            BackupTask probe = new BackupTask(server);
            File liveWorldDir = probe.getWorldDirectory();
            File gameRoot = probe.getGameRootDirectory();
            if (liveWorldDir == null || !liveWorldDir.isDirectory() || gameRoot == null || !gameRoot.isDirectory()) {
                return warnings;
            }

            ForgeBackupConfig cfg = ForgeBackupConfig.load();
            String worldName = probe.resolveWorldName(liveWorldDir);
            Path worldStoreDir = new File(cfg.getBackupStoreDir(), worldName).toPath();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, probe.resolveEnvironmentName(gameRoot));
            long environmentSize = estimateIncludedSize(
                cfg,
                gameRoot.toPath(),
                "environment",
                environmentStoreDir,
                cfg.getEnvironmentPolicyFile().toPath(),
                Arrays.asList(liveWorldDir.toPath(), cfg.getTempCopyBaseDir().toPath(), cfg.getBackupStoreDir().toPath())
            );
            if (environmentSize <= 0L) {
                return warnings;
            }

            long storeRequired = Files.exists(environmentStoreDir.resolve("store.db")) ? 0L : environmentSize;
            warnings.add(
                "Environment backup estimate: scanned environment data " + formatBytes(environmentSize)
                    + " + backup storage up to " + formatBytes(storeRequired)
                    + "; worst-case total about " + formatBytes(environmentSize + storeRequired) + "."
            );

            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            requirements.add(new SpaceRequirement(environmentStoreDir, storeRequired, "environment backup store"));
            warnings.addAll(buildGroupedSpaceWarnings(requirements));
        } catch (Exception e) {
            McBackupMod.LOGGER.warn("Failed to estimate environment backup disk space: {}", e.getMessage());
        }

        return warnings;
    }

    private static List<WorldBackupTarget> collectWorldBackupTargets(MinecraftServer server) {
        List<WorldBackupTarget> targets = new ArrayList<WorldBackupTarget>();
        if (server == null) {
            return targets;
        }

        BackupTask probe = new BackupTask(server);
        File liveWorldDir = probe.getWorldDirectory();
        File gameRoot = probe.getGameRootDirectory();
        LinkedHashMap<String, WorldBackupTarget> byPath = new LinkedHashMap<String, WorldBackupTarget>();

        if (liveWorldDir != null && liveWorldDir.isDirectory()) {
            Path liveWorldRoot = liveWorldDir.toPath().toAbsolutePath().normalize();
            byPath.put(liveWorldRoot.toString(), new WorldBackupTarget(liveWorldRoot, probe.resolveWorldName(liveWorldDir), true));
        }

        File savesDir = new File(gameRoot, "saves");
        File[] children = savesDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child == null || !child.isDirectory() || !Files.exists(child.toPath().resolve("level.dat"))) {
                    continue;
                }
                Path normalized = child.toPath().toAbsolutePath().normalize();
                String key = normalized.toString();
                if (!byPath.containsKey(key)) {
                    byPath.put(key, new WorldBackupTarget(normalized, probe.resolveWorldName(child), false));
                }
            }
        }

        targets.addAll(byPath.values());
        return targets;
    }

    private static List<WorldBackupTarget> collectAdditionalWorldBackupTargets(MinecraftServer server, Path currentWorldRoot) {
        List<WorldBackupTarget> allTargets = collectWorldBackupTargets(server);
        if (currentWorldRoot == null) {
            return allTargets;
        }

        Path normalizedCurrent = currentWorldRoot.toAbsolutePath().normalize();
        List<WorldBackupTarget> additional = new ArrayList<WorldBackupTarget>();
        for (WorldBackupTarget target : allTargets) {
            if (!normalizedCurrent.equals(target.worldRoot.toAbsolutePath().normalize())) {
                additional.add(target.withCurrentWorld(false));
            }
        }
        return additional;
    }

    private static boolean isWorldRoot(Path candidate) {
        if (candidate == null || !Files.isDirectory(candidate)) {
            return false;
        }
        return Files.exists(candidate.resolve("level.dat"));
    }

    private static String buildEnvironmentBackupSuccessMessage(JsonObject notify, long durationSeconds) {
        if (notify == null) {
            return String.format("Environment backup successful (%d seconds)", durationSeconds);
        }

        String version = notify.has("latest_environment_snapshot_version")
            ? notify.get("latest_environment_snapshot_version").getAsString()
            : "unknown";
        long sourceSize = notify.has("environment_source_size") ? notify.get("environment_source_size").getAsLong() : 0L;
        long addedSize = notify.has("environment_snapshot_added_size") ? notify.get("environment_snapshot_added_size").getAsLong() : 0L;
        long storeTotalSize = notify.has("environment_store_total_size") ? notify.get("environment_store_total_size").getAsLong() : 0L;
        return "Environment backup #" + version + " complete (" + durationSeconds + " seconds)."
            + " Source: " + formatBytes(sourceSize)
            + ". Added: " + formatBytes(addedSize)
            + ". Store total: " + formatBytes(storeTotalSize) + ".";
    }

    private static long estimateDirectorySize(Path root) throws IOException {
        final long[] total = new long[] {0L};
        try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                try {
                    total[0] += Files.size(path);
                } catch (IOException ignored) {
                }
            });
        }
        return total[0];
    }

    private static long estimateDirectorySize(Path root, List<Path> excludedRoots) throws IOException {
        final long[] total = new long[] {0L};
        List<Path> normalizedExcluded = new ArrayList<Path>();
        for (Path excludedRoot : excludedRoots) {
            normalizedExcluded.add(excludedRoot.toAbsolutePath().normalize());
        }
        try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                Path normalized = path.toAbsolutePath().normalize();
                for (Path excludedRoot : normalizedExcluded) {
                    if (normalized.startsWith(excludedRoot)) {
                        return;
                    }
                }
                try {
                    total[0] += Files.size(path);
                } catch (IOException ignored) {
                }
            });
        }
        return total[0];
    }

    private static long estimateIncludedSize(
        ForgeBackupConfig cfg,
        Path sourceRoot,
        String snapshotKind,
        Path storePath,
        Path policyFile,
        List<Path> excludePaths
    ) throws IOException, InterruptedException {
        BackupTask task = new BackupTask(null);
        List<String> enginePrefix = task.engineCommand(cfg);
        if (enginePrefix == null || enginePrefix.isEmpty()) {
            throw new IOException("The backup engine is unavailable for size estimation");
        }

        List<String> command = new ArrayList<String>();
        command.addAll(enginePrefix);
        command.add("estimate-size");
        command.add("--source-path");
        command.add(sourceRoot.toAbsolutePath().toString());
        command.add("--snapshot-kind");
        command.add(snapshotKind);
        command.add("--store-path");
        command.add(storePath.toAbsolutePath().toString());
        command.add("--policy-file");
        command.add(policyFile.toAbsolutePath().toString());
        for (Path excludePath : excludePaths) {
            command.add("--exclude-path");
            command.add(excludePath.toAbsolutePath().toString());
        }

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        String pythonPath = task.resolvePythonPath(cfg);
        if (pythonPath != null && !pythonPath.isEmpty()) {
            pb.environment().put("PYTHONPATH", pythonPath);
        }

        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        try (Scanner scanner = new Scanner(process.getInputStream())) {
            while (scanner.hasNextLine()) {
                String line = scanner.nextLine().trim();
                if (line.isEmpty()) {
                    continue;
                }
                output.append(line);
            }
        }

        boolean finished = process.waitFor(2, TimeUnit.MINUTES);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("Timed out estimating filtered source size");
        }
        if (process.exitValue() != 0) {
            throw new IOException("Filtered size estimate failed with exit code " + process.exitValue());
        }
        return Long.parseLong(output.toString().trim());
    }

    private static Path existingPathForUsage(Path path) {
        Path candidate = path.toAbsolutePath().normalize();
        while (candidate != null && !Files.exists(candidate)) {
            candidate = candidate.getParent();
        }
        return candidate != null ? candidate : path.toAbsolutePath().normalize();
    }

    private static long findUsableSpace(Path path) {
        try {
            return existingPathForUsage(path).toFile().getUsableSpace();
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static boolean shouldWarnForUsage(long requiredBytes, long freeBytes) {
        if (requiredBytes <= 0L || freeBytes <= 0L) {
            return false;
        }
        return requiredBytes >= (long) (freeBytes * SPACE_WARNING_FRACTION)
            || (freeBytes - requiredBytes) < SPACE_WARNING_HEADROOM;
    }

    private static String formatBytes(long sizeBytes) {
        if (sizeBytes < 1024L) {
            return sizeBytes + " B";
        }
        if (sizeBytes < 1024L * 1024L) {
            return String.format("%.1f KiB", sizeBytes / 1024.0);
        }
        if (sizeBytes < 1024L * 1024L * 1024L) {
            return String.format("%.1f MiB", sizeBytes / 1024.0 / 1024.0);
        }
        return String.format("%.2f GiB", sizeBytes / 1024.0 / 1024.0 / 1024.0);
    }

    private static Path defaultEnvironmentStorePath(Path worldStoreDir, String environmentName) {
        Path parent = worldStoreDir.toAbsolutePath().getParent();
        if (parent == null) {
            parent = worldStoreDir.toAbsolutePath();
        }
        return parent.resolve("_environments").resolve(environmentName);
    }

    private static List<String> buildGroupedSpaceWarnings(List<SpaceRequirement> requirements) {
        Map<String, Long> requiredByFilesystem = new HashMap<String, Long>();
        Map<String, Long> freeByFilesystem = new HashMap<String, Long>();
        Map<String, List<String>> descriptionsByFilesystem = new HashMap<String, List<String>>();

        for (SpaceRequirement requirement : requirements) {
            if (requirement.requiredBytes <= 0L) {
                continue;
            }
            String key = filesystemKey(requirement.path);
            requiredByFilesystem.put(key, requiredByFilesystem.containsKey(key)
                ? requiredByFilesystem.get(key) + requirement.requiredBytes
                : requirement.requiredBytes);
            freeByFilesystem.put(key, findUsableSpace(requirement.path));
            if (!descriptionsByFilesystem.containsKey(key)) {
                descriptionsByFilesystem.put(key, new ArrayList<String>());
            }
            descriptionsByFilesystem.get(key).add(requirement.description);
        }

        List<String> warnings = new ArrayList<String>();
        for (Map.Entry<String, Long> entry : requiredByFilesystem.entrySet()) {
            long requiredBytes = entry.getValue();
            long freeBytes = freeByFilesystem.get(entry.getKey());
            if (!shouldWarnForUsage(requiredBytes, freeBytes)) {
                continue;
            }
            warnings.add(
                "Backup may use about " + formatBytes(requiredBytes)
                    + " on the filesystem containing " + joinDescriptions(descriptionsByFilesystem.get(entry.getKey()))
                    + "; available space is " + formatBytes(freeBytes) + "."
            );
        }
        return warnings;
    }

    private static String filesystemKey(Path path) {
        try {
            return Files.getFileStore(existingPathForUsage(path)).toString();
        } catch (Exception ignored) {
            return existingPathForUsage(path).toAbsolutePath().normalize().toString();
        }
    }

    private static String joinDescriptions(List<String> descriptions) {
        if (descriptions == null || descriptions.isEmpty()) {
            return "backup data";
        }
        return String.join(", ", descriptions);
    }

    private static final class SpaceRequirement {
        private final Path path;
        private final long requiredBytes;
        private final String description;

        private SpaceRequirement(Path path, long requiredBytes, String description) {
            this.path = path;
            this.requiredBytes = requiredBytes;
            this.description = description;
        }
    }

    private static File resolveVenvPythonForConfig(ForgeBackupConfig cfg, File projectRoot) {
        File venvDir;
        if (cfg.venvPath != null && !cfg.venvPath.isEmpty()) {
            File configured = new File(cfg.venvPath);
            venvDir = configured.isAbsolute()
                ? configured
                : new File(System.getProperty("user.dir"), cfg.venvPath);
        } else {
            venvDir = new File(projectRoot, ".venv");
        }

        String os = System.getProperty("os.name").toLowerCase();
        return os.contains("win")
            ? new File(new File(venvDir, "Scripts"), "python.exe")
            : new File(new File(venvDir, "bin"), "python");
    }

    private static StandaloneBackupResult runStandaloneWorldBackup(
        BackupTask helper,
        ForgeBackupConfig cfg,
        WorldBackupTarget target,
        String snapshotName,
        boolean includeEnvironment,
        boolean forceValidate
    ) {
        File previousWorldDir = helper.liveWorldDir;
        String previousWorldName = helper.backupWorldName;
        String previousTempCopyPath = helper.tempCopyPath;
        Process previousProcess = helper.activeBackupProcess;

        helper.liveWorldDir = target.worldRoot.toFile();
        helper.backupWorldName = target.worldName;
        helper.tempCopyPath = null;

        try {
            if (!helper.createTempCopy(cfg)) {
                return StandaloneBackupResult.failed(target.worldName, "failed to create temp world copy");
            }

            Process backupProcess = helper.spawnPython(cfg, snapshotName, forceValidate, includeEnvironment);
            if (backupProcess == null) {
                return StandaloneBackupResult.failed(target.worldName, "failed to start backup process");
            }

            helper.activeBackupProcess = backupProcess;
            int exitCode = helper.wait(backupProcess, cfg);
            helper.activeBackupProcess = null;
            if (exitCode == 0) {
                return StandaloneBackupResult.succeeded(target.worldName);
            }

            String reason = readBackupFailureReason(helper, cfg);
            return StandaloneBackupResult.failed(target.worldName, reason != null ? reason : "exit code " + exitCode);
        } catch (Exception e) {
            return StandaloneBackupResult.failed(target.worldName, e.getMessage());
        } finally {
            helper.liveWorldDir = previousWorldDir;
            helper.backupWorldName = previousWorldName;
            helper.tempCopyPath = previousTempCopyPath;
            helper.activeBackupProcess = previousProcess;
        }
    }

    private static String readBackupFailureReason(BackupTask helper, ForgeBackupConfig cfg) {
        try {
            JsonObject obj = helper.readNotificationFile(cfg);
            if (obj != null && obj.has("reason") && !obj.get("reason").isJsonNull()) {
                return obj.get("reason").getAsString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static final class EnvironmentBackupTask extends Thread {
        private final MinecraftServer server;
        private final String snapshotName;
        private final long startTimeMillis;
        private volatile boolean running = false;

        private EnvironmentBackupTask(MinecraftServer server, String snapshotName) {
            super("McBackup-Forge-EnvironmentBackupTask");
            this.server = server;
            this.snapshotName = snapshotName;
            this.startTimeMillis = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            BackupTask helper = new BackupTask(server);
            try {
                ForgeBackupConfig cfg = ForgeBackupConfig.load();
                helper.notifyOps("\u00a7aStarting environment backup...");
                Process backupProcess = helper.spawnEnvironmentBackupProcess(cfg, snapshotName, false);
                if (backupProcess == null) {
                    helper.notifyOps("\u00a7cEnvironment backup failed: could not launch Python process.");
                    return;
                }

                helper.activeBackupProcess = backupProcess;
                int exitCode = helper.wait(backupProcess, cfg);
                helper.activeBackupProcess = null;
                if (exitCode == 0) {
                    JsonObject notify = helper.readNotificationFile(cfg);
                    helper.notifyOps("\u00a7a" + buildEnvironmentBackupSuccessMessage(notify, (System.currentTimeMillis() - startTimeMillis) / 1000L));
                    return;
                }

                String reason = readBackupFailureReason(helper, cfg);
                if (exitCode == 2) {
                    helper.notifyOps("\u00a7cEnvironment backup validation failed" + (reason != null ? ": " + reason : "."));
                } else {
                    helper.notifyOps("\u00a7cEnvironment backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Environment backup task failed", e);
                helper.notifyOps("\u00a7cEnvironment backup failed: " + e.getMessage());
            } finally {
                running = false;
                currentEnvironmentTask = null;
            }
        }

        private boolean isRunning() {
            return running;
        }

        private long getStartTimeMillis() {
            return startTimeMillis;
        }
    }

    // ─── Background task ──────────────────────────────────────────

    static class RestoreTask extends Thread {
        private final MinecraftServer server;
        private final Integer snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final BackupTask helper;
        private volatile boolean running = false;
        private final long startTime;
        private Path restoreSessionRoot;
        private Path restoredWorldRoot;
        private Path restoredEnvironmentRoot;
        private Path progressFilePath;

        RestoreTask(MinecraftServer server, Integer snapshotVersion, Integer environmentSnapshotVersion) {
            super("McBackup-Forge-RestoreTask");
            this.server = server;
            this.snapshotVersion = snapshotVersion;
            this.environmentSnapshotVersion = environmentSnapshotVersion;
            this.helper = new BackupTask(server);
            this.startTime = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;

            try {
                ForgeBackupConfig cfg = ForgeBackupConfig.load();
                helper.announceTempCopyQueueSummary(advanceTempCopyQueue(helper, cfg));

                File liveWorldDir = helper.liveWorldDir != null ? helper.liveWorldDir : helper.getWorldDirectory();
                if (liveWorldDir == null || !liveWorldDir.isDirectory()) {
                    helper.notifyOps("\u00a7cRestore aborted: could not resolve live world root.");
                    return;
                }
                Path liveWorldRoot = liveWorldDir.toPath().toAbsolutePath().normalize();
                progressFilePath = resolveProgressFilePath(liveWorldRoot, cfg);
                Files.deleteIfExists(progressFilePath);
                Path liveEnvironmentRoot = helper.getGameRootDirectory().toPath().toAbsolutePath().normalize();
                seedRestoreProgressTotals(cfg, liveWorldRoot, liveEnvironmentRoot);

                if (environmentSnapshotVersion != null && cfg.backupAllWorldsBeforeEnvironmentRestore) {
                    List<WorldBackupTarget> additionalTargets = collectAdditionalWorldBackupTargets(server, liveWorldRoot);
                    for (WorldBackupTarget target : additionalTargets) {
                        StandaloneBackupResult result = runTrackedStandaloneWorldBackup(cfg, target);
                        if (!result.success) {
                            helper.notifyOps(
                                "\u00a7cRestore aborted because the pre-restore backup for world "
                                    + target.worldName
                                    + " failed"
                                    + (result.reason != null ? ": " + result.reason : ".")
                            );
                            return;
                        }
                    }
                }

                helper.disableSaving();

                if (!helper.createTempCopy(cfg)) {
                    helper.enableSaving();
                    helper.notifyOps("\u00a7cRestore aborted: failed to create pre-restore world copy.");
                    return;
                }

                Process preRestoreBackup = helper.spawnPython(
                    cfg,
                    buildCurrentWorldPreRestoreBackupName(),
                    true,
                    true,
                    progressFilePath.toAbsolutePath().toString()
                );
                if (preRestoreBackup == null) {
                    helper.enableSaving();
                    helper.notifyOps("\u00a7cRestore aborted: failed to start pre-restore backup.");
                    return;
                }

                helper.activeBackupProcess = preRestoreBackup;
                int backupExit = waitForRestoreProcess(preRestoreBackup, cfg, progressFilePath);
                helper.activeBackupProcess = null;
                if (backupExit != 0) {
                    helper.enableSaving();
                    notifyPreRestoreBackupFailure(cfg, backupExit);
                    return;
                }

                long completedAt = System.currentTimeMillis();
                long worldTick = resolveCurrentWorldTick(server);
                lastSuccessfulBackupCompletedAtMs = completedAt;
                lastSuccessfulBackupWorldTick = worldTick;
                ForgeWorldSettings.update(server, worldSettings -> {
                    worldSettings.lastSuccessfulBackupCompletedAtMs = Long.valueOf(completedAt);
                    worldSettings.lastSuccessfulBackupWorldTick = Long.valueOf(worldTick);
                });
                if (snapshotVersion != null) {
                    helper.notifyOps("\u00a7aPre-restore backup complete. Restoring snapshot #" + snapshotVersion + " now...");
                } else {
                    helper.notifyOps("\u00a7aPre-restore backup complete. Restoring environment snapshot #" + environmentSnapshotVersion + " now...");
                }

                boolean restoreEnvironment = environmentSnapshotVersion != null;
                Path worldRelativePath = null;
                if (restoreEnvironment) {
                    try {
                        worldRelativePath = liveEnvironmentRoot.relativize(liveWorldRoot);
                    } catch (Exception e) {
                        helper.enableSaving();
                        helper.notifyOps("\u00a7cRestore aborted: world root is not inside the current environment root.");
                        return;
                    }
                    Path sessionParent = liveEnvironmentRoot.getParent();
                    if (sessionParent == null) {
                        sessionParent = liveEnvironmentRoot;
                    }
                    restoreSessionRoot = sessionParent.resolve("mcbackup_env_restore_" + startTime);
                    restoredEnvironmentRoot = restoreSessionRoot.resolve(liveEnvironmentRoot.getFileName().toString());
                    restoredWorldRoot = restoredEnvironmentRoot.resolve(worldRelativePath);
                } else {
                    restoreSessionRoot = helper.getRestoreSessionBaseDirectory(cfg).toPath().resolve("mcbackup_restore_" + startTime);
                    restoredWorldRoot = restoreSessionRoot.resolve(liveWorldDir.getName());
                }
                Files.createDirectories(restoreSessionRoot);

                if (restoreEnvironment) {
                    if (!runEnvironmentRestoreProcess(cfg, liveWorldRoot, liveEnvironmentRoot, restoredEnvironmentRoot)) {
                        helper.enableSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    if (snapshotVersion != null && !runRestoreProcess(cfg, liveWorldRoot, restoredWorldRoot)) {
                        helper.enableSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    if (snapshotVersion != null) {
                        restoredWorldRoot = normalizePreparedWorldRoot(restoredWorldRoot, liveWorldRoot);
                    }
                    if (snapshotVersion != null && !verifyPreparedRestoreOutput(restoredWorldRoot, false)) {
                        helper.enableSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    Path rollbackEnvironmentRoot = liveEnvironmentRoot.getParent() != null
                        ? liveEnvironmentRoot.getParent().resolve(liveEnvironmentRoot.getFileName().toString() + "__mcbackup_old_" + startTime)
                        : liveEnvironmentRoot.resolveSibling(liveEnvironmentRoot.getFileName().toString() + "__mcbackup_old_" + startTime);
                    Path rollbackWorldRoot = rollbackEnvironmentRoot.resolve(worldRelativePath);
                    recordPreparedEnvironmentRestoreState(
                        liveWorldRoot,
                        restoredWorldRoot,
                        rollbackWorldRoot,
                        liveEnvironmentRoot,
                        restoredEnvironmentRoot,
                        rollbackEnvironmentRoot,
                        worldRelativePath,
                        snapshotVersion == null
                    );
                    if (!startExternalEnvironmentRestoreHelper(cfg)) {
                        helper.enableSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                } else {
                    if (!runRestoreProcess(cfg, liveWorldRoot, restoredWorldRoot)) {
                        helper.enableSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    restoredWorldRoot = normalizePreparedWorldRoot(restoredWorldRoot, liveWorldRoot);
                    if (!verifyPreparedRestoreOutput(restoredWorldRoot, false)) {
                        helper.enableSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    Path rollbackWorldRoot = restoreSessionRoot.resolve("rollback").resolve(liveWorldDir.getName() + "__mcbackup_old_" + startTime);
                    recordPreparedRestoreState(liveWorldRoot, restoredWorldRoot, rollbackWorldRoot);
                }
                notifyRestorePrepared();
                requestServerShutdown();
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Restore task failed", e);
                helper.enableSaving();
                helper.notifyOps("\u00a7cRestore failed: " + e.getMessage());
                cleanupRestoreArtifacts();
            } finally {
                helper.activeBackupProcess = null;
                currentRestoreTask = null;
                running = false;
            }
        }

        boolean isRunning() {
            return running;
        }

        long getStartTimeMillis() {
            return startTime;
        }

        private String buildCurrentWorldPreRestoreBackupName() {
            return buildPreRestoreBackupName(snapshotVersion, environmentSnapshotVersion, true);
        }

        private String buildAdditionalWorldPreRestoreBackupName() {
            return buildPreRestoreBackupName(snapshotVersion, environmentSnapshotVersion, false);
        }

        private void notifyPreRestoreBackupFailure(ForgeBackupConfig cfg, int exitCode) {
            String reason = null;
            try {
                JsonObject obj = helper.readNotificationFile(cfg);
                if (obj != null && obj.has("reason") && !obj.get("reason").isJsonNull()) {
                    reason = obj.get("reason").getAsString();
                }
            } catch (Exception ignored) {
            }

            if (exitCode == 2) {
                helper.notifyOps("\u00a7cRestore aborted because the pre-restore backup validation failed" + (reason != null ? ": " + reason : "."));
                return;
            }
            helper.notifyOps("\u00a7cRestore aborted because the pre-restore backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
        }

        private StandaloneBackupResult runTrackedStandaloneWorldBackup(ForgeBackupConfig cfg, WorldBackupTarget target) {
            BackupTask trackedHelper = new BackupTask(server);
            File previousWorldDir = trackedHelper.liveWorldDir;
            String previousWorldName = trackedHelper.backupWorldName;
            String previousTempCopyPath = trackedHelper.tempCopyPath;
            Process previousProcess = trackedHelper.activeBackupProcess;

            trackedHelper.liveWorldDir = target.worldRoot.toFile();
            trackedHelper.backupWorldName = target.worldName;
            trackedHelper.tempCopyPath = null;

            try {
                if (!trackedHelper.createTempCopy(cfg)) {
                    return StandaloneBackupResult.failed(target.worldName, "failed to create temp world copy");
                }

                Process backupProcess = trackedHelper.spawnPython(
                    cfg,
                    buildAdditionalWorldPreRestoreBackupName(),
                    true,
                    false,
                    progressFilePath.toAbsolutePath().toString()
                );
                if (backupProcess == null) {
                    return StandaloneBackupResult.failed(target.worldName, "failed to start backup process");
                }

                trackedHelper.activeBackupProcess = backupProcess;
                int exitCode = waitForRestoreProcess(backupProcess, cfg, progressFilePath);
                trackedHelper.activeBackupProcess = null;
                if (exitCode == 0) {
                    return StandaloneBackupResult.succeeded(target.worldName);
                }

                String reason = readBackupFailureReason(trackedHelper, cfg);
                return StandaloneBackupResult.failed(target.worldName, reason != null ? reason : "exit code " + exitCode);
            } catch (Exception e) {
                return StandaloneBackupResult.failed(target.worldName, e.getMessage());
            } finally {
                trackedHelper.liveWorldDir = previousWorldDir;
                trackedHelper.backupWorldName = previousWorldName;
                trackedHelper.tempCopyPath = previousTempCopyPath;
                trackedHelper.activeBackupProcess = previousProcess;
            }
        }

        private boolean runRestoreProcess(ForgeBackupConfig cfg, Path liveWorldRoot, Path outputPath) {
            try {
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("\u00a7cRestore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
                Path storeDir = new File(cfg.getBackupStoreDir(), worldName).toPath();

                List<String> command = new ArrayList<String>();
                command.addAll(enginePrefix);
                command.add("--store");
                command.add(storeDir.toAbsolutePath().toString());
                command.add("restore");
                command.add(String.valueOf(snapshotVersion));
                command.add(outputPath.toAbsolutePath().toString());
                command.add("--progress-file");
                command.add(progressFilePath.toAbsolutePath().toString());

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = helper.resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                McBackupMod.LOGGER.info("Spawning restore process: {}", String.join(" ", command));
                Process process = pb.start();
                int exitCode = waitForRestoreProcess(process, cfg, progressFilePath);
                if (exitCode != 0) {
                    helper.notifyOps("\u00a7cRestore failed while rebuilding snapshot #" + snapshotVersion + " (exit code " + exitCode + ").");
                    return false;
                }
                return true;
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to run restore process", e);
                helper.notifyOps("\u00a7cRestore failed: " + e.getMessage());
                return false;
            }
        }

        private boolean runEnvironmentRestoreProcess(ForgeBackupConfig cfg, Path liveWorldRoot, Path liveEnvironmentRoot, Path outputPath) {
            try {
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("\u00a7cEnvironment restore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
                Path worldStoreDir = new File(cfg.getBackupStoreDir(), worldName).toPath();
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot.toFile()));

                List<String> command = new ArrayList<String>();
                command.addAll(enginePrefix);
                command.add("--store");
                command.add(environmentStoreDir.toAbsolutePath().toString());
                command.add("restore");
                command.add(String.valueOf(environmentSnapshotVersion));
                command.add(outputPath.toAbsolutePath().toString());
                command.add("--progress-file");
                command.add(progressFilePath.toAbsolutePath().toString());

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = helper.resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                McBackupMod.LOGGER.info("Spawning environment restore process: {}", String.join(" ", command));
                Process process = pb.start();
                int exitCode = waitForRestoreProcess(process, cfg, progressFilePath);
                if (exitCode != 0) {
                    helper.notifyOps("\u00a7cEnvironment restore failed while rebuilding snapshot #" + environmentSnapshotVersion + " (exit code " + exitCode + ").");
                    return false;
                }
                if (!verifyPreparedRestoreOutput(outputPath, true)) {
                    return false;
                }
                return true;
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to run environment restore process", e);
                helper.notifyOps("\u00a7cEnvironment restore failed: " + e.getMessage());
                return false;
            }
        }

        private int waitForRestoreProcess(Process process, ForgeBackupConfig cfg, Path progressPath) {
            Thread outputThread = new Thread(() -> {
                try (Scanner sc = new Scanner(process.getInputStream())) {
                    while (sc.hasNextLine()) {
                        String line = sc.nextLine();
                        if (cfg.verbose) {
                            McBackupMod.LOGGER.info("[backup] {}", line);
                        }
                    }
                }
            }, "McBackup-RestoreProcOutput");
            outputThread.start();

            long nextAnnouncementAt = System.currentTimeMillis() + RESTORE_PROGRESS_ANNOUNCE_INTERVAL_MS;
            try {
                while (true) {
                    if (process.waitFor(RESTORE_PROGRESS_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                        return process.exitValue();
                    }

                    long now = System.currentTimeMillis();
                    if (now >= nextAnnouncementAt) {
                        announceProgress(progressPath);
                        nextAnnouncementAt = now + RESTORE_PROGRESS_ANNOUNCE_INTERVAL_MS;
                    }
                }
            } catch (InterruptedException e) {
                McBackupMod.LOGGER.error("Restore process interrupted", e);
                process.destroyForcibly();
                return -1;
            }
        }

        private void announceProgress(Path progressPath) {
            Double progressPercent = readOverallProgressPercent(progressPath);
            if (progressPercent == null) {
                return;
            }
            helper.notifyOps("\u00a7eRestore progress: " + String.format("%.2f", progressPercent.doubleValue()) + "% complete.");
        }

        private void seedRestoreProgressTotals(ForgeBackupConfig cfg, Path liveWorldRoot, Path liveEnvironmentRoot) throws IOException, InterruptedException {
            String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
            Path worldStoreDir = new File(cfg.getBackupStoreDir(), worldName).toPath();

            int restoreRegionTotal = 0;
            int restoreNonRegionTotal = 0;
            if (environmentSnapshotVersion != null) {
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot.toFile()));
                int[] environmentCounts = querySnapshotCounts(cfg, environmentStoreDir, environmentSnapshotVersion.intValue());
                restoreRegionTotal += environmentCounts[0];
                restoreNonRegionTotal += environmentCounts[1];
            }
            if (snapshotVersion != null) {
                int[] worldCounts = querySnapshotCounts(cfg, worldStoreDir, snapshotVersion.intValue());
                restoreRegionTotal += worldCounts[0];
                restoreNonRegionTotal += worldCounts[1];
            }

            JsonObject progress = readProgressFile(progressFilePath);
            if (progress == null) {
                progress = new JsonObject();
            }
            progress.addProperty("phase", "restore");
            progress.addProperty("restore_region_total", restoreRegionTotal);
            progress.addProperty("restore_region_completed", 0);
            progress.addProperty("restore_non_region_total", restoreNonRegionTotal);
            progress.addProperty("restore_non_region_completed", 0);
            progress.addProperty("updated_at", Instant.now().toString());
            writeProgressFile(progressFilePath, progress);
        }

        private int[] querySnapshotCounts(ForgeBackupConfig cfg, Path storeDir, int version) throws IOException, InterruptedException {
            List<String> enginePrefix = helper.engineCommand(cfg);
            if (enginePrefix == null || enginePrefix.isEmpty()) {
                throw new IOException("The backup engine is unavailable.");
            }

            List<String> command = new ArrayList<String>();
            command.addAll(enginePrefix);
            command.add("--store");
            command.add(storeDir.toAbsolutePath().toString());
            command.add("snapshot-counts");
            command.add(String.valueOf(version));
            command.add("--json");

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            String pythonPath = helper.resolvePythonPath(cfg);
            if (pythonPath != null && !pythonPath.isEmpty()) {
                pb.environment().put("PYTHONPATH", pythonPath);
            }

            Process process = pb.start();
            StringBuilder output = new StringBuilder();
            try (Scanner scanner = new Scanner(process.getInputStream(), "UTF-8")) {
                while (scanner.hasNextLine()) {
                    output.append(scanner.nextLine());
                }
            }

            if (!process.waitFor(2, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("Timed out while reading snapshot counts for version " + version + ".");
            }
            if (process.exitValue() != 0) {
                throw new IOException("Snapshot counts command failed for version " + version + ": " + output.toString());
            }

            JsonObject counts;
            try {
                counts = (JsonObject) JsonParser.class.getMethod("parseString", String.class).invoke(null, output.toString());
            } catch (Exception ignored) {
                counts = new JsonParser().parse(output.toString()).getAsJsonObject();
            }
            return new int[] {
                jsonInt(counts, "region_file_count", 0),
                jsonInt(counts, "other_file_count", 0)
            };
        }

        private Double readOverallProgressPercent(Path progressPath) {
            JsonObject progress = readProgressFile(progressPath);
            if (progress == null) {
                return null;
            }

            double backupCompletion = phaseCompletion(
                progress,
                "backup_non_region_total",
                "backup_non_region_completed",
                "backup_region_total",
                "backup_region_completed"
            );
            double validationCompletion = phaseCompletion(
                progress,
                "validation_non_region_total",
                "validation_non_region_completed",
                "validation_region_total",
                "validation_region_completed"
            );
            double restoreCompletion = phaseCompletion(
                progress,
                "restore_non_region_total",
                "restore_non_region_completed",
                "restore_region_total",
                "restore_region_completed"
            );
            double total = ((backupCompletion + validationCompletion + restoreCompletion) / 3.0d) * 100.0d;
            return Double.valueOf(Math.round(total * 100.0d) / 100.0d);
        }

        private double phaseCompletion(
            JsonObject progress,
            String nonRegionTotalKey,
            String nonRegionCompletedKey,
            String regionTotalKey,
            String regionCompletedKey
        ) {
            double nonRegionWeight = 0.2d;
            double regionWeight = 0.8d;
            double weightedCompletion = 0.0d;
            double weightSum = 0.0d;

            double nonRegionCompletion = categoryCompletion(progress, nonRegionTotalKey, nonRegionCompletedKey);
            if (nonRegionCompletion >= 0.0d) {
                weightedCompletion += nonRegionWeight * nonRegionCompletion;
                weightSum += nonRegionWeight;
            }

            double regionCompletion = categoryCompletion(progress, regionTotalKey, regionCompletedKey);
            if (regionCompletion >= 0.0d) {
                weightedCompletion += regionWeight * regionCompletion;
                weightSum += regionWeight;
            }

            if (weightSum <= 0.0d) {
                return 0.0d;
            }

            return weightedCompletion / weightSum;
        }

        private double categoryCompletion(JsonObject progress, String totalKey, String completedKey) {
            int total = jsonInt(progress, totalKey, -1);
            int completed = jsonInt(progress, completedKey, 0);
            if (total < 0) {
                return -1.0d;
            }
            if (total == 0) {
                return 1.0d;
            }
            double fraction = completed / (double) total;
            return Math.max(0.0d, Math.min(1.0d, fraction));
        }

        private int jsonInt(JsonObject object, String key, int defaultValue) {
            if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
                return defaultValue;
            }
            try {
                return object.get(key).getAsInt();
            } catch (Exception ignored) {
                return defaultValue;
            }
        }

        private JsonObject readProgressFile(Path progressPath) {
            if (progressPath == null || !Files.exists(progressPath)) {
                return null;
            }
            try (FileReader reader = new FileReader(progressPath.toFile())) {
                try {
                    return (JsonObject) JsonParser.class.getMethod("parseReader", java.io.Reader.class)
                        .invoke(null, reader);
                } catch (Exception ignored) {
                    return new JsonParser().parse(reader).getAsJsonObject();
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Could not read progress file {}: {}", progressPath, e.getMessage());
                return null;
            }
        }

        private void writeProgressFile(Path progressPath, JsonObject progress) throws IOException {
            Files.createDirectories(progressPath.getParent());
            Path tempPath = progressPath.resolveSibling(progressPath.getFileName().toString() + ".tmp");
            Files.write(tempPath, progress.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tempPath, progressPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }

        private Path resolveProgressFilePath(Path liveWorldRoot, ForgeBackupConfig cfg) {
            String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
            return new File(
                cfg.getNotifyDirectory(worldName),
                RESTORE_PROGRESS_FILE_PREFIX + startTime + ".json"
            ).toPath();
        }

        private boolean verifyPreparedRestoreOutput(Path outputPath, boolean environmentRestore) {
            try {
                if (outputPath == null || !Files.isDirectory(outputPath)) {
                    helper.notifyOps(environmentRestore
                        ? "\u00a7cEnvironment restore failed: the restored files were not created."
                        : "\u00a7cRestore failed: the restored world files were not created.");
                    return false;
                }
                try (java.util.stream.Stream<Path> children = Files.list(outputPath)) {
                    if (!children.findAny().isPresent()) {
                        helper.notifyOps(environmentRestore
                            ? "\u00a7cEnvironment restore failed: the restored files directory is empty."
                            : "\u00a7cRestore failed: the restored world directory is empty.");
                        return false;
                    }
                }
                return true;
            } catch (IOException e) {
                helper.notifyOps(environmentRestore
                    ? "\u00a7cEnvironment restore failed while verifying restored files: " + e.getMessage()
                    : "\u00a7cRestore failed while verifying restored files: " + e.getMessage());
                return false;
            }
        }

        private Path normalizePreparedWorldRoot(Path preparedRoot, Path liveWorldRoot) throws IOException {
            if (preparedRoot == null || !Files.isDirectory(preparedRoot) || isPreparedWorldRoot(preparedRoot)) {
                return preparedRoot;
            }

            String expectedName = liveWorldRoot != null && liveWorldRoot.getFileName() != null
                ? liveWorldRoot.getFileName().toString()
                : null;
            if (expectedName == null || expectedName.isEmpty()) {
                return preparedRoot;
            }

            List<Path> children = new ArrayList<Path>();
            try (java.util.stream.Stream<Path> stream = Files.list(preparedRoot)) {
                stream.forEach(children::add);
            }
            if (children.size() != 1) {
                return preparedRoot;
            }

            Path nestedRoot = children.get(0);
            if (!Files.isDirectory(nestedRoot) || nestedRoot.getFileName() == null
                || !expectedName.equals(nestedRoot.getFileName().toString())
                || !isPreparedWorldRoot(nestedRoot)) {
                return preparedRoot;
            }

            McBackupMod.LOGGER.warn("Prepared restore world was nested one level too deep; collapsing {} into {}", nestedRoot, preparedRoot);
            try (java.util.stream.Stream<Path> nestedChildren = Files.list(nestedRoot)) {
                for (Path child : nestedChildren.toArray(Path[]::new)) {
                    Files.move(child, preparedRoot.resolve(child.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.deleteIfExists(nestedRoot);
            return preparedRoot;
        }

        private boolean isPreparedWorldRoot(Path candidate) {
            if (candidate == null || !Files.isDirectory(candidate)) {
                return false;
            }
            if (Files.exists(candidate.resolve("level.dat"))) {
                return true;
            }
            return Files.isDirectory(candidate.resolve("region"))
                || Files.isDirectory(candidate.resolve("DIM-1"))
                || Files.isDirectory(candidate.resolve("DIM1"));
        }

        private void cleanupRestoreArtifacts() {
            if (restoreSessionRoot == null) {
                return;
            }
            try {
                File currentWorldDir = helper.getWorldDirectory();
                if (!queueRestoreArtifactsForDeletion(
                    server,
                    currentWorldDir != null ? currentWorldDir.toPath() : null,
                    restoreSessionRoot,
                    restoredEnvironmentRoot,
                    "Restore preparation failed"
                )) {
                    return;
                }
                Path preservedPath = restoredEnvironmentRoot != null ? restoredEnvironmentRoot : restoredWorldRoot;
                if (preservedPath != null && Files.exists(preservedPath)) {
                    helper.notifyOps(restoredEnvironmentRoot != null
                        ? "\u00a7eIncomplete restored files were preserved at: " + preservedPath.toAbsolutePath()
                        : "\u00a7eIncomplete restored world files were preserved at: " + preservedPath.toAbsolutePath());
                } else {
                    helper.notifyOps("\u00a7eIncomplete restore artifacts were preserved at: " + restoreSessionRoot.toAbsolutePath());
                }
                helper.notifyOps("\u00a7eThey have been queued for deletion at the start of the next backup. Copy them somewhere safe first if you want to inspect them.");
                helper.notifyOps("\u00a7eDo not swap this incomplete restore into place manually.");
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Failed to queue restore temp directory {} for later cleanup: {}", restoreSessionRoot, e.getMessage());
            }
        }

        private void notifyRestorePrepared() {
            if (snapshotVersion != null) {
                helper.notifyOps("\u00a7aRestore of world snapshot #" + snapshotVersion + " is ready.");
            } else {
                helper.notifyOps("\u00a7aRestore of environment snapshot #" + environmentSnapshotVersion + " is ready.");
            }
            if (environmentSnapshotVersion != null && snapshotVersion != null) {
                helper.notifyOps("\u00a7eEnvironment snapshot #" + environmentSnapshotVersion + " is also prepared.");
            }
            helper.notifyOps("\u00a7eA pre-restore backup has completed and the restored files have been prepared.");
            if (environmentSnapshotVersion != null) {
                helper.notifyOps("\u00a7eMcBackup must wait for the current game process to exit before swapping the restored environment into place safely.");
                helper.notifyOps("\u00a7eIf Minecraft stays open, close it manually and the restore will finish after exit.");
            } else {
                helper.notifyOps("\u00a7eThe server will now close automatically so McBackup can swap the restored world into place safely.");
            }
            helper.notifyOps("\u00a7eOn the next successful world/server start, McBackup will delete the preserved old on-disk copy.");
        }

        private void recordPreparedRestoreState(Path liveWorldRoot, Path restoredRoot, Path rollbackWorldRoot) throws IOException {
            JsonObject state = new JsonObject();
            String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
            Path worldStoreDir = new File(ForgeBackupConfig.load().getBackupStoreDir(), worldName).toPath().toAbsolutePath().normalize();
            state.addProperty("status", "prepared");
            state.addProperty("snapshot_version", snapshotVersion);
            if (environmentSnapshotVersion != null) {
                state.addProperty("environment_snapshot_version", environmentSnapshotVersion);
            }
            state.addProperty("prepared_at", Instant.now().toString());
            state.addProperty("live_world_path", liveWorldRoot.toAbsolutePath().toString());
            state.addProperty("restored_world_path", restoredRoot.toAbsolutePath().toString());
            state.addProperty("rollback_world_path", rollbackWorldRoot.toAbsolutePath().toString());
            state.addProperty("store_path", worldStoreDir.toString());
            state.addProperty("world_backup_policy_file", ForgeBackupConfig.load().getWorldPolicyFile().getAbsolutePath());
            state.addProperty("world_restore_policy_file", ForgeBackupConfig.load().getWorldRestorePolicyFile().getAbsolutePath());
            if (restoreSessionRoot != null) {
                state.addProperty("restore_session_root", restoreSessionRoot.toAbsolutePath().toString());
            }
            writeRestoreState(server, state);
        }

        private void recordPreparedEnvironmentRestoreState(
            Path liveWorldRoot,
            Path restoredRoot,
            Path rollbackWorldRoot,
            Path liveEnvironmentRoot,
            Path restoredEnvironmentRootPath,
            Path rollbackEnvironmentRoot,
            Path worldRelativePath,
            boolean environmentOnlyRestore
        ) throws IOException {
            JsonObject state = new JsonObject();
            state.addProperty("status", "prepared_external_swap");
            if (snapshotVersion != null) {
                state.addProperty("snapshot_version", snapshotVersion);
            }
            state.addProperty("environment_snapshot_version", environmentSnapshotVersion);
            state.addProperty("prepared_at", Instant.now().toString());
            state.addProperty("live_world_path", liveWorldRoot.toAbsolutePath().toString());
            state.addProperty("restored_world_path", restoredRoot.toAbsolutePath().toString());
            state.addProperty("rollback_world_path", rollbackWorldRoot.toAbsolutePath().toString());
            state.addProperty("live_environment_path", liveEnvironmentRoot.toAbsolutePath().toString());
            state.addProperty("restored_environment_path", restoredEnvironmentRootPath.toAbsolutePath().toString());
            state.addProperty("rollback_environment_path", rollbackEnvironmentRoot.toAbsolutePath().toString());
            state.addProperty("world_relative_path", worldRelativePath.toString().replace(File.separatorChar, '/'));
            state.addProperty("environment_only_restore", environmentOnlyRestore);
            if (restoreSessionRoot != null) {
                state.addProperty("restore_session_root", restoreSessionRoot.toAbsolutePath().toString());
            }

            JsonArray excludePaths = new JsonArray();
            excludePaths.add(new JsonPrimitive(worldRelativePath.toString().replace(File.separatorChar, '/')));

            String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
            Path worldStoreDir = new File(ForgeBackupConfig.load().getBackupStoreDir(), worldName).toPath().toAbsolutePath().normalize();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot.toFile())).toAbsolutePath().normalize();
            state.addProperty("store_path", worldStoreDir.toString());
            state.addProperty("environment_store_path", environmentStoreDir.toString());
            Path tempBaseDir = ForgeBackupConfig.load().getTempCopyBaseDir().toPath().toAbsolutePath().normalize();
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, worldStoreDir);
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, environmentStoreDir);
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, tempBaseDir);
            state.add("environment_preserve_exclude_relpaths", excludePaths);
            writeRestoreState(server, state);
        }

        private void addRelativeExcludePath(JsonArray values, Path root, Path candidate) {
            try {
                Path relative = root.toAbsolutePath().normalize().relativize(candidate.toAbsolutePath().normalize());
                if (!relative.toString().startsWith("..")) {
                    String value = relative.toString().replace(File.separatorChar, '/');
                    if (!value.isEmpty()) {
                        values.add(new JsonPrimitive(value));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private boolean startExternalEnvironmentRestoreHelper(ForgeBackupConfig cfg) {
            try {
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("\u00a7cRestore failed: no usable Python executable found for deferred environment swap.");
                    return false;
                }

                long pid = currentProcessId();
                if (pid <= 0L) {
                    helper.notifyOps("\u00a7cRestore failed: could not determine the current process ID for deferred environment swap.");
                    return false;
                }

                List<String> command = new ArrayList<String>();
                command.addAll(enginePrefix);
                command.add("complete-restore-swap");
                command.add("--state-file");
                command.add(getRestoreStatePath(server).toAbsolutePath().toString());
                command.add("--wait-pid");
                command.add(String.valueOf(pid));

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = helper.resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                File helperLog = restoreSessionRoot.resolve("environment-restore-helper.log").toFile();
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(helperLog));
                pb.start();
                McBackupMod.LOGGER.info("Spawned deferred environment restore helper: {}", String.join(" ", command));
                return true;
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to start deferred environment restore helper", e);
                helper.notifyOps("\u00a7cRestore failed: could not start the deferred environment restore helper.");
                return false;
            }
        }

        private void requestServerShutdown() {
            ForgeBackupConfig cfg = ForgeBackupConfig.load();
            if (environmentSnapshotVersion == null && ForgeWorldSettings.isSingleplayerServer(server)
                    && FMLCommonHandler.instance().getSide().isClient()) {
                // World-only restore: back to the title screen; the swap runs when the
                // integrated server has stopped, and the world reopens.
                String worldFolder = liveWorldFolderName();
                SingleplayerRestoreFlow.requestLeave(worldFolder, cfg.reopenWorldAfterRestore);
                McBackupMod.LOGGER.info("Requested leaving world {} to the title screen for the restore swap", worldFolder);
                return;
            }
            if (environmentSnapshotVersion != null) {
                if (requestFullApplicationShutdown()) {
                    McBackupMod.LOGGER.info("Requested full application shutdown for deferred environment restore");
                    return;
                }
                if (ForgeWorldSettings.isSingleplayerServer(server)) {
                    helper.notifyOps("\u00a7eEnvironment restore is waiting for the Minecraft process to exit. If the client stays open, close it manually.");
                }
            }
            if (invokeShutdownMethod(server, "initiateShutdown", "stopServer", "shutdown", "stop")) {
                McBackupMod.LOGGER.info("Requested server shutdown for deferred restore swap");
                return;
            }

            if (ForgeWorldSettings.isSingleplayerServer(server)) {
                Thread shutdownHelperHook = buildWorldRestoreShutdownHelperHook(cfg);
                if (shutdownHelperHook != null) {
                    Runtime runtime = Runtime.getRuntime();
                    boolean hookRegistered = false;
                    boolean shutdownRequested = false;
                    try {
                        runtime.addShutdownHook(shutdownHelperHook);
                        hookRegistered = true;
                        if (requestFullApplicationShutdown()) {
                            shutdownRequested = true;
                            McBackupMod.LOGGER.info("Requested full application shutdown fallback for deferred restore swap");
                            return;
                        }
                    } catch (IllegalStateException ignored) {
                    } finally {
                        if (hookRegistered && !shutdownRequested) {
                            try {
                                runtime.removeShutdownHook(shutdownHelperHook);
                            } catch (IllegalStateException ignored) {
                            }
                        }
                    }
                }
            } else if (requestFullApplicationShutdown()) {
                McBackupMod.LOGGER.info("Requested full application shutdown fallback for deferred restore swap");
                return;
            }

            McBackupMod.LOGGER.warn("Automatic shutdown request failed after restore preparation; waiting for manual shutdown");
            helper.enableSaving();
            helper.notifyOps("\u00a7eRestore is still prepared, but McBackup could not close the server automatically.");
            helper.notifyOps("\u00a7eClose the world/server manually without making further changes if possible, and the swap will run during shutdown.");
        }

        /** Folder name of the world being restored (its saves/ directory entry), or null. */
        private String liveWorldFolderName() {
            try {
                JsonObject state = readRestoreState(server);
                Path live = state == null ? null : pathFromJson(state, "live_world_path");
                return live == null || live.getFileName() == null ? null : live.getFileName().toString();
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Could not read the restore state for the world folder name", e);
                return null;
            }
        }

        private Thread buildWorldRestoreShutdownHelperHook(ForgeBackupConfig cfg) {
            try {
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    return null;
                }

                long pid = currentProcessId();
                if (pid <= 0L || restoreSessionRoot == null) {
                    return null;
                }

                final List<String> command = new ArrayList<String>();
                command.addAll(enginePrefix);
                command.add("complete-restore-swap");
                command.add("--state-file");
                command.add(getRestoreStatePath(server).toAbsolutePath().toString());
                command.add("--wait-pid");
                command.add(String.valueOf(pid));

                final String pythonPath = helper.resolvePythonPath(cfg);
                final File helperLog = restoreSessionRoot.resolve("world-restore-helper.log").toFile();
                return new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            ProcessBuilder pb = new ProcessBuilder(command);
                            pb.redirectErrorStream(true);
                            if (pythonPath != null && !pythonPath.isEmpty()) {
                                pb.environment().put("PYTHONPATH", pythonPath);
                            }
                            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(helperLog));
                            pb.start();
                        } catch (Exception e) {
                            McBackupMod.LOGGER.error("Failed to start deferred world restore helper during shutdown", e);
                        }
                    }
                }, "McBackup-WorldRestoreShutdownHook");
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to prepare deferred world restore helper", e);
                return null;
            }
        }

        private boolean requestFullApplicationShutdown() {
            try {
                Class<?> handlerClass = Class.forName("cpw.mods.fml.common.FMLCommonHandler");
                Object handler = handlerClass.getMethod("instance").invoke(null);
                Method exitJava = handlerClass.getMethod("exitJava", int.class, boolean.class);
                exitJava.invoke(handler, Integer.valueOf(0), Boolean.FALSE);
                return true;
            } catch (Exception ignored) {
            }
            return false;
        }

        private long currentProcessId() {
            try {
                String runtimeName = ManagementFactory.getRuntimeMXBean().getName();
                int atIndex = runtimeName.indexOf('@');
                String pidText = atIndex >= 0 ? runtimeName.substring(0, atIndex) : runtimeName;
                return Long.parseLong(pidText);
            } catch (Exception ignored) {
                return -1L;
            }
        }

        private boolean invokeShutdownMethod(Object target, String... methodNames) {
            for (String methodName : methodNames) {
                try {
                    java.lang.reflect.Method method = target.getClass().getMethod(methodName);
                    method.setAccessible(true);
                    method.invoke(target);
                    return true;
                } catch (NoSuchMethodException ignored) {
                } catch (Exception ignored) {
                }

                try {
                    java.lang.reflect.Method method = target.getClass().getMethod(methodName, boolean.class);
                    method.setAccessible(true);
                    method.invoke(target, Boolean.FALSE);
                    return true;
                } catch (NoSuchMethodException ignored) {
                } catch (Exception ignored) {
                }
            }
            return false;
        }
    }

    private static final class WorldBackupTarget {
        private final Path worldRoot;
        private final String worldName;
        private final boolean currentWorld;

        private WorldBackupTarget(Path worldRoot, String worldName, boolean currentWorld) {
            this.worldRoot = worldRoot;
            this.worldName = worldName;
            this.currentWorld = currentWorld;
        }

        private WorldBackupTarget withCurrentWorld(boolean currentWorld) {
            return new WorldBackupTarget(worldRoot, worldName, currentWorld);
        }
    }

    private static final class StandaloneBackupResult {
        private final boolean success;
        private final String worldName;
        private final String reason;

        private StandaloneBackupResult(boolean success, String worldName, String reason) {
            this.success = success;
            this.worldName = worldName;
            this.reason = reason;
        }

        private static StandaloneBackupResult succeeded(String worldName) {
            return new StandaloneBackupResult(true, worldName, null);
        }

        private static StandaloneBackupResult failed(String worldName, String reason) {
            return new StandaloneBackupResult(false, worldName, reason);
        }
    }

    private static final class AllWorldBackupTask extends Thread {
        private final MinecraftServer server;
        private final String snapshotName;
        private final long startTimeMillis;
        private volatile boolean running = false;

        private AllWorldBackupTask(MinecraftServer server, String snapshotName) {
            super("McBackup-Forge-AllWorldBackupTask");
            this.server = server;
            this.snapshotName = snapshotName;
            this.startTimeMillis = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            BackupTask notifier = new BackupTask(server);
            int successCount = 0;
            List<String> failures = new ArrayList<String>();

            try {
                ForgeBackupConfig cfg = ForgeBackupConfig.load();
                List<WorldBackupTarget> targets = collectWorldBackupTargets(server);
                if (targets.isEmpty()) {
                    notifier.notifyOps("\u00a7cAll-world backup aborted: no valid worlds were found.");
                    return;
                }

                if (!runAllWorldEnvironmentBackup(notifier, cfg, snapshotName)) {
                    return;
                }

                notifier.notifyOps("\u00a7aStarting all-world backup for " + targets.size() + " world" + (targets.size() == 1 ? "" : "s") + ".");
                for (WorldBackupTarget target : targets) {
                    StandaloneBackupResult result;
                    if (target.currentWorld) {
                        BackupTask task = new BackupTask(server, snapshotName);
                        task.liveWorldDir = target.worldRoot.toFile();
                        task.backupWorldName = target.worldName;
                        task.disableSaving();
                        try {
                            if (!task.createTempCopy(cfg)) {
                                result = StandaloneBackupResult.failed(target.worldName, "failed to create temp world copy");
                            } else {
                                task.enableSaving();
                                Process proc = task.spawnPython(cfg, snapshotName, false, false);
                                if (proc == null) {
                                    result = StandaloneBackupResult.failed(target.worldName, "failed to start backup process");
                                } else {
                                    task.activeBackupProcess = proc;
                                    int exit = task.wait(proc, cfg);
                                    task.activeBackupProcess = null;
                                    result = exit == 0
                                        ? StandaloneBackupResult.succeeded(target.worldName)
                                        : StandaloneBackupResult.failed(target.worldName, readBackupFailureReason(task, cfg));
                                }
                            }
                        } finally {
                            task.enableSaving();
                        }
                    } else {
                        result = runStandaloneWorldBackup(new BackupTask(server), cfg, target, snapshotName, false, false);
                    }

                    if (result.success) {
                        successCount += 1;
                    } else {
                        failures.add(result.worldName + (result.reason != null ? " (" + result.reason + ")" : ""));
                    }
                }

                if (failures.isEmpty()) {
                    notifier.notifyOps("\u00a7aAll-world backup complete. Backed up " + successCount + " world" + (successCount == 1 ? "" : "s") + ".");
                } else {
                    notifier.notifyOps(
                        "\u00a7eAll-world backup finished with " + successCount + " success"
                            + (successCount == 1 ? "" : "es")
                            + " and " + failures.size() + " failure"
                            + (failures.size() == 1 ? "" : "s")
                            + ": " + String.join(", ", failures)
                    );
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.error("All-world Forge backup task failed", e);
                notifier.notifyOps("\u00a7cAll-world backup failed: " + e.getMessage());
            } finally {
                running = false;
                currentAllWorldTask = null;
            }
        }

        private boolean isRunning() {
            return running;
        }

        private boolean runAllWorldEnvironmentBackup(BackupTask notifier, ForgeBackupConfig cfg, String backupName) {
            try {
                Process backupProcess = notifier.spawnEnvironmentBackupProcess(cfg, backupName, false);
                if (backupProcess == null) {
                    notifier.notifyOps("\u00a7cAll-world backup aborted because the environment backup could not start.");
                    return false;
                }

                notifier.activeBackupProcess = backupProcess;
                int exitCode = notifier.wait(backupProcess, cfg);
                notifier.activeBackupProcess = null;
                if (exitCode == 0) {
                    return true;
                }

                String reason = readBackupFailureReason(notifier, cfg);
                if (exitCode == 2) {
                    notifier.notifyOps("\u00a7cAll-world backup aborted because the environment backup validation failed" + (reason != null ? ": " + reason : "."));
                } else {
                    notifier.notifyOps("\u00a7cAll-world backup aborted because the environment backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
                }
                return false;
            } catch (Exception e) {
                notifier.notifyOps("\u00a7cAll-world backup aborted because the environment backup failed: " + e.getMessage());
                return false;
            } finally {
                notifier.activeBackupProcess = null;
            }
        }

        private long getStartTimeMillis() {
            return startTimeMillis;
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }

        try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
            List<Path> paths = new ArrayList<Path>();
            stream.forEach(paths::add);
            Collections.sort(paths, new Comparator<Path>() {
                @Override
                public int compare(Path left, Path right) {
                    return right.compareTo(left);
                }
            });
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    static class BackupTask extends Thread {

        private final MinecraftServer server;
        private final long startTime;
        private final String defaultSnapshotName;
        private final boolean scheduledBackup;
        private volatile boolean savePaused = false;
        private volatile Process activeBackupProcess;
        private String tempCopyPath;
        private String backupWorldName;
        private File liveWorldDir;

        BackupTask(MinecraftServer server) {
            this(server, null);
        }

        BackupTask(MinecraftServer server, String defaultSnapshotName) {
            this(server, defaultSnapshotName, false);
        }

        BackupTask(MinecraftServer server, String defaultSnapshotName, boolean scheduledBackup) {
            super("McBackup-BackupThread");
            this.server  = server;
            this.startTime = System.currentTimeMillis();
            this.defaultSnapshotName = defaultSnapshotName;
            this.scheduledBackup = scheduledBackup;
            this.setDaemon(false);
        }

        @Override
        public void run() {
            ForgeBackupConfig cfg = ForgeBackupConfig.load();

            try {
                TempCopyQueueSummary tempCopyQueueSummary = advanceTempCopyQueue(this, cfg);
                announceTempCopyQueueSummary(tempCopyQueueSummary);
                announceStart();

                // ── Step 2: Create temp world copy while saves are paused
                if (!createTempCopy(cfg)) {
                    enableSaving();
                    notifyOps("\u00a7cBackup aborted: could not create temp world copy.");
                    recordScheduledBackupFailureIfNeeded();
                    return;
                }

                // ── Step 3: Re-enable level saving — world is live again
                enableSaving();

                // ── Step 4: Spawn Python backup process against the temp copy
                Process proc = spawnPython(cfg, defaultSnapshotName);
                if (proc == null) {
                    notifyOps("\u00a7cBackup failed: could not launch Python process.");
                    recordScheduledBackupFailureIfNeeded();
                    return;
                }
                activeBackupProcess = proc;

                // ── Step 5: Wait for completion, handle exit code
                int exit = wait(proc, cfg);
                handleResult(exit, cfg);

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Backup thread crashed", e);
                enableSaving();
                notifyOps("\u00a7cBackup error: " + e.getMessage());
                recordScheduledBackupFailureIfNeeded();
            } finally {
                activeBackupProcess = null;
            }
        }

        void abortForShutdown() {
            Process proc = activeBackupProcess;
            if (proc != null) {
                try {
                    proc.destroy();
                    if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                        proc.destroyForcibly();
                    }
                } catch (Exception e) {
                    proc.destroyForcibly();
                }
            }

            if (savePaused) {
                try {
                    enableSaving();
                } catch (Exception e) {
                    McBackupMod.LOGGER.warn("Failed to resume world saving during shutdown: {}", e.getMessage());
                }
            }
        }

        // ── Step 1 helpers ────────────────────────────────────────

        private void disableSaving() {
            try {
                if (server.getConfigurationManager() != null) {
                    server.getConfigurationManager().saveAllPlayerData();
                    McBackupMod.LOGGER.info("Player data flushed before save-off.");
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Failed to flush player data before save-off: {}", e.getMessage());
            }

            // 1.7.10 MCP exposes saveAllChunks publicly on WorldServer; server.saveAllWorlds is protected.
            // saveAllChunks only queues chunk writes for Minecraft's background file IO thread,
            // so also write the queue out (saveChunkData, what shutdown does) and wait for
            // the IO thread; otherwise the temp copy can miss recent changes.
            for (WorldServer world : server.worldServers) {
                if (world != null) {
                    try {
                        world.saveAllChunks(true, null);
                        world.saveChunkData();
                    } catch (Exception e) {
                        McBackupMod.LOGGER.warn("Failed to flush world before save-off: {}", e.getMessage());
                    }
                }
            }
            try {
                net.minecraft.world.storage.ThreadedFileIOBase.threadedIOInstance.waitForFinish();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            McBackupMod.LOGGER.info("World chunks written to disk before save-off.");

            for (WorldServer world : server.worldServers) {
                if (world != null) {
                    setWorldSavingDisabled(world, true);
                }
            }
            savePaused = true;
            McBackupMod.LOGGER.info("World saving paused (save-off).");
        }

        private void enableSaving() {
            for (WorldServer world : server.worldServers) {
                if (world != null) {
                    setWorldSavingDisabled(world, false);
                }
            }
            savePaused = false;
            McBackupMod.LOGGER.info("World saving resumed (save-on).");
        }

        private void setWorldSavingDisabled(WorldServer world, boolean disabled) {
            // MCP names differ by mapping set; support common 1.7.10 field names.
            String[] candidateFields = new String[] { "disableLevelSaving", "levelSaving", "field_73058_d" };
            boolean applied = false;

            for (String fieldName : candidateFields) {
                try {
                    Field f = findField(world.getClass(), fieldName);
                    f.setAccessible(true);

                    // If the field is levelSaving (positive semantics), invert the value.
                    boolean value = fieldName.equals("levelSaving") ? !disabled : disabled;
                    f.setBoolean(world, value);
                    applied = true;
                    break;
                } catch (NoSuchFieldException ignored) {
                    // Try next candidate field name.
                } catch (Exception e) {
                    McBackupMod.LOGGER.warn("Could not set world save flag via {}: {}", fieldName, e.getMessage());
                }
            }

            if (!applied && disabled) {
                McBackupMod.LOGGER.warn("Could not pause world saving; no known save-disable field found.");
            }
        }

        private Field findField(Class<?> type, String fieldName) throws NoSuchFieldException {
            Class<?> current = type;
            while (current != null) {
                try {
                    return current.getDeclaredField(fieldName);
                } catch (NoSuchFieldException ignored) {
                    current = current.getSuperclass();
                }
            }
            throw new NoSuchFieldException(fieldName);
        }

        // ── Step 2: temp copy ─────────────────────────────────────

        private boolean createTempCopy(ForgeBackupConfig cfg) {
            try {
                String ts = String.valueOf(Instant.now().getEpochSecond());
                File tempBaseDir = cfg.getTempCopyBaseDir();
                tempBaseDir.mkdirs();

                File worldDir = liveWorldDir != null && liveWorldDir.isDirectory()
                    ? liveWorldDir
                    : getWorldDirectory();
                liveWorldDir = worldDir;
                if (backupWorldName == null || backupWorldName.isEmpty()) {
                    backupWorldName = resolveWorldName(worldDir);
                }

                File tempSessionDir = new File(
                    tempBaseDir,
                    "mcbackup_" + ts + "_" + (System.nanoTime() % 10000)
                );
                File tempWorldDir = new File(tempSessionDir, backupWorldName);
                tempCopyPath = tempWorldDir.getAbsolutePath();
                tempSessionDir.mkdirs();
                tempWorldDir.mkdirs();

                McBackupMod.LOGGER.info("Copying {} → {}", worldDir, tempCopyPath);

                ProcessBuilder pb = buildCopyCommand(worldDir.getAbsolutePath(), tempCopyPath);
                pb.redirectErrorStream(true);
                Process p = pb.start();

                // Drain stdout/stderr so the cp process never blocks
                new Thread(() -> {
                    try (Scanner sc = new Scanner(p.getInputStream())) {
                        while (sc.hasNextLine()) sc.nextLine();
                    }
                }, "McBackup-CopyOutput").start();

                boolean done = p.waitFor(10, TimeUnit.MINUTES);
                if (!done || p.exitValue() != 0) {
                    McBackupMod.LOGGER.error("World copy failed (done={}, exit={})",
                        done, done ? p.exitValue() : "timeout");
                    return false;
                }

                McBackupMod.LOGGER.info("Temp world copy ready at: {}", tempCopyPath);
                return true;

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to create temp world copy", e);
                return false;
            }
        }

        /**
         * Returns the root world directory (contains level.dat + DIM-1/ DIM1/ etc.).
         * For dedicated servers this is e.g. ./world/
         */
        private File getWorldDirectory() {
            try {
                // Dimension 0 (overworld) save handler gives us the world root
                WorldServer overworld = server.worldServerForDimension(0);
                if (overworld != null) {
                    return overworld.getSaveHandler().getWorldDirectory();
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Could not auto-detect world directory; using config path");
            }
            // Fall back to the configured path, or sensible default
            String path = ForgeBackupConfig.load().worldPath;
            return new File(path != null ? path : "world");
        }

        private ProcessBuilder buildCopyCommand(String src, String dest) {
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                return new ProcessBuilder("xcopy", src, dest, "/I", "/E", "/Y");
            } else {
                // Copy the directory's contents: dest already exists, and "cp -rp src dest"
                // would nest src inside it (dest/world/...), which made snapshot paths
                // start with the world folder name on macOS/Linux but not on Windows.
                return new ProcessBuilder("cp", "-Rp", src + File.separator + ".", dest);
            }
        }

        // ── Step 4: spawn Python ──────────────────────────────────

        private Process spawnPython(ForgeBackupConfig cfg, String snapshotName) {
            return spawnPython(cfg, snapshotName, false, true, null);
        }

        private Process spawnEnvironmentBackupProcess(ForgeBackupConfig cfg, String snapshotName, boolean forceValidate) {
            String worldName = resolveWorldName(liveWorldDir != null ? liveWorldDir : getWorldDirectory());
            String notifyPath = new File(
                cfg.getNotifyDirectory(worldName),
                "mcbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();
            File gameRoot = getGameRootDirectory();
            String environmentName = resolveEnvironmentName(gameRoot);

            List<String> enginePrefix;
            try {
                enginePrefix = engineCommand(cfg);
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to prepare the backup engine", e);
                return null;
            }

            File worldStoreDir = new File(cfg.getBackupStoreDir(), worldName);
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir.toPath(), environmentName);

            List<String> cmd = new ArrayList<String>();
            cmd.addAll(enginePrefix);
            cmd.add("mod-backup-environment");
            cmd.add("--environment-path"); cmd.add(gameRoot.getAbsolutePath());
            cmd.add("--store-path"); cmd.add(environmentStoreDir.toAbsolutePath().toString());
            cmd.add("--environment-name"); cmd.add(environmentName);
            cmd.add("--environment-policy-file"); cmd.add(cfg.getEnvironmentPolicyFile().getAbsolutePath());
            cmd.add("--project-root"); cmd.add(cfg.getProjectRootDir().getAbsolutePath());
            cmd.add("--mod-loader"); cmd.add("forge");
            cmd.add("--mod-version"); cmd.add(McBackupMod.getModVersion());
            cmd.add("--mod-minecraft-version"); cmd.add(McBackupMod.getMinecraftVersion());
            if (snapshotName != null && !snapshotName.isEmpty()) {
                cmd.add("--name"); cmd.add(snapshotName);
            }
            cmd.add(forceValidate || cfg.validate ? "--validate" : "--no-validate");
            cmd.add("--diff-chain"); cmd.add(cfg.diffChain);
            cmd.add("--notify-failure-path"); cmd.add(notifyPath);
            if (cfg.verbose) {
                cmd.add("--verbose");
            }

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            String pythonPath = resolvePythonPath(cfg);
            if (pythonPath != null && !pythonPath.isEmpty()) {
                pb.environment().put("PYTHONPATH", pythonPath);
            }

            McBackupMod.LOGGER.info("Spawning environment backup process: {}", String.join(" ", cmd));
            try {
                return pb.start();
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to spawn the backup engine process", e);
                return null;
            }
        }

        private Process spawnPython(ForgeBackupConfig cfg, String snapshotName, boolean forceValidate) {
            return spawnPython(cfg, snapshotName, forceValidate, true, null);
        }

        private Process spawnPython(ForgeBackupConfig cfg, String snapshotName, boolean forceValidate, boolean includeEnvironment) {
            return spawnPython(cfg, snapshotName, forceValidate, includeEnvironment, null);
        }

        private Process spawnPython(ForgeBackupConfig cfg, String snapshotName, boolean forceValidate, boolean includeEnvironment, String progressPath) {
            String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(liveWorldDir != null ? liveWorldDir : getWorldDirectory());
            String notifyPath = new File(
                cfg.getNotifyDirectory(worldName),
                "mcbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();
            File gameRoot = getGameRootDirectory();
            String environmentName = resolveEnvironmentName(gameRoot);

            List<String> enginePrefix;
            try {
                enginePrefix = engineCommand(cfg);
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to prepare the backup engine", e);
                return null;
            }

            List<String> cmd = new ArrayList<>();
            cmd.addAll(enginePrefix);
            cmd.add("mod-backup");
            cmd.add("--world-path"); cmd.add((liveWorldDir != null ? liveWorldDir : getWorldDirectory()).getAbsolutePath());
            File storeDir = new File(cfg.getBackupStoreDir(), worldName);
            storeDir.mkdirs();
            cmd.add("--store-path"); cmd.add(storeDir.getAbsolutePath());
            cmd.add("--restore-path"); cmd.add(tempCopyPath);
            cmd.add("--world-name"); cmd.add(worldName);
            if (snapshotName != null && !snapshotName.isEmpty()) {
                cmd.add("--name"); cmd.add(snapshotName);
            }
            cmd.add("--policy-file"); cmd.add(cfg.getWorldPolicyFile().getAbsolutePath());
            cmd.add("--project-root"); cmd.add(cfg.getProjectRootDir().getAbsolutePath());
            cmd.add("--mod-loader"); cmd.add("forge");
            cmd.add("--mod-version"); cmd.add(McBackupMod.getModVersion());
            cmd.add("--mod-minecraft-version"); cmd.add(McBackupMod.getMinecraftVersion());
            if (includeEnvironment) {
                cmd.add("--environment-path"); cmd.add(gameRoot.getAbsolutePath());
                cmd.add("--environment-name"); cmd.add(environmentName);
                cmd.add("--environment-policy-file"); cmd.add(cfg.getEnvironmentPolicyFile().getAbsolutePath());
            }
            cmd.add(forceValidate || cfg.validate ? "--validate" : "--no-validate");
            cmd.add("--diff-chain"); cmd.add(cfg.diffChain);
            cmd.add("--notify-failure-path"); cmd.add(notifyPath);
            if (progressPath != null && !progressPath.isEmpty()) {
                cmd.add("--progress-file"); cmd.add(progressPath);
            }

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            String pythonPath = resolvePythonPath(cfg);
            if (pythonPath != null && !pythonPath.isEmpty()) {
                pb.environment().put("PYTHONPATH", pythonPath);
            }

            McBackupMod.LOGGER.info("Spawning: {}", String.join(" ", cmd));
            try {
                return pb.start();
            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to spawn the backup engine process", e);
                return null;
            }
        }

        private String resolveWorldName(File worldDir) {
            if (worldDir == null) {
                return "default";
            }
            return sanitizeName(worldDir.getName(), "default");
        }

        private String resolveEnvironmentName(File gameRoot) {
            if (gameRoot == null) {
                return "environment";
            }
            return sanitizeName(gameRoot.getName(), "environment");
        }

        private String sanitizeName(String raw, String fallback) {
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            String safe = raw.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            return safe.isEmpty() ? fallback : safe;
        }

        private File getGameRootDirectory() {
            File cwd = new File(System.getProperty("user.dir")).getAbsoluteFile();
            if (cwd.getName().equals("bin") && cwd.getParentFile() != null) {
                return cwd.getParentFile();
            }
            return cwd;
        }

        private File getRestoreSessionBaseDirectory(ForgeBackupConfig cfg) {
            File baseDir = new File(cfg.getTempCopyBaseDir(), "restore-sessions");
            if (!baseDir.exists()) {
                baseDir.mkdirs();
            }
            return baseDir;
        }

        /** The command prefix that runs the configured backup engine's CLI, or null. */
        private List<String> engineCommand(ForgeBackupConfig cfg) throws IOException, InterruptedException {
            if (!usesPythonEngine(cfg)) {
                return EmbeddedEngine.command(new File("config", "mcbackup").toPath(), cfg.backupThreads);
            }
            String python = resolvePythonExecutable(cfg);
            if (python == null || python.isEmpty()) {
                return null;
            }
            return Arrays.asList(python, "-m", "mcbackup");
        }

        private String resolvePythonExecutable(ForgeBackupConfig cfg) throws IOException, InterruptedException {
            if (!cfg.autoSetupVenv) {
                return cfg.pythonExecutable;
            }

            File projectRoot = ensureProjectRootAvailable(cfg);
            File venvDir = resolveVenvDir(cfg, projectRoot);
            File venvPython = resolveVenvPython(venvDir);
            if (!venvPython.exists()) {
                bootstrapVenv(cfg, projectRoot, venvDir, venvPython);
            }
            return venvPython.getAbsolutePath();
        }

        private String resolvePythonPath(ForgeBackupConfig cfg) {
            if (!usesPythonEngine(cfg)) {
                return null;
            }
            if (cfg.pythonPath != null && !cfg.pythonPath.isEmpty()) {
                return resolveAgainstGameDir(cfg.pythonPath).getAbsolutePath();
            }

            File projectRoot = cfg.getProjectRootDir();
            File srcDir = new File(projectRoot, "src");
            return srcDir.isDirectory() ? srcDir.getAbsolutePath() : null;
        }

        private File ensureProjectRootAvailable(ForgeBackupConfig cfg) throws IOException, InterruptedException {
            File projectRoot = cfg.getProjectRootDir();
            File srcDir = new File(projectRoot, "src");
            if (srcDir.isDirectory()) {
                return projectRoot;
            }

            if (!cfg.autoCloneRepo) {
                return projectRoot;
            }

            File parent = projectRoot.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }

            if (!runAndWait(Arrays.asList(
                cfg.gitExecutable,
                "clone",
                "--depth",
                "1",
                cfg.repositoryUrl,
                projectRoot.getAbsolutePath()
            ), "clone repository")) {
                throw new IOException("Failed to clone repository into " + projectRoot);
            }

            return projectRoot;
        }

        private File resolveVenvDir(ForgeBackupConfig cfg, File projectRoot) {
            if (cfg.venvPath != null && !cfg.venvPath.isEmpty()) {
                return resolveAgainstGameDir(cfg.venvPath);
            }
            return new File(projectRoot, ".venv");
        }

        private File resolveVenvPython(File venvDir) {
            String os = System.getProperty("os.name").toLowerCase();
            return os.contains("win")
                ? new File(new File(venvDir, "Scripts"), "python.exe")
                : new File(new File(venvDir, "bin"), "python");
        }

        private void bootstrapVenv(ForgeBackupConfig cfg, File projectRoot, File venvDir, File venvPython) throws IOException, InterruptedException {
            File parent = venvDir.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }

            if (!runAndWait(Arrays.asList(
                cfg.pythonExecutable,
                "-m",
                "venv",
                venvDir.getAbsolutePath()
            ), "create venv")) {
                throw new IOException("Failed to create virtual environment at " + venvDir);
            }

            if (!venvPython.exists()) {
                throw new IOException("Virtual environment python not found at " + venvPython);
            }

            runAndWait(Arrays.asList(
                venvPython.getAbsolutePath(),
                "-m",
                "pip",
                "install",
                "--upgrade",
                "pip"
            ), "upgrade pip");

            File requirements = new File(projectRoot, "requirements.txt");
            if (requirements.isFile() && !runAndWait(Arrays.asList(
                venvPython.getAbsolutePath(),
                "-m",
                "pip",
                "install",
                "-r",
                requirements.getAbsolutePath()
            ), "install requirements")) {
                throw new IOException("Failed to install Python requirements from " + requirements);
            }
        }

        private boolean runAndWait(List<String> command, String description) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process process = pb.start();

            new Thread(() -> {
                try (Scanner scanner = new Scanner(process.getInputStream())) {
                    while (scanner.hasNextLine()) {
                        McBackupMod.LOGGER.info("[venv:{}] {}", description, scanner.nextLine());
                    }
                }
            }, "McBackup-Forge-" + description.replace(' ', '-')).start();

            boolean finished = process.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        }

        private File resolveAgainstGameDir(String pathValue) {
            File file = new File(pathValue);
            return file.isAbsolute() ? file : new File(System.getProperty("user.dir"), pathValue);
        }

        // ── Step 5: wait ──────────────────────────────────────────

        private int wait(Process proc, ForgeBackupConfig cfg) throws InterruptedException {
            new Thread(() -> {
                try (Scanner sc = new Scanner(proc.getInputStream())) {
                    while (sc.hasNextLine()) {
                        String line = sc.nextLine();
                        if (cfg.verbose) McBackupMod.LOGGER.info("[backup] {}", line);
                    }
                }
            }, "McBackup-ProcOutput").start();

            return proc.waitFor();
        }

        // ── Result handling ───────────────────────────────────────

        private void handleResult(int exit, ForgeBackupConfig cfg) {
            long secs = (System.currentTimeMillis() - startTime) / 1000;

            switch (exit) {
                case 0:
                    long completedAt = System.currentTimeMillis();
                    long worldTick = resolveCurrentWorldTick(server);
                    lastSuccessfulBackupCompletedAtMs = completedAt;
                    lastSuccessfulBackupWorldTick = worldTick;
                    ForgeWorldSettings.update(server, worldSettings -> {
                        worldSettings.lastSuccessfulBackupCompletedAtMs = Long.valueOf(completedAt);
                        worldSettings.lastSuccessfulBackupWorldTick = Long.valueOf(worldTick);
                        if (scheduledBackup) {
                            worldSettings.scheduledBackupConsecutiveFailures = Integer.valueOf(0);
                        }
                    });
                    JsonObject successNotify = readNotificationFile(cfg);
                    notifyOps("\u00a7a" + buildSuccessMessage(successNotify, secs));
                    break;
                case 2:
                    // Exit code 2: validation failed — Python wrote notify JSON
                    String reason = null;
                    try {
                        JsonObject obj = readNotificationFile(cfg);
                        if (obj != null && obj.has("reason")) {
                            reason = obj.get("reason").getAsString();
                        }
                    } catch (Exception e) {
                        McBackupMod.LOGGER.warn("Could not read failure notification: {}", e.getMessage());
                    }
                    notifyOps("\u00a7cValidation FAILED" + (reason != null ? ": " + reason : ""));
                    recordScheduledBackupFailureIfNeeded();
                    break;
                default:
                    notifyOps("\u00a7cBackup failed (exit code " + exit + ").");
                    recordScheduledBackupFailureIfNeeded();
            }
        }

        private void recordScheduledBackupFailureIfNeeded() {
            if (!scheduledBackup) {
                return;
            }

            final int[] failureCount = new int[] {0};
            ForgeWorldSettings.update(server, worldSettings -> {
                int nextValue = 1;
                if (worldSettings.scheduledBackupConsecutiveFailures != null) {
                    nextValue = Math.max(0, worldSettings.scheduledBackupConsecutiveFailures.intValue()) + 1;
                }
                worldSettings.scheduledBackupConsecutiveFailures = Integer.valueOf(nextValue);
                failureCount[0] = nextValue;
            });

            if (failureCount[0] >= SCHEDULED_BACKUP_FAILURE_WARNING_THRESHOLD) {
                broadcastServerMessage(server, SCHEDULED_BACKUP_FAILURE_WARNING, ForgeWorldSettings.shouldNotifyOpsOnly(server));
                McBackupMod.LOGGER.warn("{}", SCHEDULED_BACKUP_FAILURE_WARNING);
            }
        }

        // ── Notifications ── ──────────────────────────────────────

        /**
         * Sends a chat message to all online operators.
         * Logs the message regardless.
         */
        private void notifyOps(String message) {
            String chatMsg = "\u00a7e[McBackup] " + message;
            McBackupMod.LOGGER.info(message);

            boolean opsOnly = ForgeWorldSettings.shouldNotifyOpsOnly(server);

            for (Object obj : server.getConfigurationManager().playerEntityList) {
                if (obj instanceof EntityPlayerMP) {
                    EntityPlayerMP player = (EntityPlayerMP) obj;
                    if (!opsOnly || player.canCommandSenderUseCommand(2, "mcbackup")) {
                        player.addChatMessage(McBackupMod.formatChatMessage(chatMsg));
                    }
                }
            }
        }

        private void announceStart() {
            String chatMsg = "\u00a7a[McBackup] Starting backup...";
            McBackupMod.LOGGER.info("Starting backup...");

            boolean opsOnly = ForgeWorldSettings.shouldNotifyOpsOnly(server);

            for (Object obj : server.getConfigurationManager().playerEntityList) {
                if (obj instanceof EntityPlayerMP) {
                    EntityPlayerMP player = (EntityPlayerMP) obj;
                    if (!opsOnly || player.canCommandSenderUseCommand(2, "mcbackup")) {
                        player.addChatMessage(McBackupMod.formatChatMessage(chatMsg));
                    }
                }
            }
        }

        private void announceTempCopyQueueSummary(TempCopyQueueSummary summary) {
            if (summary == null || !summary.hasChanges()) {
                return;
            }

            boolean opsOnly = ForgeWorldSettings.shouldNotifyOpsOnly(server);
            for (String message : summary.toMessages()) {
                String chatMsg = "\u00a7e[McBackup] " + message;
                McBackupMod.LOGGER.info(message);
                for (Object obj : server.getConfigurationManager().playerEntityList) {
                    if (obj instanceof EntityPlayerMP) {
                        EntityPlayerMP player = (EntityPlayerMP) obj;
                        if (!opsOnly || player.canCommandSenderUseCommand(2, "mcbackup")) {
                            player.addChatMessage(McBackupMod.formatChatMessage(chatMsg));
                        }
                    }
                }
            }
        }

        private JsonObject readNotificationFile(ForgeBackupConfig cfg) {
            String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(liveWorldDir != null ? liveWorldDir : getWorldDirectory());
            String notifyPath = new File(
                cfg.getNotifyDirectory(worldName), "mcbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();

            try (FileReader reader = new FileReader(notifyPath)) {
                try {
                    return (JsonObject) JsonParser.class.getMethod("parseReader", java.io.Reader.class)
                        .invoke(null, reader);
                } catch (Exception ignored) {
                    return new JsonParser().parse(reader).getAsJsonObject();
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Could not read notification file {}: {}", notifyPath, e.getMessage());
                return null;
            }
        }

        private String buildSuccessMessage(JsonObject notify, long durationSeconds) {
            if (notify == null) {
                return "Backup complete (" + durationSeconds + "s).";
            }

            String version = notify.has("latest_snapshot_version") ? notify.get("latest_snapshot_version").getAsString() : "unknown";
            String environmentVersion = notify.has("latest_environment_snapshot_version") && !notify.get("latest_environment_snapshot_version").isJsonNull()
                ? notify.get("latest_environment_snapshot_version").getAsString()
                : null;
            String sourceSize = formatBytes(jsonLong(notify, "source_size"));
            String addedSize = formatBytes(jsonLong(notify, "snapshot_added_size"));
            String totalStoreSize = formatBytes(jsonLong(notify, "store_total_size"));
            long environmentSourceSizeBytes = jsonLong(notify, "environment_source_size");
            StringBuilder message = new StringBuilder();
            message.append("Backup #").append(version).append(" complete (").append(durationSeconds).append("s). Source: ")
                .append(sourceSize).append(". Added: ").append(addedSize).append(". Store total: ").append(totalStoreSize).append('.');

            long environmentAddedSizeBytes = jsonLong(notify, "environment_snapshot_added_size");
            long environmentStoreTotalBytes = jsonLong(notify, "environment_store_total_size");
            if (environmentVersion != null || environmentAddedSizeBytes > 0L || environmentStoreTotalBytes > 0L) {
                message.append(" Environment #")
                    .append(environmentVersion != null ? environmentVersion : "unknown")
                    .append(". Source: ").append(formatBytes(environmentSourceSizeBytes))
                    .append(". Added: ").append(formatBytes(environmentAddedSizeBytes))
                    .append(". Store total: ").append(formatBytes(environmentStoreTotalBytes))
                    .append('.');
            }

            return message.toString();
        }

        private long jsonLong(JsonObject object, String key) {
            if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
                return 0L;
            }
            try {
                return object.get(key).getAsLong();
            } catch (Exception ignored) {
                return 0L;
            }
        }

        long getStartTimeMillis() {
            return startTime;
        }
    }
}
