package com.example.mcbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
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
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Handles the backup lifecycle:
 * 1. /save-off (pause chunk writes)
 * 2. Create temp world copy
 * 3. /save-on (resume chunk writes)
 * 4. Spawn Python backup process
 * 5. Wait for completion
 * 6. Notify players/ops
 */
public class BackupProcess {
    enum ScheduledBackupStartResult {
        STARTED,
        SKIPPED_ALREADY_RUNNING,
        BLOCKED
    }

    private static volatile AbstractBackupTask currentBackupTask = null;
    private static volatile AllWorldBackupTask currentAllWorldBackupTask = null;
    private static volatile EnvironmentBackupTask currentEnvironmentBackupTask = null;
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
    private static final String SCHEDULED_BACKUP_SKIP_MESSAGE = "§e[McBackup] Scheduled backup skipped because another backup is already running. It will try again at the next scheduled time.";
    private static final String SCHEDULED_BACKUP_FAILURE_WARNING = "The last three scheduled backups have failed. Stopping the game or server during a backup will cancel it.";
    private static final Map<MinecraftServer, Path> cachedResolvedWorldRoots = Collections.synchronizedMap(new WeakHashMap<MinecraftServer, Path>());
    private static final Map<MinecraftServer, String> cachedResolvedWorldRootSources = Collections.synchronizedMap(new WeakHashMap<MinecraftServer, String>());
    private static final Map<String, Boolean> pendingSingleplayerRestoreHelperLaunches = Collections.synchronizedMap(new HashMap<String, Boolean>());

    private static long currentProcessIdStatic() {
        try {
            String runtimeName = ManagementFactory.getRuntimeMXBean().getName();
            int atIndex = runtimeName.indexOf('@');
            String pidText = atIndex >= 0 ? runtimeName.substring(0, atIndex) : runtimeName;
            return Long.parseLong(pidText);
        } catch (Exception ignored) {
            return -1L;
        }
    }

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            AbstractBackupTask task = currentBackupTask;
            if (task != null) {
                task.abortForShutdown();
            }
        }, "McBackup-Shutdown"));
    }

    /**
     * Start a backup operation.
     * Runs asynchronously to avoid blocking the server.
     */
    public static void startBackup(MinecraftServer server) {
        startBackup(server, null);
    }

    public static synchronized void startBackup(MinecraftServer server, String snapshotName) {
        if (currentRestoreTask != null && currentRestoreTask.isRunning()) {
            return;
        }
        if (currentAllWorldBackupTask != null && currentAllWorldBackupTask.isRunning()) {
            return;
        }
        if (currentEnvironmentBackupTask != null && currentEnvironmentBackupTask.isRunning()) {
            return;
        }
        if (currentBackupTask != null && currentBackupTask.isRunning()) {
            // Backup already in progress
            return;
        }

        currentBackupTask = new AbstractBackupTask(server, snapshotName, false);
        currentBackupTask.start();
    }

    static synchronized ScheduledBackupStartResult startScheduledBackup(MinecraftServer server) {
        if (currentBackupTask != null && currentBackupTask.isRunning()) {
            broadcastScheduledBackupSkip(server);
            return ScheduledBackupStartResult.SKIPPED_ALREADY_RUNNING;
        }
        if (currentAllWorldBackupTask != null && currentAllWorldBackupTask.isRunning()) {
            broadcastScheduledBackupSkip(server);
            return ScheduledBackupStartResult.SKIPPED_ALREADY_RUNNING;
        }
        if (currentEnvironmentBackupTask != null && currentEnvironmentBackupTask.isRunning()) {
            broadcastScheduledBackupSkip(server);
            return ScheduledBackupStartResult.SKIPPED_ALREADY_RUNNING;
        }
        if (currentRestoreTask != null && currentRestoreTask.isRunning()) {
            return ScheduledBackupStartResult.BLOCKED;
        }

        currentBackupTask = new AbstractBackupTask(server, "Scheduled backup", true);
        currentBackupTask.start();
        return ScheduledBackupStartResult.STARTED;
    }

    private static void broadcastScheduledBackupSkip(MinecraftServer server) {
        queueBroadcastMessage(server, SCHEDULED_BACKUP_SKIP_MESSAGE);
        McBackupMod.LOGGER.warn("Scheduled backup skipped because another backup is already running.");
    }

    private static void queueBroadcastMessage(MinecraftServer server, String message) {
        if (server == null || message == null || message.isEmpty()) {
            return;
        }

        try {
            server.execute(() -> {
                try {
                    new AbstractBackupTask(server, null, false)
                        .broadcastMessage(message, McBackupWorldSettings.shouldNotifyOpsOnly(server));
                } catch (Exception e) {
                    McBackupMod.LOGGER.error("Failed to broadcast scheduler message", e);
                }
            });
        } catch (IllegalStateException e) {
            McBackupMod.LOGGER.warn("Server closed before it could broadcast scheduler message: {}", e.getMessage());
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to queue scheduler message broadcast", e);
        }
    }

    public static synchronized boolean startEnvironmentBackup(MinecraftServer server, String snapshotName) {
        if (isOperationRunning()) {
            return false;
        }

        currentEnvironmentBackupTask = new EnvironmentBackupTask(server, snapshotName);
        currentEnvironmentBackupTask.start();
        return true;
    }

    public static synchronized boolean startAllWorldBackups(MinecraftServer server, String snapshotName) {
        if (isOperationRunning()) {
            return false;
        }

        currentAllWorldBackupTask = new AllWorldBackupTask(server, snapshotName);
        currentAllWorldBackupTask.start()
        ;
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
        if (isOperationRunning()) {
            return false;
        }

        currentRestoreTask = new RestoreTask(server, snapshotVersion, environmentSnapshotVersion);
        currentRestoreTask.start();
        return true;
    }

    public static void announceBackupStart(MinecraftServer server) {
        AbstractBackupTask task = currentBackupTask;
        if (task == null || !task.isRunning()) {
            return;
        }
        task.announceStart();
    }

    /**
     * Check if a backup is currently running.
     */
    public static boolean isBackupRunning() {
        return (currentBackupTask != null && currentBackupTask.isRunning())
            || (currentAllWorldBackupTask != null && currentAllWorldBackupTask.isRunning())
            || (currentEnvironmentBackupTask != null && currentEnvironmentBackupTask.isRunning());
    }

    public static boolean isRestoreRunning() {
        return currentRestoreTask != null && currentRestoreTask.isRunning();
    }

    public static boolean isOperationRunning() {
        return isBackupRunning() || isRestoreRunning();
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

    public static void onServerStopped(MinecraftServer server) {
        try {
            if (maybeStartSingleplayerWorldRestoreHelper(server)) {
                return;
            }
            applyDeferredRestoreSwap(server);
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to apply deferred restore swap", e);
        }
    }

    public static String getRunningOperationLabel() {
        if (isRestoreRunning()) {
            return "restore";
        }
        if (isBackupRunning()) {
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
        AbstractBackupTask task = currentBackupTask;
        if (task != null && task.isRunning()) {
            long startedAt = task.getStartTimeMillis();
            if (startedAt > 0L) {
                return Math.max(0L, System.currentTimeMillis() - startedAt);
            }
        }

        AllWorldBackupTask allWorldTask = currentAllWorldBackupTask;
        if (allWorldTask != null && allWorldTask.isRunning()) {
            long startedAt = allWorldTask.getStartTimeMillis();
            if (startedAt > 0L) {
                return Math.max(0L, System.currentTimeMillis() - startedAt);
            }
        }

        EnvironmentBackupTask environmentTask = currentEnvironmentBackupTask;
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
            completedAt = McBackupConfig.load().lastSuccessfulBackupCompletedAtMs;
        }
        if (completedAt <= 0L) {
            return -1L;
        }
        return Math.max(0L, System.currentTimeMillis() - completedAt);
    }

    public static long getTimeSinceLastSuccessfulBackupTicks(MinecraftServer server) {
        long completedTick = McBackupWorldSettings.resolve(server).lastSuccessfulBackupWorldTick;
        if (completedTick < 0L) {
            return -1L;
        }

        long currentTick = FabricBackupScheduler.resolveCurrentWorldTick(server);
        if (currentTick < completedTick) {
            return -1L;
        }
        return Math.max(0L, currentTick - completedTick);
    }

    public static String getCurrentWorldKey(MinecraftServer server) {
        if (server == null) {
            return null;
        }

        try {
            AbstractBackupTask probe = new AbstractBackupTask(server);
            Path worldRoot = probe.resolveWorldRoot();
            if (!probe.isWorldRoot(worldRoot)) {
                return null;
            }
            return probe.resolveWorldName(worldRoot);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static List<String> getBackupSpaceWarnings(MinecraftServer server) {
        List<String> warnings = new ArrayList<String>();
        if (server == null) {
            return warnings;
        }

        try {
            AbstractBackupTask probe = new AbstractBackupTask(server);
            Path worldRoot = probe.resolveWorldRoot();
            if (!probe.isWorldRoot(worldRoot)) {
                return warnings;
            }

            String worldName = probe.resolveWorldName(worldRoot);
            Path storeDir = new File(McBackupConfig.getBackupStore(), worldName).toPath();
            Path gameRoot = probe.resolveGameRoot();
            Path environmentStoreDir = defaultEnvironmentStorePath(storeDir, probe.resolveEnvironmentName(gameRoot));
            Path tempBase = new File(McBackupConfig.getTempCopyBase()).toPath();
            boolean firstBackup = !Files.exists(storeDir.resolve("store.db"));
            McBackupConfig cfg = McBackupConfig.load();
            long worldSize = estimateIncludedSize(
                cfg,
                worldRoot,
                "world",
                storeDir,
                McBackupConfig.getWorldPolicyFile(),
                Collections.emptyList()
            );
            if (worldSize <= 0L) {
                return warnings;
            }

            long environmentSize = estimateIncludedSize(
                cfg,
                gameRoot,
                "environment",
                environmentStoreDir,
                McBackupConfig.getEnvironmentPolicyFile(),
                Arrays.asList(worldRoot, tempBase, McBackupConfig.load().getBackupStoreDir().toPath())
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
            McBackupConfig cfg = McBackupConfig.load();
            List<WorldBackupTarget> targets = collectWorldBackupTargets(server);
            if (targets.isEmpty()) {
                return warnings;
            }

            long totalWorldSize = 0L;
            long totalStoreRequired = 0L;
            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            Path tempBase = new File(McBackupConfig.getTempCopyBase()).toPath();

            for (WorldBackupTarget target : targets) {
                Path storeDir = new File(McBackupConfig.getBackupStore(), target.worldName).toPath();
                long worldSize = estimateIncludedSize(
                    cfg,
                    target.worldRoot,
                    "world",
                    storeDir,
                    McBackupConfig.getWorldPolicyFile(),
                    Collections.emptyList()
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
            AbstractBackupTask probe = new AbstractBackupTask(server);
            Path worldRoot = probe.resolveWorldRoot();
            Path gameRoot = probe.resolveGameRoot();
            if (!probe.isWorldRoot(worldRoot) || gameRoot == null) {
                return warnings;
            }

            McBackupConfig cfg = McBackupConfig.load();
            String worldName = probe.resolveWorldName(worldRoot);
            Path worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName).toPath();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, probe.resolveEnvironmentName(gameRoot));
            long environmentSize = estimateIncludedSize(
                cfg,
                gameRoot,
                "environment",
                environmentStoreDir,
                McBackupConfig.getEnvironmentPolicyFile(),
                Arrays.asList(worldRoot, new File(McBackupConfig.getTempCopyBase()).toPath(), McBackupConfig.load().getBackupStoreDir().toPath())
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

        AbstractBackupTask probe = new AbstractBackupTask(server);
        Path currentWorldRoot = probe.resolveWorldRoot();
        Path gameRoot = probe.resolveGameRoot();
        LinkedHashMap<String, WorldBackupTarget> byPath = new LinkedHashMap<String, WorldBackupTarget>();

        if (probe.isWorldRoot(currentWorldRoot)) {
            Path normalized = currentWorldRoot.toAbsolutePath().normalize();
            byPath.put(normalized.toString(), new WorldBackupTarget(normalized, probe.resolveWorldName(normalized), true));
        }

        Path savesDir = gameRoot.resolve("saves");
        if (Files.isDirectory(savesDir)) {
            try (java.util.stream.Stream<Path> stream = Files.list(savesDir)) {
                for (Path candidate : stream.toArray(Path[]::new)) {
                    if (!Files.isDirectory(candidate) || !Files.exists(candidate.resolve("level.dat"))) {
                        continue;
                    }

                    Path normalized = candidate.toAbsolutePath().normalize();
                    String key = normalized.toString();
                    if (!byPath.containsKey(key)) {
                        byPath.put(key, new WorldBackupTarget(normalized, probe.resolveWorldName(normalized), false));
                    }
                }
            } catch (IOException e) {
                McBackupMod.LOGGER.warn("Failed to enumerate saves under {}: {}", savesDir, e.getMessage());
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

    private static StandaloneBackupResult runStandaloneWorldBackup(
        AbstractBackupTask helper,
        WorldBackupTarget target,
        String snapshotName,
        boolean includeEnvironment,
        boolean forceValidate
    ) {
        Path previousLiveWorldRoot = helper.liveWorldRoot;
        String previousBackupWorldName = helper.backupWorldName;
        String previousTempCopyPath = helper.tempCopyPath;
        String previousTempCopySessionPath = helper.tempCopySessionPath;
        Process previousProcess = helper.activeBackupProcess;

        helper.liveWorldRoot = target.worldRoot;
        helper.backupWorldName = target.worldName;
        helper.tempCopyPath = null;
        helper.tempCopySessionPath = null;
        helper.startTime = System.currentTimeMillis();

        try {
            if (!prepareTempWorldCopy(helper, target.worldRoot, target.worldName)) {
                return StandaloneBackupResult.failed(target.worldName, "failed to create temp world copy", false);
            }

            Process backupProcess = helper.spawnBackupProcess(snapshotName, forceValidate, includeEnvironment);
            if (backupProcess == null) {
                return StandaloneBackupResult.failed(target.worldName, "failed to start backup process", false);
            }

            helper.activeBackupProcess = backupProcess;
            int exitCode = helper.waitForBackupProcess(backupProcess);
            helper.activeBackupProcess = null;
            if (exitCode == 0) {
                return StandaloneBackupResult.succeeded(target.worldName);
            }

            String reason = readBackupFailureReason(helper);
            return StandaloneBackupResult.failed(
                target.worldName,
                reason != null ? reason : "exit code " + exitCode,
                exitCode == 2
            );
        } finally {
            helper.liveWorldRoot = previousLiveWorldRoot;
            helper.backupWorldName = previousBackupWorldName;
            helper.tempCopyPath = previousTempCopyPath;
            helper.tempCopySessionPath = previousTempCopySessionPath;
            helper.activeBackupProcess = previousProcess;
        }
    }

    private static boolean prepareTempWorldCopy(AbstractBackupTask helper, Path worldRoot, String worldName) {
        try {
            String timestamp = String.valueOf(Instant.now().getEpochSecond());
            File tempSessionDir = new File(
                McBackupConfig.getTempCopyBase(),
                "mcbackup_" + timestamp + "_" + System.nanoTime() % 10000
            );
            helper.tempCopySessionPath = tempSessionDir.getAbsolutePath();

            File tempCopyDir = new File(tempSessionDir, worldName);
            helper.tempCopyPath = tempCopyDir.getAbsolutePath();
            tempSessionDir.mkdirs();
            tempCopyDir.mkdirs();

            ProcessBuilder pb = new ProcessBuilder();
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                pb.command(
                    "xcopy",
                    worldRoot.toAbsolutePath().toString() + "\\*",
                    helper.tempCopyPath,
                    "/I",
                    "/E",
                    "/Y"
                );
            } else {
                pb.command("cp", "-a", worldRoot.toAbsolutePath().toString() + "/.", helper.tempCopyPath);
            }

            pb.redirectErrorStream(true);
            Process copyProcess = pb.start();
            new Thread(() -> {
                try (Scanner scanner = new Scanner(copyProcess.getInputStream())) {
                    while (scanner.hasNextLine()) {
                        scanner.nextLine();
                    }
                }
            }, "McBackup-AllWorldCopyOutput").start();

            boolean finished = copyProcess.waitFor(10, TimeUnit.MINUTES);
            return finished && copyProcess.exitValue() == 0;
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to create temp copy for {}", worldRoot, e);
            return false;
        }
    }

    private static String readBackupFailureReason(AbstractBackupTask helper) {
        try {
            JsonObject notify = helper.readNotificationFile();
            if (notify != null && notify.has("reason") && !notify.get("reason").isJsonNull()) {
                return notify.get("reason").getAsString();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String buildEnvironmentBackupSuccessMessage(JsonObject notify, long durationSeconds) {
        if (notify == null) {
            return String.format("Environment backup successful (%d seconds)", durationSeconds);
        }

        String version = notify.has("latest_environment_snapshot_version")
            ? notify.get("latest_environment_snapshot_version").getAsString()
            : "unknown";
        long sourceSize = 0L;
        if (notify.has("environment_source_size")) {
            sourceSize = notify.get("environment_source_size").getAsLong();
        }
        long addedSize = 0L;
        if (notify.has("environment_snapshot_added_size")) {
            addedSize = notify.get("environment_snapshot_added_size").getAsLong();
        }
        long storeTotalSize = 0L;
        if (notify.has("environment_store_total_size")) {
            storeTotalSize = notify.get("environment_store_total_size").getAsLong();
        }
        return "Environment backup #" + version + " complete (" + durationSeconds + " seconds)."
            + " Source: " + formatBytes(sourceSize)
            + ". Added: " + formatBytes(addedSize)
            + ". Store total: " + formatBytes(storeTotalSize) + ".";
    }

    public static String getEnvironmentIssue() {
        McBackupConfig cfg = McBackupConfig.load();
        if (!cfg.autoSetupVenv) {
            if (cfg.pythonPath != null && !cfg.pythonPath.isEmpty()) {
                Path pythonPath = Paths.get(cfg.pythonPath);
                Path resolved = pythonPath.isAbsolute()
                    ? pythonPath.normalize()
                    : Paths.get(System.getProperty("user.dir")).resolve(pythonPath).normalize();
                if (!Files.exists(resolved)) {
                    return "Configured pythonPath does not exist: " + resolved;
                }
                return null;
            }

            Path projectRoot = resolveProjectRootForConfig(cfg);
            if (Files.isDirectory(projectRoot.resolve("src"))) {
                return null;
            }

            return "McBackup Python prerequisites are not configured. Set pythonPath/projectRoot, or enable autoSetupVenv/autoCloneRepo and run /mcbackup setup.";
        }

        Path projectRoot = resolveProjectRootForConfig(cfg);
        if (!Files.isDirectory(projectRoot.resolve("src")) && !cfg.autoCloneRepo) {
            return "Missing project repository at " + projectRoot
                + ". Set projectRoot correctly or enable autoCloneRepo.";
        }

        Path venvPython = resolveVenvPythonForConfig(cfg, projectRoot);
        if (!Files.exists(venvPython)) {
            return "Python virtual environment is not initialized (expected " + venvPython + ")";
        }

        return null;
    }

    public static void setupEnvironment() throws IOException, InterruptedException {
        McBackupConfig cfg = McBackupConfig.load();
        AbstractBackupTask task = new AbstractBackupTask(null);
        task.resolvePythonExecutable(cfg);
    }

    public static List<SnapshotListEntry> listSnapshots(MinecraftServer server, boolean environment) throws IOException, InterruptedException {
        if (server == null) {
            throw new IOException("Failed to resolve server instance");
        }

        McBackupConfig cfg = McBackupConfig.load();
        AbstractBackupTask probe = new AbstractBackupTask(server);
        Path worldRoot = probe.resolveWorldRoot();
        if (!probe.isWorldRoot(worldRoot)) {
            throw new IOException("Failed to resolve live world root");
        }

        String worldName = probe.resolveWorldName(worldRoot);
        Path storeDir = new File(McBackupConfig.getBackupStore(), worldName).toPath();
        if (environment) {
            Path gameRoot = probe.resolveGameRoot();
            storeDir = defaultEnvironmentStorePath(storeDir, probe.resolveEnvironmentName(gameRoot));
        }

        String pythonExecutable = probe.resolvePythonExecutable(cfg);
        if (pythonExecutable == null || pythonExecutable.isEmpty()) {
            throw new IOException("No usable Python executable found");
        }

        List<String> command = new ArrayList<String>();
        command.add(pythonExecutable);
        command.add("-m");
        command.add("mcbackup");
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

        McBackupConfig cfg = McBackupConfig.load();
        AbstractBackupTask task = new AbstractBackupTask(server);
        Path worldRoot = task.resolveWorldRoot();
        if (!task.isWorldRoot(worldRoot)) {
            throw new IOException("Failed to resolve live world root");
        }

        String worldName = task.resolveWorldName(worldRoot);
        File storeDir = new File(McBackupConfig.getBackupStore(), worldName);
        storeDir.mkdirs();

        String pythonExecutable = task.resolvePythonExecutable(cfg);
        if (pythonExecutable == null || pythonExecutable.isEmpty()) {
            throw new IOException("No usable Python executable found");
        }

        List<String> command = new ArrayList<String>();
        command.add(pythonExecutable);
        command.add("-m");
        command.add("mcbackup");
        command.add("--store");
        command.add(storeDir.getAbsolutePath());
        command.add("prune");
        command.add("orphaned");
        command.add(includeAll ? "all" : "tempcopies");
        command.add("--temp-base");
        command.add(new File(McBackupConfig.getTempCopyBase()).getAbsolutePath());

        return runMaintenanceCommand(command, task.resolvePythonPath(cfg), 5L, "prune orphaned artifacts");
    }

    private static TempCopyQueueSummary advanceTempCopyQueue(AbstractBackupTask task, McBackupConfig cfg) throws IOException, InterruptedException {
        if (!cfg.autoPruneTempCopies) {
            return TempCopyQueueSummary.empty();
        }

        String pythonExecutable = task.resolvePythonExecutable(cfg);
        if (pythonExecutable == null || pythonExecutable.isEmpty()) {
            throw new IOException("No usable Python executable found");
        }

        List<String> command = new ArrayList<String>();
        command.add(pythonExecutable);
        command.add("-m");
        command.add("mcbackup");
        command.add("advance-tempcopy-queue");
        command.add("--temp-base");
        command.add(new File(McBackupConfig.getTempCopyBase()).getAbsolutePath());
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

    private static void applyDeferredRestoreSwap(MinecraftServer server) throws IOException {
        JsonObject state = readRestoreState(server);
        if (state == null) {
            return;
        }

        String status = jsonString(state, "status");
        if ("prepared_external_swap".equals(status) || "prepared_environment_swap".equals(status)) {
            return;
        }
        if (!"prepared".equals(status)) {
            return;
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
        } catch (IOException e) {
            markDeferredRestoreSwapFailed(server, state, e.getMessage());
            throw e;
        }
    }

    private static String singleplayerRestoreHelperLaunchKey(Path stateFile) {
        return stateFile.toAbsolutePath().normalize().toString();
    }

    private static boolean isSingleplayerRestoreHelperLaunchPending(Path stateFile) {
        String launchKey = singleplayerRestoreHelperLaunchKey(stateFile);
        synchronized (pendingSingleplayerRestoreHelperLaunches) {
            return pendingSingleplayerRestoreHelperLaunches.containsKey(launchKey);
        }
    }

    private static void markSingleplayerRestoreHelperLaunchPending(Path stateFile) {
        String launchKey = singleplayerRestoreHelperLaunchKey(stateFile);
        synchronized (pendingSingleplayerRestoreHelperLaunches) {
            pendingSingleplayerRestoreHelperLaunches.put(launchKey, Boolean.TRUE);
        }
    }

    private static void clearSingleplayerRestoreHelperLaunchPending(Path stateFile) {
        String launchKey = singleplayerRestoreHelperLaunchKey(stateFile);
        synchronized (pendingSingleplayerRestoreHelperLaunches) {
            pendingSingleplayerRestoreHelperLaunches.remove(launchKey);
        }
    }

    private static boolean maybeStartSingleplayerWorldRestoreHelper(MinecraftServer server) throws IOException {
        if (!McBackupWorldSettings.isSingleplayerServer(server)) {
            return false;
        }

        JsonObject state = readRestoreState(server);
        if (state == null || !"prepared".equals(jsonString(state, "status"))) {
            return false;
        }
        if (pathFromJson(state, "restored_environment_path") != null) {
            return false;
        }

        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
        if (restoreSessionRoot == null) {
            return false;
        }

        Path stateFile = getRestoreStatePath(server).toAbsolutePath().normalize();
        if (isSingleplayerRestoreHelperLaunchPending(stateFile)) {
            McBackupMod.LOGGER.info("Singleplayer world restore helper launch already queued for {}", stateFile);
            return true;
        }
        return startDetachedWorldRestoreHelper(server, restoreSessionRoot, false);
    }

    private static boolean startDetachedWorldRestoreHelper(MinecraftServer server, Path restoreSessionRoot, boolean waitForProcessExit) {
        try {
            McBackupConfig cfg = McBackupConfig.load();
            AbstractBackupTask helper = new AbstractBackupTask(server);
            String pythonExecutable = helper.resolvePythonExecutable(cfg);
            if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                return false;
            }

            File helperLog = restoreSessionRoot.resolve("world-restore-helper.log").toFile();
            return startDetachedWorldRestoreHelper(
                pythonExecutable,
                helper.resolvePythonPath(cfg),
                getRestoreStatePath(server).toAbsolutePath().normalize(),
                helperLog,
                waitForProcessExit
            );
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to start deferred world restore helper", e);
            return false;
        }
    }

    private static boolean startDetachedWorldRestoreHelper(
        String pythonExecutable,
        String pythonPath,
        Path stateFile,
        File helperLog,
        boolean waitForProcessExit
    ) {
        try {
            List<String> command = new ArrayList<String>();
            command.add(pythonExecutable);
            command.add("-m");
            command.add("mcbackup");
            command.add("complete-restore-swap");
            command.add("--state-file");
            command.add(stateFile.toAbsolutePath().toString());

            if (waitForProcessExit) {
                long pid = currentProcessIdStatic();
                if (pid <= 0L) {
                    return false;
                }
                command.add("--wait-pid");
                command.add(String.valueOf(pid));
            }

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            if (pythonPath != null && !pythonPath.isEmpty()) {
                pb.environment().put("PYTHONPATH", pythonPath);
            }

            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(helperLog));
            pb.start();
            McBackupMod.LOGGER.info("Spawned deferred world restore helper: {}", String.join(" ", command));
            return true;
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to start deferred world restore helper", e);
            return false;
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
        enqueueStartupNotification("McBackup could not finish the previous restore swap: " + (reason != null ? reason : "unknown error."));

        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        Path restoredWorldRoot = pathFromJson(state, "restored_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");

        if (restoredEnvironmentRoot != null && Files.exists(restoredEnvironmentRoot)) {
            enqueueStartupNotification("Prepared restored files remain at: " + restoredEnvironmentRoot.toAbsolutePath());
            enqueueStartupNotification("You can manually finish the restore by swapping the current game files with that restored copy after Minecraft is closed.");
        } else if (restoredWorldRoot != null && Files.exists(restoredWorldRoot)) {
            enqueueStartupNotification("Prepared restored world remains at: " + restoredWorldRoot.toAbsolutePath());
            enqueueStartupNotification("You can manually finish the restore by swapping the current save with that restored copy after Minecraft is closed.");
        }

        if (rollbackWorldRoot != null && Files.exists(rollbackWorldRoot)) {
            enqueueStartupNotification("The previous live world copy was preserved at: " + rollbackWorldRoot.toAbsolutePath());
        }

        enqueueStartupNotification("The failed restore session has been queued for deletion at the start of a future backup. Copy it somewhere safe first if you want to keep it.");
    }

    private static void queueFailedDeferredRestore(MinecraftServer server, JsonObject state) throws IOException {
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        queueRestoreArtifactsForDeletion(server, liveWorldRoot, restoreSessionRoot, restoredEnvironmentRoot, "Deferred restore swap failed");
    }

    private static void cleanupRestoreSessionDirectories(MinecraftServer server) throws IOException {
        AbstractBackupTask helper = new AbstractBackupTask(server);
        cleanupRestoreDirectories(helper.resolveRestoreSessionBase());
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
        McBackupConfig cfg = McBackupConfig.load();
        AbstractBackupTask helper = new AbstractBackupTask(server);
        String pythonExecutable = helper.resolvePythonExecutable(cfg);
        if (pythonExecutable == null || pythonExecutable.isEmpty()) {
            throw new IOException("No usable Python executable found for ignored-path preservation");
        }

        List<String> command = new ArrayList<String>();
        command.add(pythonExecutable);
        command.add("-m");
        command.add("mcbackup");
        command.add("restore-preserve-ignored");
        command.add("--source-path");
        command.add(sourceRoot.toAbsolutePath().toString());
        command.add("--dest-path");
        command.add(destRoot.toAbsolutePath().toString());
        command.add("--snapshot-kind");
        command.add("world");
        command.add("--backup-policy-file");
        command.add(McBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
        command.add("--restore-policy-file");
        command.add(McBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());

        List<String> outputLines = runMaintenanceCommand(
            command,
            helper.resolvePythonPath(cfg),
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

            AbstractBackupTask helper = new AbstractBackupTask(server);
            List<Object> onlinePlayers = helper.getOnlinePlayers();
            boolean opsOnly = McBackupWorldSettings.shouldNotifyOpsOnly(server);
            boolean hasEligiblePlayers = false;
            for (Object player : onlinePlayers) {
                if (!opsOnly || helper.isOperatorPlayer(player)) {
                    hasEligiblePlayers = true;
                    break;
                }
            }
            if (!hasEligiblePlayers) {
                return;
            }

            messages = new ArrayList<String>(pendingStartupNotifications);
            pendingStartupNotifications.clear();
        }

        AbstractBackupTask helper = new AbstractBackupTask(server);
        for (String message : messages) {
            helper.notifyOps(message);
        }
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

        McBackupConfig cfg = McBackupConfig.load();
        AbstractBackupTask helper = new AbstractBackupTask(server);
        String worldName = helper.resolveWorldName(liveWorldRoot);
        Path worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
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
            if (existingPath != null && restorePath.equals(Paths.get(existingPath).toAbsolutePath().normalize().toString())) {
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
        AbstractBackupTask helper = new AbstractBackupTask(server);
        Path gameRoot = helper.resolveGameRoot();
        Path parent = gameRoot.getParent();
        if (parent == null) {
            parent = gameRoot;
        }
        return parent.resolve(RESTORE_STATE_FILE_PREFIX + helper.resolveEnvironmentName(gameRoot) + ".json");
    }

    private static Path pathFromJson(JsonObject state, String key) {
        String value = jsonString(state, key);
        return value == null || value.isEmpty() ? null : Paths.get(value).normalize();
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
        McBackupConfig cfg,
        Path sourceRoot,
        String snapshotKind,
        Path storePath,
        Path policyFile,
        List<Path> excludePaths
    ) throws IOException, InterruptedException {
        AbstractBackupTask task = new AbstractBackupTask(null);
        String pythonExecutable = task.resolvePythonExecutable(cfg);
        if (pythonExecutable == null || pythonExecutable.isEmpty()) {
            throw new IOException("No usable Python executable found for size estimation");
        }

        List<String> command = new ArrayList<String>();
        command.add(pythonExecutable);
        command.add("-m");
        command.add("mcbackup");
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

    private static Path resolveProjectRootForConfig(McBackupConfig cfg) {
        if (cfg.projectRoot != null && !cfg.projectRoot.isEmpty()) {
            Path configured = Paths.get(cfg.projectRoot);
            if (configured.isAbsolute()) {
                return configured;
            }
            return Paths.get(System.getProperty("user.dir")).resolve(configured).normalize();
        }

        if (cfg.pythonPath != null && !cfg.pythonPath.isEmpty()) {
            Path pythonPath = Paths.get(cfg.pythonPath);
            Path normalized = pythonPath.isAbsolute()
                ? pythonPath.normalize()
                : Paths.get(System.getProperty("user.dir")).resolve(pythonPath).normalize();
            if (normalized.getFileName() != null && normalized.getFileName().toString().equals("src")) {
                Path parent = normalized.getParent();
                if (parent != null) {
                    return parent;
                }
            }
        }

        return Paths.get(System.getProperty("user.dir")).resolve("Minecraft-Compression");
    }

    private static Path resolveVenvPythonForConfig(McBackupConfig cfg, Path projectRoot) {
        Path venvDir;
        if (cfg.venvPath != null && !cfg.venvPath.isEmpty()) {
            Path configured = Paths.get(cfg.venvPath);
            venvDir = configured.isAbsolute()
                ? configured
                : Paths.get(System.getProperty("user.dir")).resolve(configured).normalize();
        } else {
            venvDir = projectRoot.resolve(".venv");
        }

        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("win")) {
            return venvDir.resolve("Scripts").resolve("python.exe");
        }
        return venvDir.resolve("bin").resolve("python");
    }

    /**
     * Background task for running the backup.
     */
    static class RestoreTask extends Thread {
        private final MinecraftServer server;
        private final Integer snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final AbstractBackupTask helper;
        private volatile boolean running = false;
        private long startTime;
        private Path restoreSessionRoot;
        private Path restoredWorldRoot;
        private Path restoredEnvironmentRoot;
        private Path progressFilePath;

        RestoreTask(MinecraftServer server, Integer snapshotVersion, Integer environmentSnapshotVersion) {
            super("McBackup-RestoreTask");
            this.server = server;
            this.snapshotVersion = snapshotVersion;
            this.environmentSnapshotVersion = environmentSnapshotVersion;
            this.helper = new AbstractBackupTask(server);
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            startTime = System.currentTimeMillis();
            helper.startTime = startTime;

            try {
                McBackupConfig cfg = McBackupConfig.load();
                helper.announceTempCopyQueueSummary(advanceTempCopyQueue(helper, cfg));

                Path liveWorldRoot = helper.liveWorldRoot != null ? helper.liveWorldRoot : helper.resolveWorldRoot();
                if (!helper.isWorldRoot(liveWorldRoot)) {
                    helper.notifyOps("Restore aborted: could not resolve live world root.");
                    return;
                }
                progressFilePath = resolveProgressFilePath(liveWorldRoot);
                Files.deleteIfExists(progressFilePath);
                Path liveEnvironmentRoot = helper.resolveGameRoot();
                seedRestoreProgressTotals(liveWorldRoot, liveEnvironmentRoot);

                if (environmentSnapshotVersion != null && cfg.backupAllWorldsBeforeEnvironmentRestore) {
                    List<WorldBackupTarget> additionalTargets = collectAdditionalWorldBackupTargets(server, liveWorldRoot);
                    for (WorldBackupTarget target : additionalTargets) {
                        StandaloneBackupResult result = runTrackedStandaloneWorldBackup(target);
                        if (!result.success) {
                            helper.notifyOps(
                                "Restore aborted because the pre-restore backup for world "
                                    + target.worldName
                                    + " failed"
                                    + (result.reason != null ? ": " + result.reason : ".")
                            );
                            return;
                        }
                    }
                }

                CompletableFuture<Void> saveOff = new CompletableFuture<Void>();
                server.execute(() -> {
                    try {
                        helper.pauseWorldSaving();
                        helper.savePaused = true;
                        McBackupMod.LOGGER.info("World saving paused (save-off) for restore");
                    } catch (Exception e) {
                        McBackupMod.LOGGER.error("Error during restore save-off", e);
                    } finally {
                        saveOff.complete(null);
                    }
                });
                saveOff.get(30, TimeUnit.SECONDS);

                if (!helper.createTempWorldCopy()) {
                    helper.enableWorldSaving();
                    helper.notifyOps("Restore aborted: failed to create pre-restore world copy.");
                    return;
                }

                Process preRestoreBackup = helper.spawnBackupProcess(
                    buildCurrentWorldPreRestoreBackupName(),
                    true,
                    true,
                    progressFilePath.toAbsolutePath().toString()
                );
                if (preRestoreBackup == null) {
                    helper.enableWorldSaving();
                    helper.notifyOps("Restore aborted: failed to start pre-restore backup.");
                    return;
                }

                helper.activeBackupProcess = preRestoreBackup;
                int backupExitCode = waitForRestoreProcess(preRestoreBackup, progressFilePath);
                helper.activeBackupProcess = null;
                if (backupExitCode != 0) {
                    helper.enableWorldSaving();
                    notifyPreRestoreBackupFailure(backupExitCode);
                    return;
                }

                helper.recordSuccessfulBackup();
                if (snapshotVersion != null) {
                    announceRestorePhase("Pre-restore backup complete. Restoring snapshot #" + snapshotVersion + " now...");
                } else {
                    announceRestorePhase("Pre-restore backup complete. Restoring environment snapshot #" + environmentSnapshotVersion + " now...");
                }

                boolean restoreEnvironment = environmentSnapshotVersion != null;
                Path worldRelativePath = null;
                if (restoreEnvironment) {
                    try {
                        worldRelativePath = liveEnvironmentRoot.relativize(liveWorldRoot);
                    } catch (Exception e) {
                        helper.enableWorldSaving();
                        helper.notifyOps("Restore aborted: world root is not inside the current environment root.");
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
                    restoreSessionRoot = helper.resolveRestoreSessionBase().resolve("mcbackup_restore_" + startTime);
                    restoredWorldRoot = restoreSessionRoot.resolve(liveWorldRoot.getFileName().toString());
                }
                Files.createDirectories(restoreSessionRoot);

                if (restoreEnvironment) {
                    if (!runEnvironmentRestoreProcess(liveWorldRoot, liveEnvironmentRoot, restoredEnvironmentRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    if (snapshotVersion != null && !runRestoreProcess(liveWorldRoot, restoredWorldRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    if (snapshotVersion != null) {
                        restoredWorldRoot = normalizePreparedWorldRoot(restoredWorldRoot, liveWorldRoot);
                    }
                    if (snapshotVersion != null && !verifyPreparedRestoreOutput(restoredWorldRoot, false)) {
                        helper.enableWorldSaving();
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
                    if (!startExternalEnvironmentRestoreHelper()) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                } else {
                    if (!runRestoreProcess(liveWorldRoot, restoredWorldRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    restoredWorldRoot = normalizePreparedWorldRoot(restoredWorldRoot, liveWorldRoot);
                    if (!verifyPreparedRestoreOutput(restoredWorldRoot, false)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    Path rollbackWorldRoot = restoreSessionRoot.resolve("rollback").resolve(liveWorldRoot.getFileName().toString() + "__mcbackup_old_" + startTime);
                    recordPreparedRestoreState(liveWorldRoot, restoredWorldRoot, rollbackWorldRoot);
                }
                notifyRestorePrepared();
                requestServerShutdown();
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Restore task failed with exception", e);
                helper.enableWorldSaving();
                helper.notifyOps("Restore failed: " + e.getMessage());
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

        private void notifyPreRestoreBackupFailure(int exitCode) {
            String reason = null;
            try {
                JsonObject notify = helper.readNotificationFile();
                if (notify != null && notify.has("reason") && !notify.get("reason").isJsonNull()) {
                    reason = notify.get("reason").getAsString();
                }
            } catch (Exception ignored) {
            }

            if (exitCode == 2) {
                helper.notifyOps(
                    "Restore aborted because the pre-restore backup validation failed"
                        + (reason != null ? ": " + reason : ".")
                );
                return;
            }

            helper.notifyOps(
                "Restore aborted because the pre-restore backup failed"
                    + (reason != null ? ": " + reason : " (exit code " + exitCode + ").")
            );
        }

        private StandaloneBackupResult runTrackedStandaloneWorldBackup(WorldBackupTarget target) {
            AbstractBackupTask trackedHelper = new AbstractBackupTask(server);
            Path previousLiveWorldRoot = trackedHelper.liveWorldRoot;
            String previousBackupWorldName = trackedHelper.backupWorldName;
            String previousTempCopyPath = trackedHelper.tempCopyPath;
            String previousTempCopySessionPath = trackedHelper.tempCopySessionPath;
            Process previousProcess = trackedHelper.activeBackupProcess;

            trackedHelper.liveWorldRoot = target.worldRoot;
            trackedHelper.backupWorldName = target.worldName;
            trackedHelper.tempCopyPath = null;
            trackedHelper.tempCopySessionPath = null;
            trackedHelper.startTime = System.currentTimeMillis();

            try {
                if (!prepareTempWorldCopy(trackedHelper, target.worldRoot, target.worldName)) {
                    return StandaloneBackupResult.failed(target.worldName, "failed to create temp world copy", false);
                }

                Process backupProcess = trackedHelper.spawnBackupProcess(
                    buildAdditionalWorldPreRestoreBackupName(),
                    true,
                    false,
                    progressFilePath.toAbsolutePath().toString()
                );
                if (backupProcess == null) {
                    return StandaloneBackupResult.failed(target.worldName, "failed to start backup process", false);
                }

                trackedHelper.activeBackupProcess = backupProcess;
                int exitCode = waitForRestoreProcess(backupProcess, progressFilePath);
                trackedHelper.activeBackupProcess = null;
                if (exitCode == 0) {
                    return StandaloneBackupResult.succeeded(target.worldName);
                }

                String reason = readBackupFailureReason(trackedHelper);
                return StandaloneBackupResult.failed(
                    target.worldName,
                    reason != null ? reason : "exit code " + exitCode,
                    exitCode == 2
                );
            } finally {
                trackedHelper.liveWorldRoot = previousLiveWorldRoot;
                trackedHelper.backupWorldName = previousBackupWorldName;
                trackedHelper.tempCopyPath = previousTempCopyPath;
                trackedHelper.tempCopySessionPath = previousTempCopySessionPath;
                trackedHelper.activeBackupProcess = previousProcess;
            }
        }

        private void announceRestorePhase(String message) {
            helper.runServerTaskSafely(() -> {
                helper.broadcastMessage("§e[McBackup] " + message, McBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast restore phase update");
        }

        private boolean runRestoreProcess(Path liveWorldRoot, Path outputPath) {
            try {
                McBackupConfig cfg = McBackupConfig.load();
                String pythonExecutable = helper.resolvePythonExecutable(cfg);
                if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                    helper.notifyOps("Restore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot);
                Path storeDir = new File(McBackupConfig.getBackupStore(), worldName).toPath();

                List<String> command = new ArrayList<String>();
                command.add(pythonExecutable);
                command.add("-m");
                command.add("mcbackup");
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
                Process restoreProcess = pb.start();
                int exitCode = waitForRestoreProcess(restoreProcess, progressFilePath);
                if (exitCode != 0) {
                    helper.notifyOps("Restore failed while rebuilding snapshot #" + snapshotVersion + " (exit code " + exitCode + ").");
                    return false;
                }

                return true;
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to run restore process", e);
                helper.notifyOps("Restore failed: " + e.getMessage());
                return false;
            }
        }

        private boolean runEnvironmentRestoreProcess(Path liveWorldRoot, Path liveEnvironmentRoot, Path outputPath) {
            try {
                McBackupConfig cfg = McBackupConfig.load();
                String pythonExecutable = helper.resolvePythonExecutable(cfg);
                if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                    helper.notifyOps("Restore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot);
                Path worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName).toPath();
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot));

                List<String> command = new ArrayList<String>();
                command.add(pythonExecutable);
                command.add("-m");
                command.add("mcbackup");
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
                Process restoreProcess = pb.start();
                int exitCode = waitForRestoreProcess(restoreProcess, progressFilePath);
                if (exitCode != 0) {
                    helper.notifyOps("Environment restore failed while rebuilding snapshot #" + environmentSnapshotVersion + " (exit code " + exitCode + ").");
                    return false;
                }

                if (!verifyPreparedRestoreOutput(outputPath, true)) {
                    return false;
                }

                return true;
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to run environment restore process", e);
                helper.notifyOps("Environment restore failed: " + e.getMessage());
                return false;
            }
        }

        private int waitForRestoreProcess(Process process, Path progressPath) {
            try {
                new Thread(() -> {
                    try (Scanner scanner = new Scanner(process.getInputStream())) {
                        while (scanner.hasNextLine()) {
                            String line = scanner.nextLine();
                            if (McBackupConfig.isVerbose()) {
                                McBackupMod.LOGGER.info("[backup] {}", line);
                            }
                        }
                    }
                }, "McBackup-RestoreOutputReader").start();

                long nextAnnouncementAt = System.currentTimeMillis() + RESTORE_PROGRESS_ANNOUNCE_INTERVAL_MS;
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
            announceRestorePhase(String.format("Restore progress: %.2f%% complete.", progressPercent.doubleValue()));
        }

        private void seedRestoreProgressTotals(Path liveWorldRoot, Path liveEnvironmentRoot) throws IOException, InterruptedException {
            McBackupConfig cfg = McBackupConfig.load();
            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName).toPath();

            int restoreRegionTotal = 0;
            int restoreNonRegionTotal = 0;
            if (environmentSnapshotVersion != null) {
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot));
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

        private int[] querySnapshotCounts(McBackupConfig cfg, Path storeDir, int version) throws IOException, InterruptedException {
            String pythonExecutable = helper.resolvePythonExecutable(cfg);
            if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                throw new IOException("No usable Python executable found.");
            }

            List<String> command = new ArrayList<String>();
            command.add(pythonExecutable);
            command.add("-m");
            command.add("mcbackup");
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

        private Path resolveProgressFilePath(Path liveWorldRoot) {
            String worldName = helper.resolveWorldName(liveWorldRoot);
            return new File(
                McBackupConfig.load().getNotifyDirectory(worldName),
                RESTORE_PROGRESS_FILE_PREFIX + startTime + ".json"
            ).toPath();
        }

        private boolean verifyPreparedRestoreOutput(Path outputPath, boolean environmentRestore) {
            try {
                if (outputPath == null || !Files.isDirectory(outputPath)) {
                    helper.notifyOps(environmentRestore
                        ? "Environment restore failed: the restored files were not created."
                        : "Restore failed: the restored world files were not created.");
                    return false;
                }

                try (java.util.stream.Stream<Path> children = Files.list(outputPath)) {
                    if (!children.findAny().isPresent()) {
                        helper.notifyOps(environmentRestore
                            ? "Environment restore failed: the restored files directory is empty."
                            : "Restore failed: the restored world directory is empty.");
                        return false;
                    }
                }

                return true;
            } catch (IOException e) {
                helper.notifyOps((environmentRestore
                    ? "Environment restore failed while verifying restored files: "
                    : "Restore failed while verifying restored files: ") + e.getMessage());
                return false;
            }
        }

        private Path normalizePreparedWorldRoot(Path preparedRoot, Path liveWorldRoot) throws IOException {
            if (preparedRoot == null || !Files.isDirectory(preparedRoot) || helper.isWorldRoot(preparedRoot)) {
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
                || !helper.isWorldRoot(nestedRoot)) {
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

        private void cleanupRestoreArtifacts() {
            if (restoreSessionRoot == null) {
                return;
            }
            try {
                Path liveWorldRoot = helper.liveWorldRoot != null ? helper.liveWorldRoot : helper.resolveWorldRoot();
                if (!queueRestoreArtifactsForDeletion(server, liveWorldRoot, restoreSessionRoot, restoredEnvironmentRoot, "Restore preparation failed")) {
                    return;
                }
                Path preservedPath = restoredEnvironmentRoot != null ? restoredEnvironmentRoot : restoredWorldRoot;
                if (preservedPath != null && Files.exists(preservedPath)) {
                    helper.notifyOps((restoredEnvironmentRoot != null
                        ? "Incomplete restored files were preserved at: "
                        : "Incomplete restored world files were preserved at: ") + preservedPath.toAbsolutePath());
                } else {
                    helper.notifyOps("Incomplete restore artifacts were preserved at: " + restoreSessionRoot.toAbsolutePath());
                }
                helper.notifyOps("They have been queued for deletion at the start of the next backup. Copy them somewhere safe first if you want to inspect them.");
                helper.notifyOps("Do not swap this incomplete restore into place manually.");
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Failed to queue restore temp directory {} for later cleanup: {}", restoreSessionRoot, e.getMessage());
            }
        }

        private void notifyRestorePrepared() {
            final StringBuilder message = new StringBuilder();
            if (snapshotVersion != null) {
                message.append("Restore of world snapshot #").append(snapshotVersion).append(" is ready.");
            } else {
                message.append("Restore of environment snapshot #").append(environmentSnapshotVersion).append(" is ready.");
            }
            if (environmentSnapshotVersion != null && snapshotVersion != null) {
                message.append(" Environment snapshot #").append(environmentSnapshotVersion).append(" is also prepared.");
            }
            message.append("\nA pre-restore backup has completed and the restored files have been prepared.");
            if (environmentSnapshotVersion != null) {
                message.append("\nMcBackup must wait for the current game process to exit before swapping the restored environment into place safely.");
                message.append("\nIf this is singleplayer, Minecraft should close completely; if it does not, close it manually and the restore will finish after exit.");
            } else {
                message.append("\nThe world/server will now close automatically so McBackup can swap the restored world into place safely.");
            }
            message.append("\nAfter the world/server starts again, McBackup will remove the preserved old on-disk copy if startup succeeds.");

            helper.runServerTaskSafely(() -> {
                helper.broadcastMultilineMessage("§a[McBackup] ✓ ", message.toString(), McBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast restore preparation completion");
        }

        private void recordPreparedRestoreState(Path liveWorldRoot, Path restoredRoot, Path rollbackWorldRoot) throws IOException {
            JsonObject state = new JsonObject();
            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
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
            state.addProperty("world_backup_policy_file", McBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
            state.addProperty("world_restore_policy_file", McBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());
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
            excludePaths.add(worldRelativePath.toString().replace(File.separatorChar, '/'));

            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot)).toAbsolutePath().normalize();
            state.addProperty("store_path", worldStoreDir.toString());
            state.addProperty("environment_store_path", environmentStoreDir.toString());
            Path tempBaseDir = new File(McBackupConfig.getTempCopyBase()).toPath().toAbsolutePath().normalize();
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
                        values.add(value);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private boolean startExternalEnvironmentRestoreHelper() {
            try {
                McBackupConfig cfg = McBackupConfig.load();
                String pythonExecutable = helper.resolvePythonExecutable(cfg);
                if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                    helper.notifyOps("Restore failed: no usable Python executable found for deferred environment swap.");
                    return false;
                }

                long pid = currentProcessId();
                if (pid <= 0L) {
                    helper.notifyOps("Restore failed: could not determine the current process ID for deferred environment swap.");
                    return false;
                }

                List<String> command = new ArrayList<String>();
                command.add(pythonExecutable);
                command.add("-m");
                command.add("mcbackup");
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
                helper.notifyOps("Restore failed: could not start the deferred environment restore helper.");
                return false;
            }
        }

        private void requestServerShutdown() {
            helper.runServerTaskSafely(() -> {
                if (environmentSnapshotVersion != null) {
                    if (McBackupWorldSettings.isSingleplayerServer(server) && invokeClientShutdown()) {
                        McBackupMod.LOGGER.info("Requested full client shutdown for deferred environment restore");
                        return;
                    }
                    if (invokeShutdownMethod(server, "shutdown", "stop", "stopServer", "method_3748", "method_3782")) {
                        McBackupMod.LOGGER.info("Requested process shutdown for deferred environment restore");
                        if (McBackupWorldSettings.isSingleplayerServer(server)) {
                            helper.notifyOps("Environment restore is waiting for the Minecraft process to exit. If the client stays open, close it manually.");
                        }
                        return;
                    }
                    McBackupMod.LOGGER.error("Could not find a compatible shutdown method for deferred environment restore");
                    helper.notifyOps("Restore failed: could not request shutdown for the environment restore.");
                    helper.enableWorldSaving();
                    return;
                }
                if (McBackupWorldSettings.isSingleplayerServer(server) && restoreSessionRoot != null) {
                    Thread shutdownHelperHook = buildWorldRestoreShutdownHelperHook();
                    Path stateFile = getRestoreStatePath(server).toAbsolutePath().normalize();
                    if (shutdownHelperHook != null) {
                        Runtime runtime = Runtime.getRuntime();
                        boolean hookRegistered = false;
                        boolean shutdownRequested = false;
                        try {
                            runtime.addShutdownHook(shutdownHelperHook);
                            hookRegistered = true;
                            markSingleplayerRestoreHelperLaunchPending(stateFile);
                            if (invokeClientShutdown()) {
                                shutdownRequested = true;
                                McBackupMod.LOGGER.info("Requested full client shutdown for deferred restore swap");
                                return;
                            }
                        } catch (IllegalStateException ignored) {
                        } finally {
                            if (hookRegistered && !shutdownRequested) {
                                try {
                                    runtime.removeShutdownHook(shutdownHelperHook);
                                } catch (IllegalStateException ignored) {
                                }
                                clearSingleplayerRestoreHelperLaunchPending(stateFile);
                            }
                        }
                    }
                }
                if (invokeShutdownMethod(server, "shutdown", "stop", "stopServer", "method_3748", "method_3782")) {
                    McBackupMod.LOGGER.info("Requested server shutdown for deferred restore swap");
                    return;
                }
                if (McBackupWorldSettings.isSingleplayerServer(server)) {
                    Thread shutdownHelperHook = buildWorldRestoreShutdownHelperHook();
                    if (shutdownHelperHook != null) {
                        Runtime runtime = Runtime.getRuntime();
                        boolean hookRegistered = false;
                        boolean shutdownRequested = false;
                        try {
                            runtime.addShutdownHook(shutdownHelperHook);
                            hookRegistered = true;
                            if (invokeClientShutdown()) {
                                shutdownRequested = true;
                                McBackupMod.LOGGER.info("Requested full client shutdown fallback for deferred restore swap");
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
                }
                McBackupMod.LOGGER.warn("Could not find a compatible server shutdown method for deferred restore; waiting for manual shutdown");
                helper.notifyOps("Restore is still prepared, but McBackup could not close the server automatically.");
                helper.notifyOps("Close the world/server manually without making further changes if possible, and the swap will run during shutdown.");
                helper.enableWorldSaving();
            }, "request restore shutdown");
        }

        private Thread buildWorldRestoreShutdownHelperHook() {
            try {
                if (restoreSessionRoot == null) {
                    return null;
                }
                return new Thread(new Runnable() {
                    @Override
                    public void run() {
                        startDetachedWorldRestoreHelper(server, restoreSessionRoot, true);
                    }
                }, "McBackup-WorldRestoreShutdownHook");
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to prepare deferred world restore helper", e);
                return null;
            }
        }

        private boolean invokeClientShutdown() {
            try {
                Class<?> clientClass = Class.forName("net.minecraft.client.MinecraftClient");
                Method getInstance = clientClass.getMethod("getInstance");
                Object client = getInstance.invoke(null);
                if (client == null) {
                    return false;
                }
                for (String methodName : new String[] {"scheduleStop", "stop", "close"}) {
                    try {
                        Method method = client.getClass().getMethod(methodName);
                        method.setAccessible(true);
                        method.invoke(client);
                        return true;
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            } catch (Exception ignored) {
            }

            try {
                System.exit(0);
                return true;
            } catch (SecurityException ignored) {
            }
            return false;
        }

        private long currentProcessId() {
            return currentProcessIdStatic();
        }

        private boolean invokeShutdownMethod(Object target, String... methodNames) {
            for (String methodName : methodNames) {
                for (Method method : target.getClass().getMethods()) {
                    if (!methodName.equals(method.getName())) {
                        continue;
                    }
                    try {
                        method.setAccessible(true);
                        Class<?>[] params = method.getParameterTypes();
                        if (params.length == 0) {
                            method.invoke(target);
                            return true;
                        }
                        if (params.length == 1 && params[0] == boolean.class) {
                            method.invoke(target, Boolean.FALSE);
                            return true;
                        }
                    } catch (Exception ignored) {
                    }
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

        private static StandaloneBackupResult failed(String worldName, String reason, boolean validationFailure) {
            return new StandaloneBackupResult(false, worldName, reason);
        }
    }

    private static final class AllWorldBackupTask extends Thread {
        private final MinecraftServer server;
        private final String snapshotName;
        private final long startTimeMillis;
        private volatile boolean running = false;

        private AllWorldBackupTask(MinecraftServer server, String snapshotName) {
            super("McBackup-AllWorldBackupTask");
            this.server = server;
            this.snapshotName = snapshotName;
            this.startTimeMillis = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            AbstractBackupTask helper = new AbstractBackupTask(server);
            int successCount = 0;
            List<String> failures = new ArrayList<String>();

            try {
                List<WorldBackupTarget> targets = collectWorldBackupTargets(server);
                if (targets.isEmpty()) {
                    helper.notifyOps("§cAll-world backup aborted: no valid worlds were found.");
                    return;
                }

                if (!runAllWorldEnvironmentBackup(helper, snapshotName)) {
                    return;
                }

                helper.notifyOps(
                    "§aStarting all-world backup for " + targets.size() + " world" + (targets.size() == 1 ? "" : "s") + "."
                );

                for (WorldBackupTarget target : targets) {
                    StandaloneBackupResult result;
                    if (target.currentWorld) {
                        helper.startTime = System.currentTimeMillis();
                        helper.liveWorldRoot = target.worldRoot;
                        helper.backupWorldName = target.worldName;
                        CompletableFuture<Void> saveOff = new CompletableFuture<Void>();
                        server.execute(() -> {
                            try {
                                helper.pauseWorldSaving();
                                helper.savePaused = true;
                            } catch (Exception e) {
                                McBackupMod.LOGGER.error("Error during all-world backup save-off", e);
                            } finally {
                                saveOff.complete(null);
                            }
                        });
                        try {
                            saveOff.get(30, TimeUnit.SECONDS);
                            if (!helper.createTempWorldCopy()) {
                                result = StandaloneBackupResult.failed(target.worldName, "failed to create temp world copy", false);
                            } else {
                                helper.enableWorldSaving();
                                Process backupProcess = helper.spawnBackupProcess(snapshotName, false, false);
                                if (backupProcess == null) {
                                    result = StandaloneBackupResult.failed(target.worldName, "failed to start backup process", false);
                                } else {
                                    helper.activeBackupProcess = backupProcess;
                                    int exitCode = helper.waitForBackupProcess(backupProcess);
                                    helper.activeBackupProcess = null;
                                    if (exitCode == 0) {
                                        result = StandaloneBackupResult.succeeded(target.worldName);
                                    } else {
                                        String reason = readBackupFailureReason(helper);
                                        result = StandaloneBackupResult.failed(
                                            target.worldName,
                                            reason != null ? reason : "exit code " + exitCode,
                                            exitCode == 2
                                        );
                                    }
                                }
                            }
                        } finally {
                            helper.enableWorldSaving();
                        }
                    } else {
                        result = runStandaloneWorldBackup(helper, target, snapshotName, false, false);
                    }

                    if (result.success) {
                        successCount += 1;
                    } else {
                        failures.add(result.worldName + (result.reason != null ? " (" + result.reason + ")" : ""));
                    }
                }

                if (failures.isEmpty()) {
                    helper.notifyOps(
                        "§aAll-world backup complete. Backed up " + successCount + " world" + (successCount == 1 ? "" : "s") + "."
                    );
                } else {
                    helper.notifyOps(
                        "§eAll-world backup finished with " + successCount + " success"
                            + (successCount == 1 ? "" : "es")
                            + " and " + failures.size() + " failure"
                            + (failures.size() == 1 ? "" : "s")
                            + ": " + String.join(", ", failures)
                    );
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.error("All-world backup task failed", e);
                helper.notifyOps("§cAll-world backup failed: " + e.getMessage());
            } finally {
                running = false;
                currentAllWorldBackupTask = null;
            }
        }

        private boolean isRunning() {
            return running;
        }

        private boolean runAllWorldEnvironmentBackup(AbstractBackupTask helper, String backupName) {
            try {
                Process backupProcess = helper.spawnEnvironmentBackupProcess(backupName, false);
                if (backupProcess == null) {
                    helper.notifyOps("§cAll-world backup aborted because the environment backup could not start.");
                    return false;
                }

                helper.activeBackupProcess = backupProcess;
                int exitCode = helper.waitForBackupProcess(backupProcess);
                helper.activeBackupProcess = null;
                if (exitCode == 0) {
                    return true;
                }

                String reason = readBackupFailureReason(helper);
                if (exitCode == 2) {
                    helper.notifyOps("§cAll-world backup aborted because the environment backup validation failed" + (reason != null ? ": " + reason : "."));
                } else {
                    helper.notifyOps("§cAll-world backup aborted because the environment backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
                }
                return false;
            } catch (Exception e) {
                helper.notifyOps("§cAll-world backup aborted because the environment backup failed: " + e.getMessage());
                return false;
            } finally {
                helper.activeBackupProcess = null;
            }
        }

        private long getStartTimeMillis() {
            return startTimeMillis;
        }
    }

    private static final class EnvironmentBackupTask extends Thread {
        private final MinecraftServer server;
        private final String snapshotName;
        private final long startTimeMillis;
        private volatile boolean running = false;

        private EnvironmentBackupTask(MinecraftServer server, String snapshotName) {
            super("McBackup-EnvironmentBackupTask");
            this.server = server;
            this.snapshotName = snapshotName;
            this.startTimeMillis = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            AbstractBackupTask helper = new AbstractBackupTask(server);
            try {
                helper.startTime = System.currentTimeMillis();
                helper.notifyOps("§aStarting environment backup...");
                Process backupProcess = helper.spawnEnvironmentBackupProcess(snapshotName, false);
                if (backupProcess == null) {
                    helper.notifyOps("§cEnvironment backup failed: could not start backup process.");
                    return;
                }

                helper.activeBackupProcess = backupProcess;
                int exitCode = helper.waitForBackupProcess(backupProcess);
                helper.activeBackupProcess = null;
                if (exitCode == 0) {
                    JsonObject notify = helper.readNotificationFile();
                    helper.notifyOps("§a" + buildEnvironmentBackupSuccessMessage(notify, (System.currentTimeMillis() - startTimeMillis) / 1000L));
                    return;
                }

                String reason = readBackupFailureReason(helper);
                if (exitCode == 2) {
                    helper.notifyOps("§cEnvironment backup validation failed" + (reason != null ? ": " + reason : "."));
                } else {
                    helper.notifyOps("§cEnvironment backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Environment backup task failed", e);
                helper.notifyOps("§cEnvironment backup failed: " + e.getMessage());
            } finally {
                running = false;
                currentEnvironmentBackupTask = null;
            }
        }

        private boolean isRunning() {
            return running;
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

    static class AbstractBackupTask extends Thread {
        private final MinecraftServer server;
        private final String defaultSnapshotName;
        private final boolean scheduledBackup;
        private volatile boolean running = false;
        private volatile boolean completed = false;
        private volatile boolean savePaused = false;
        private volatile Process activeBackupProcess = null;
        private String tempCopyPath = null;
        private String tempCopySessionPath = null;
        private String backupWorldName;
        private Path liveWorldRoot = null;
        private long startTime;

        public AbstractBackupTask(MinecraftServer server) {
            this(server, null);
        }

        public AbstractBackupTask(MinecraftServer server, String defaultSnapshotName) {
            this(server, defaultSnapshotName, false);
        }

        public AbstractBackupTask(MinecraftServer server, String defaultSnapshotName, boolean scheduledBackup) {
            super("McBackup-BackupTask");
            this.server = server;
            this.defaultSnapshotName = defaultSnapshotName;
            this.scheduledBackup = scheduledBackup;
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            startTime = System.currentTimeMillis();

            try {
                McBackupConfig cfg = McBackupConfig.load();
                TempCopyQueueSummary tempCopyQueueSummary = advanceTempCopyQueue(this, cfg);
                announceTempCopyQueueSummary(tempCopyQueueSummary);
                announceStart();

                // Step 1: Save-off on main thread (flush and pause writes)
                // Must run on server thread to avoid ConcurrentModificationExceptions
                CompletableFuture<Void> saveOff = new CompletableFuture<>();
                server.execute(() -> {
                    try {
                        pauseWorldSaving();
                        savePaused = true;
                        McBackupMod.LOGGER.info("World saving paused (save-off)");
                    } catch (Exception e) {
                        McBackupMod.LOGGER.error("Error during save-off", e);
                    } finally {
                        saveOff.complete(null);
                    }
                });
                // Wait for save-off to complete before proceeding
                saveOff.get(30, TimeUnit.SECONDS);

                // Step 2: Create temp world copy while saves are paused
                if (!createTempWorldCopy()) {
                    // Re-enable saving before aborting
                    enableWorldSaving();
                    notifyFailure("Failed to create temp world copy");
                    return;
                }

                // Step 3: Save-on (resume writes) - world is live again
                enableWorldSaving();

                // Step 4: Spawn Python backup process on the temp copy
                Process backupProcess = spawnBackupProcess(defaultSnapshotName);
                if (backupProcess == null) {
                    notifyFailure("Failed to spawn backup process");
                    return;
                }
                activeBackupProcess = backupProcess;

                // Step 5: Wait for completion
                int exitCode = waitForBackupProcess(backupProcess);

                // Step 6: Handle result
                handleBackupResult(exitCode);

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Backup task failed with exception", e);
                // Ensure saving is re-enabled on error
                enableWorldSaving();
                notifyFailure("Backup error: " + e.getMessage());
            } finally {
                activeBackupProcess = null;
                running = false;
                completed = true;
            }
        }

        public void abortForShutdown() {
            Process process = activeBackupProcess;
            if (process != null) {
                try {
                    process.destroy();
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (Exception e) {
                    process.destroyForcibly();
                }
            }

            if (savePaused) {
                try {
                    enableWorldSaving();
                } catch (Exception e) {
                    McBackupMod.LOGGER.warn("Failed to resume world saving during shutdown: {}", e.getMessage());
                }
            }
        }

        private void enableWorldSaving() {
            CompletableFuture<Void> saveOn = new CompletableFuture<>();
            server.execute(() -> {
                try {
                    for (Object world : getWorlds()) {
                        setBooleanFieldIfPresent(world, "savingDisabled", false);
                    }
                    savePaused = false;
                    McBackupMod.LOGGER.info("World saving resumed (save-on)");
                } catch (Exception e) {
                    McBackupMod.LOGGER.error("Error during save-on", e);
                } finally {
                    saveOn.complete(null);
                }
            });
            try {
                saveOn.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Timeout waiting for save-on to complete", e);
            }
        }

        private boolean createTempWorldCopy() {
            try {
                String timestamp = String.valueOf(Instant.now().getEpochSecond());
                Path worldRoot = resolveWorldRoot();
                liveWorldRoot = worldRoot;
                backupWorldName = resolveWorldName(worldRoot);

                waitForSaveFlushToSettle();
                logWorldFlushDiagnostics("before-temp-copy", worldRoot);

                File tempSessionDir = new File(
                    McBackupConfig.getTempCopyBase(),
                    "mcbackup_" + timestamp + "_" + System.nanoTime() % 10000
                );
                tempCopySessionPath = tempSessionDir.getAbsolutePath();

                File tempCopyDir = new File(tempSessionDir, backupWorldName);
                tempCopyPath = tempCopyDir.getAbsolutePath();
                tempSessionDir.mkdirs();
                tempCopyDir.mkdirs();

                McBackupMod.LOGGER.info("Preparing temp world copy from {} to {}", worldRoot.toAbsolutePath(), tempCopyPath);

                // Copy world using system command (cp on Unix, xcopy on Windows)
                ProcessBuilder pb = new ProcessBuilder();
                String os = System.getProperty("os.name").toLowerCase();

                if (os.contains("win")) {
                    pb.command(
                        "xcopy",
                        worldRoot.toAbsolutePath().toString() + "\\*",
                        tempCopyPath,
                        "/I",
                        "/E",
                        "/Y"
                    );
                } else {
                    // Unix: copy directory contents (including dotfiles)
                    pb.command("cp", "-a", worldRoot.toAbsolutePath().toString() + "/.", tempCopyPath);
                }

                pb.redirectErrorStream(true);
                Process copyProcess = pb.start();

                StringBuilder copyOutput = new StringBuilder();

                // Drain output so the copy process doesn't block
                new Thread(() -> {
                    try (Scanner sc = new Scanner(copyProcess.getInputStream())) {
                        while (sc.hasNextLine()) {
                            String line = sc.nextLine();
                            synchronized (copyOutput) {
                                if (copyOutput.length() < 4000) {
                                    copyOutput.append(line).append('\n');
                                }
                            }
                        }
                    }
                }, "McBackup-CopyOutputReader").start();

                boolean finished = copyProcess.waitFor(10, TimeUnit.MINUTES);
                if (!finished || copyProcess.exitValue() != 0) {
                    McBackupMod.LOGGER.error("World copy failed (finished={}, exitCode={})",
                        finished, finished ? copyProcess.exitValue() : "timeout");
                    synchronized (copyOutput) {
                        if (copyOutput.length() > 0) {
                            McBackupMod.LOGGER.error("World copy output: {}", copyOutput.toString().trim());
                        }
                    }
                    return false;
                }

                logWorldFlushDiagnostics("temp-copy-ready", tempCopyDir.toPath());
                McBackupMod.LOGGER.info("Temp world copy created at: {}", tempCopyPath);
                return true;

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to create temp world copy", e);
                return false;
            }
        }

        private Process spawnBackupProcess(String snapshotName) {
            return spawnBackupProcess(snapshotName, false, true, null);
        }

        private Process spawnEnvironmentBackupProcess(String snapshotName, boolean forceValidate) {
            try {
                Path gameRoot = resolveGameRoot();
                Path worldRoot = resolveWorldRoot();
                String worldName = resolveWorldName(worldRoot);
                String environmentName = resolveEnvironmentName(gameRoot);

                String notifyPath = new File(
                    McBackupConfig.load().getNotifyDirectory(worldName),
                    "mcbackup_notify_" + startTime + ".json"
                ).getAbsolutePath();

                McBackupConfig cfg = McBackupConfig.load();
                String pythonExecutable = resolvePythonExecutable(cfg);
                if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                    McBackupMod.LOGGER.error("No usable Python executable found");
                    return null;
                }

                File worldStoreDir = new File(McBackupConfig.getBackupStore(), worldName);
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir.toPath(), environmentName);
                List<String> command = new ArrayList<String>();
                command.add(pythonExecutable);
                command.add("-m");
                command.add("mcbackup");
                command.add("mod-backup-environment");
                command.add("--environment-path");
                command.add(gameRoot.toAbsolutePath().toString());
                command.add("--store-path");
                command.add(environmentStoreDir.toAbsolutePath().toString());
                command.add("--environment-name");
                command.add(environmentName);
                command.add("--environment-policy-file");
                command.add(McBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString());
                command.add("--project-root");
                command.add(resolveProjectRoot(cfg).toAbsolutePath().toString());
                command.add("--mod-loader");
                command.add("fabric");
                command.add("--mod-version");
                command.add(McBackupMod.getModVersion());
                command.add("--mod-minecraft-version");
                command.add(McBackupMod.getMinecraftVersion());
                if (snapshotName != null && !snapshotName.isEmpty()) {
                    command.add("--name");
                    command.add(snapshotName);
                }
                command.add(forceValidate || cfg.validate ? "--validate" : "--no-validate");
                command.add("--diff-chain");
                command.add(McBackupConfig.getDiffChain());
                command.add("--notify-failure-path");
                command.add(notifyPath);
                if (McBackupConfig.isVerbose()) {
                    command.add("--verbose");
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                McBackupMod.LOGGER.info("Spawning environment backup process: {}", String.join(" ", command));
                return pb.start();
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to spawn environment backup process", e);
                return null;
            }
        }

        private Process spawnBackupProcess(String snapshotName, boolean forceValidate) {
            return spawnBackupProcess(snapshotName, forceValidate, true, null);
        }

        private Process spawnBackupProcess(String snapshotName, boolean forceValidate, boolean includeEnvironment) {
            return spawnBackupProcess(snapshotName, forceValidate, includeEnvironment, null);
        }

        private Process spawnBackupProcess(String snapshotName, boolean forceValidate, boolean includeEnvironment, String progressPath) {
            try {
                Path worldRoot = liveWorldRoot != null ? liveWorldRoot : resolveWorldRoot();
                String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(worldRoot);
                Path gameRoot = resolveGameRoot();
                String environmentName = resolveEnvironmentName(gameRoot);

                // Unique notify file per session so concurrent attempts don't collide
                String notifyPath = new File(
                    McBackupConfig.load().getNotifyDirectory(worldName),
                    "mcbackup_notify_" + startTime + ".json"
                ).getAbsolutePath();

                McBackupConfig cfg = McBackupConfig.load();
                String pythonExecutable = resolvePythonExecutable(cfg);
                if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                    McBackupMod.LOGGER.error("No usable Python executable found");
                    return null;
                }

                List<String> command = new ArrayList<>();
                command.add(pythonExecutable);
                command.add("-m");
                command.add("mcbackup");
                command.add("mod-backup");
                command.add("--world-path");
                command.add(worldRoot.toAbsolutePath().toString());
                command.add("--store-path");
                File storeDir = new File(McBackupConfig.getBackupStore(), worldName);
                storeDir.mkdirs();
                command.add(storeDir.getAbsolutePath());
                command.add("--restore-path");
                command.add(tempCopyPath);
                command.add("--world-name");
                command.add(worldName);
                if (snapshotName != null && !snapshotName.isEmpty()) {
                    command.add("--name");
                    command.add(snapshotName);
                }
                command.add("--policy-file");
                command.add(McBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
                command.add("--project-root");
                command.add(resolveProjectRoot(cfg).toAbsolutePath().toString());
                command.add("--mod-loader");
                command.add("fabric");
                command.add("--mod-version");
                command.add(McBackupMod.getModVersion());
                command.add("--mod-minecraft-version");
                command.add(McBackupMod.getMinecraftVersion());
                if (includeEnvironment) {
                    command.add("--environment-path");
                    command.add(gameRoot.toAbsolutePath().toString());
                    command.add("--environment-name");
                    command.add(environmentName);
                    command.add("--environment-policy-file");
                    command.add(McBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString());
                }

                if (forceValidate || cfg.validate) {
                    command.add("--validate");
                } else {
                    command.add("--no-validate");
                }

                if (McBackupConfig.isVerbose()) {
                    command.add("--verbose");
                }

                command.add("--diff-chain");
                command.add(McBackupConfig.getDiffChain());
                command.add("--notify-failure-path");
                command.add(notifyPath);
                if (progressPath != null && !progressPath.isEmpty()) {
                    command.add("--progress-file");
                    command.add(progressPath);
                }

                // Set PYTHONPATH if configured
                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                McBackupMod.LOGGER.info("Spawning backup process: {}", String.join(" ", command));
                return pb.start();

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to spawn backup process", e);
                return null;
            }
        }

        private String resolveWorldName(Path worldRoot) {
            try {
                Path fileName = worldRoot.getFileName();
                if (fileName != null) {
                    return sanitizeName(fileName.toString(), "default");
                }
            } catch (Exception ignored) {
            }
            return "default";
        }

        private String resolveEnvironmentName(Path gameRoot) {
            try {
                Path fileName = gameRoot.getFileName();
                if (fileName != null) {
                    return sanitizeName(fileName.toString(), "environment");
                }
            } catch (Exception ignored) {
            }
            return "environment";
        }

        private String sanitizeName(String raw, String fallback) {
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            String safe = raw.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            return safe.isEmpty() ? fallback : safe;
        }

        private String resolvePythonExecutable(McBackupConfig cfg) throws IOException, InterruptedException {
            if (!cfg.autoSetupVenv) {
                return cfg.pythonExecutable;
            }

            Path venvDir = resolveVenvDirectory(cfg);
            Path venvPython = resolveVenvPython(venvDir);
            if (!Files.exists(venvPython)) {
                McBackupMod.LOGGER.info("Bootstrapping McBackup virtual environment at {}", venvDir);
                bootstrapVenv(cfg, venvDir, venvPython);
            }
            return venvPython.toAbsolutePath().toString();
        }

        private String resolvePythonPath(McBackupConfig cfg) {
            if (cfg.pythonPath != null && !cfg.pythonPath.isEmpty()) {
                Path configured = Paths.get(cfg.pythonPath);
                Path normalized = configured.isAbsolute()
                    ? configured.normalize()
                    : Paths.get(System.getProperty("user.dir")).resolve(configured).normalize();
                return normalized.toAbsolutePath().toString();
            }

            Path projectRoot = resolveProjectRoot(cfg);
            Path srcDir = projectRoot.resolve("src");
            if (Files.isDirectory(srcDir)) {
                return srcDir.toAbsolutePath().toString();
            }

            return null;
        }

        private Path resolveVenvDirectory(McBackupConfig cfg) {
            if (cfg.venvPath != null && !cfg.venvPath.isEmpty()) {
                Path configured = Paths.get(cfg.venvPath);
                if (configured.isAbsolute()) {
                    return configured;
                }
                return Paths.get(System.getProperty("user.dir")).resolve(configured).normalize();
            }

            return resolveProjectRoot(cfg).resolve(".venv");
        }

        private Path resolveProjectRoot(McBackupConfig cfg) {
            if (cfg.projectRoot != null && !cfg.projectRoot.isEmpty()) {
                Path configured = Paths.get(cfg.projectRoot);
                if (configured.isAbsolute()) {
                    return configured;
                }
                return Paths.get(System.getProperty("user.dir")).resolve(configured).normalize();
            }

            if (cfg.pythonPath != null && !cfg.pythonPath.isEmpty()) {
                Path pythonPath = Paths.get(cfg.pythonPath);
                Path normalized = pythonPath.isAbsolute()
                    ? pythonPath.normalize()
                    : Paths.get(System.getProperty("user.dir")).resolve(pythonPath).normalize();
                if (normalized.getFileName() != null && normalized.getFileName().toString().equals("src")) {
                    Path parent = normalized.getParent();
                    if (parent != null) {
                        return parent;
                    }
                }
            }

            return Paths.get(System.getProperty("user.dir")).resolve("Minecraft-Compression");
        }

        private Path resolveVenvPython(Path venvDir) {
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                return venvDir.resolve("Scripts").resolve("python.exe");
            }
            return venvDir.resolve("bin").resolve("python");
        }

        private void bootstrapVenv(McBackupConfig cfg, Path venvDir, Path venvPython) throws IOException, InterruptedException {
            ensureProjectRootAvailable(cfg);
            Files.createDirectories(venvDir.getParent() == null ? venvDir : venvDir.getParent());

            List<String> createCmd = Arrays.asList(cfg.pythonExecutable, "-m", "venv", venvDir.toAbsolutePath().toString());
            if (!runAndWait(createCmd, "create venv")) {
                throw new IOException("Failed to create virtual environment at " + venvDir);
            }

            if (!Files.exists(venvPython)) {
                throw new IOException("Virtual environment python not found at " + venvPython);
            }

            runAndWait(
                Arrays.asList(venvPython.toAbsolutePath().toString(), "-m", "pip", "install", "--upgrade", "pip"),
                "upgrade pip"
            );

            Path projectRoot = resolveProjectRoot(cfg);
            Path requirements = projectRoot.resolve("requirements.txt");
            if (Files.exists(requirements)) {
                if (!runAndWait(
                    Arrays.asList(
                        venvPython.toAbsolutePath().toString(),
                        "-m",
                        "pip",
                        "install",
                        "-r",
                        requirements.toAbsolutePath().toString()
                    ),
                    "install requirements"
                )) {
                    throw new IOException("Failed to install Python requirements from " + requirements);
                }
            }
        }

        private void ensureProjectRootAvailable(McBackupConfig cfg) throws IOException, InterruptedException {
            Path projectRoot = resolveProjectRoot(cfg);
            if (Files.isDirectory(projectRoot.resolve("src"))) {
                return;
            }

            if (!cfg.autoCloneRepo) {
                return;
            }

            Path parent = projectRoot.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            if (!runAndWait(
                Arrays.asList(cfg.gitExecutable, "clone", "--depth", "1", cfg.repositoryUrl, projectRoot.toAbsolutePath().toString()),
                "clone repository"
            )) {
                throw new IOException("Failed to clone Minecraft-Compression into " + projectRoot);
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
            }, "McBackup-Venv-" + description.replace(' ', '-')).start();

            boolean finished = process.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        }

        private int waitForBackupProcess(Process process) {
            try {
                // Stream output to log — required to avoid blocking the process
                new Thread(() -> {
                    try (Scanner scanner = new Scanner(process.getInputStream())) {
                        while (scanner.hasNextLine()) {
                            String line = scanner.nextLine();
                            if (McBackupConfig.isVerbose()) {
                                McBackupMod.LOGGER.info("[backup] {}", line);
                            }
                        }
                    }
                }, "McBackup-OutputReader").start();

                return process.waitFor();

            } catch (InterruptedException e) {
                McBackupMod.LOGGER.error("Backup process interrupted", e);
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                return -1;
            }
        }

        private void handleBackupResult(int exitCode) {
            long duration = (System.currentTimeMillis() - startTime) / 1000;

            switch (exitCode) {
                case 0:
                    // Success
                    recordSuccessfulBackup();
                    notifySuccess(duration);
                    break;
                case 2:
                    // Validation failed
                    notifyValidationFailure();
                    break;
                case 1:
                default:
                    // Backup error
                    notifyFailure("Backup process exited with code: " + exitCode);
            }
        }

        private void notifySuccess(long durationSeconds) {
            JsonObject notify = readNotificationFile();
            String message = buildSuccessMessage(notify, durationSeconds);

            runServerTaskSafely(() -> {
                broadcastMultilineMessage("§a[McBackup] ✓ ", message, McBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup success");

            McBackupMod.LOGGER.info("Backup succeeded in {} seconds", durationSeconds);
        }

        private void recordSuccessfulBackup() {
            long completedAt = System.currentTimeMillis();
            long worldTick = FabricBackupScheduler.resolveCurrentWorldTick(server);

            lastSuccessfulBackupCompletedAtMs = completedAt;
            lastSuccessfulBackupWorldTick = worldTick;
            McBackupWorldSettings.update(server, worldSettings -> {
                worldSettings.lastSuccessfulBackupCompletedAtMs = Long.valueOf(completedAt);
                worldSettings.lastSuccessfulBackupWorldTick = Long.valueOf(worldTick);
                if (scheduledBackup) {
                    worldSettings.scheduledBackupConsecutiveFailures = Integer.valueOf(0);
                }
            });
        }

        private void notifyValidationFailure() {
            String reason = null;
            String copyPath = tempCopySessionPath != null ? tempCopySessionPath : tempCopyPath;

            try {
                JsonObject notify = readNotificationFile();
                if (notify == null) {
                    throw new IOException("notification file missing or unreadable");
                }
                if (notify.has("reason")) {
                    reason = notify.get("reason").getAsString();
                }
                if (notify.has("temp_copy_path") && !notify.get("temp_copy_path").isJsonNull()) {
                    copyPath = notify.get("temp_copy_path").getAsString();
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Could not read failure notification file: {}", e.getMessage());
            }

            String message = "Backup validation FAILED";
            if (reason != null) {
                message += ": " + reason;
            }
            notifyOps(message);

            if (copyPath != null) {
                final String path = copyPath;
                McBackupMod.LOGGER.error("Backup copy preserved for troubleshooting at: {}", path);
                notifyOps("Temp copy preserved at: " + path);
            }

            recordScheduledBackupFailureIfNeeded();
        }

        private void notifyFailure(String reason) {
            notifyOps("Backup failed: " + reason);
            //Keep temp copy for analysis
            McBackupMod.LOGGER.error("Backup failed: {}", reason);
            recordScheduledBackupFailureIfNeeded();
        }

        private void recordScheduledBackupFailureIfNeeded() {
            if (!scheduledBackup) {
                return;
            }

            final int[] failureCount = new int[] {0};
            McBackupWorldSettings.update(server, worldSettings -> {
                int nextValue = 1;
                if (worldSettings.scheduledBackupConsecutiveFailures != null) {
                    nextValue = Math.max(0, worldSettings.scheduledBackupConsecutiveFailures.intValue()) + 1;
                }
                worldSettings.scheduledBackupConsecutiveFailures = Integer.valueOf(nextValue);
                failureCount[0] = nextValue;
            });

            if (failureCount[0] >= SCHEDULED_BACKUP_FAILURE_WARNING_THRESHOLD) {
                notifyOps(SCHEDULED_BACKUP_FAILURE_WARNING);
            }
        }

        long getStartTimeMillis() {
            return startTime;
        }

        private JsonObject readNotificationFile() {
            Path worldRoot = liveWorldRoot != null ? liveWorldRoot : resolveWorldRoot();
            String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(worldRoot);
            String notifyPath = new File(
                McBackupConfig.load().getNotifyDirectory(worldName),
                "mcbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();

            try (FileReader reader = new FileReader(notifyPath)) {
                return new JsonParser().parse(reader).getAsJsonObject();
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Could not read notification file {}: {}", notifyPath, e.getMessage());
                return null;
            }
        }

        private String buildSuccessMessage(JsonObject notify, long durationSeconds) {
            if (notify == null) {
                return String.format("Backup successful (%d seconds)", durationSeconds);
            }

            String version = notify.has("latest_snapshot_version") ? notify.get("latest_snapshot_version").getAsString() : "unknown";
            String environmentVersion = notify.has("latest_environment_snapshot_version") && !notify.get("latest_environment_snapshot_version").isJsonNull()
                ? notify.get("latest_environment_snapshot_version").getAsString()
                : null;
            String sourceSize = formatBytes(jsonLong(notify, "source_size"));
            String addedSize = formatBytes(jsonLong(notify, "snapshot_added_size"));
            String totalStoreSize = formatBytes(jsonLong(notify, "store_total_size"));
            long environmentSourceSizeBytes = jsonLong(notify, "environment_source_size");
            long environmentAddedSizeBytes = jsonLong(notify, "environment_snapshot_added_size");
            long environmentStoreTotalBytes = jsonLong(notify, "environment_store_total_size");

            StringBuilder message = new StringBuilder();
            message.append(String.format("Backup #%s complete (%d seconds).", version, durationSeconds));
            message.append("\nWorld source: ").append(sourceSize)
                .append(". Added: ").append(addedSize)
                .append(". Store total: ").append(totalStoreSize)
                .append('.');

            if (environmentVersion != null || environmentAddedSizeBytes > 0L || environmentStoreTotalBytes > 0L) {
                String envVersionLabel = environmentVersion != null ? environmentVersion : "unknown";
                message.append("\nEnvironment #").append(envVersionLabel)
                    .append(". Source: ").append(formatBytes(environmentSourceSizeBytes))
                    .append(". Added: ").append(formatBytes(environmentAddedSizeBytes))
                    .append(". Store total: ").append(formatBytes(environmentStoreTotalBytes))
                    .append('.');
            }

            return message.toString();
        }

        private void broadcastMultilineMessage(String prefix, String message, boolean opsOnly) {
            if (message == null || message.isEmpty()) {
                broadcastMessage(prefix, opsOnly);
                return;
            }

            String[] lines = message.split("\\n", -1);
            for (String line : lines) {
                broadcastMessage(prefix + line, opsOnly);
            }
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

        private void notifyOps(String message) {
            runServerTaskSafely(() -> {
                String chatMessage = formatNotificationMessage(message);
                broadcastMessage(chatMessage, McBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup warning");
        }

        private void announceTempCopyQueueSummary(TempCopyQueueSummary summary) {
            if (summary == null || !summary.hasChanges()) {
                return;
            }
            runServerTaskSafely(() -> {
                boolean opsOnly = McBackupWorldSettings.shouldNotifyOpsOnly(server);
                for (String message : summary.toMessages()) {
                    broadcastMessage("§e[McBackup] " + message, opsOnly);
                }
            }, "broadcast temp copy queue summary");
        }

        private void announceStart() {
            runServerTaskSafely(() -> {
                broadcastMessage("§a[McBackup] Starting backup...", McBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup start");
        }

        private String formatNotificationMessage(String message) {
            if (message == null) {
                return "§e[McBackup]";
            }
            if (message.startsWith("§")) {
                return message.length() >= 2
                    ? message.substring(0, 2) + "[McBackup] " + message.substring(2)
                    : "§e[McBackup] " + message;
            }

            String normalized = message.toLowerCase(java.util.Locale.ROOT);
            if (normalized.contains("failed") || normalized.contains("aborted") || normalized.contains("error")) {
                return "§c[McBackup] ⚠ " + message;
            }
            if (normalized.startsWith("starting ") || normalized.contains(" complete") || normalized.startsWith("restore of ")) {
                return "§a[McBackup] " + message;
            }
            return "§e[McBackup] " + message;
        }

        private void runServerTaskSafely(Runnable action, String description) {
            try {
                server.execute(() -> {
                    try {
                        action.run();
                    } catch (Exception e) {
                        McBackupMod.LOGGER.error("Failed to {}", description, e);
                    }
                });
            } catch (IllegalStateException e) {
                McBackupMod.LOGGER.warn("Server closed before it could {}: {}", description, e.getMessage());
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to queue task to {}", description, e);
            }
        }

        private void broadcastMessage(String message, boolean opsOnly) {
            Object text = createTextObject(message);
            if (text == null) {
                McBackupMod.LOGGER.warn("Could not create text object for backup notification: {}", message);
                return;
            }

            List<Object> onlinePlayers = getOnlinePlayers();
            boolean delivered = false;
            for (Object player : onlinePlayers) {
                if (opsOnly && !isOperatorPlayer(player)) {
                    continue;
                }
                String directMethod = trySendPlayerMessage(player, text);
                if (directMethod != null) {
                    McBackupMod.LOGGER.info(
                        "Backup notification delivered directly via {} to {}",
                        directMethod,
                        player.getClass().getName()
                    );
                    delivered = true;
                }
            }

            if (!delivered) {
                String broadcastMethod = tryBroadcastViaPlayerManager(text);
                if (broadcastMethod != null) {
                    McBackupMod.LOGGER.info("Backup notification delivered via player manager method {}", broadcastMethod);
                    delivered = true;
                }
            }

            if (!delivered) {
                McBackupMod.LOGGER.warn("No compatible backup notification delivery path found: {}", message);
            }
        }

        private List<Object> getOnlinePlayers() {
            try {
                Object playerManager = server.getPlayerManager();
                for (String methodName : new String[] {
                    "getPlayers",
                    "getPlayerList",
                    "method_14571",
                    "method_73766",
                    "method_1204",
                    "method_18456"
                }) {
                    List<Object> players = extractPlayersFromAccessor(playerManager, methodName);
                    if (!players.isEmpty()) {
                        return players;
                    }
                }

                for (Field field : playerManager.getClass().getDeclaredFields()) {
                    try {
                        field.setAccessible(true);
                        List<Object> players = extractPlayers(field.get(playerManager));
                        if (!players.isEmpty()) {
                            return players;
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
            return Collections.emptyList();
        }

        private List<Object> extractPlayersFromAccessor(Object playerManager, String methodName) {
            try {
                Method method = playerManager.getClass().getMethod(methodName);
                method.setAccessible(true);
                return extractPlayers(method.invoke(playerManager));
            } catch (Exception ignored) {
                return Collections.emptyList();
            }
        }

        private List<Object> extractPlayers(Object result) {
            if (!(result instanceof java.util.Collection)) {
                return Collections.emptyList();
            }

            java.util.Collection<?> collection = (java.util.Collection<?>) result;
            if (collection.isEmpty()) {
                return Collections.emptyList();
            }

            List<Object> players = new ArrayList<Object>();
            for (Object player : collection) {
                if (!looksLikeServerPlayer(player)) {
                    return Collections.emptyList();
                }
                players.add(player);
            }
            return players;
        }

        private boolean looksLikeServerPlayer(Object player) {
            if (player == null) {
                return false;
            }
            if (player instanceof ServerPlayerEntity) {
                return true;
            }
            if (hasMethod(player.getClass(), "getGameProfile") || hasMethod(player.getClass(), "hasPermissionLevel", int.class)) {
                return true;
            }
            String className = player.getClass().getName();
            return className.contains("ServerPlayer") || className.contains("class_3222");
        }

        private boolean hasMethod(Class<?> type, String methodName, Class<?>... parameterTypes) {
            try {
                type.getMethod(methodName, parameterTypes);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }

        private boolean isOperatorPlayer(Object player) {
            // Newer versions: player.hasPermissionLevel(int)
            try {
                Method m = player.getClass().getMethod("hasPermissionLevel", int.class);
                Object r = m.invoke(player, 4);
                if (r instanceof Boolean) return (Boolean) r;
            } catch (Exception ignored) {
            }

            // Older versions: PlayerManager#isOperator(GameProfile)
            try {
                Method getProfile = player.getClass().getMethod("getGameProfile");
                Object profile = getProfile.invoke(player);

                Method isOperator = server.getPlayerManager().getClass()
                    .getMethod("isOperator", profile.getClass());
                Object r = isOperator.invoke(server.getPlayerManager(), profile);
                if (r instanceof Boolean) return (Boolean) r;
            } catch (Exception ignored) {
            }

            // Fallback for API shapes that use op-list entries.
            try {
                Method getProfile = player.getClass().getMethod("getGameProfile");
                Object profile = getProfile.invoke(player);

                Method getOpList = server.getPlayerManager().getClass().getMethod("getOpList");
                Object opList = getOpList.invoke(server.getPlayerManager());
                Method get = opList.getClass().getMethod("get", profile.getClass());
                return get.invoke(opList, profile) != null;
            } catch (Exception ignored) {
            }

            return false;
        }

        private String trySendPlayerMessage(Object player, Object text) {
            String namedMethod = invokeNamedTextMethod(player, text, "sendMessage", "sendSystemMessage", "addMessage", "sendMessageToClient");
            if (namedMethod != null) {
                return namedMethod;
            }

            Class<?> textClass = text.getClass();

            // Newer versions: sendMessage(Text, boolean)
            for (Method m : player.getClass().getMethods()) {
                if (m.getParameterCount() == 2 && m.getReturnType() == void.class) {
                    Class<?>[] p = m.getParameterTypes();
                    if (p[1] == boolean.class && p[0].isAssignableFrom(textClass)) {
                        try {
                            m.setAccessible(true);
                            m.invoke(player, text, false);
                            return m.getName();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            // Older versions: addMessage(Text) / sendMessage(Text)
            for (Method m : player.getClass().getMethods()) {
                if (m.getParameterCount() == 1 && m.getReturnType() == void.class
                    && m.getParameterTypes()[0].isAssignableFrom(textClass)) {
                    try {
                        m.setAccessible(true);
                        m.invoke(player, text);
                        return m.getName();
                    } catch (Exception ignored) {
                    }
                }
            }

            return null;
        }

        private String invokeNamedTextMethod(Object target, Object text, String... methodNames) {
            Class<?> textClass = text.getClass();

            for (String methodName : methodNames) {
                for (Method method : target.getClass().getMethods()) {
                    if (!methodName.equals(method.getName()) || method.getReturnType() != void.class) {
                        continue;
                    }

                    Class<?>[] params = method.getParameterTypes();
                    try {
                        method.setAccessible(true);
                        if (params.length == 2 && params[1] == boolean.class && params[0].isAssignableFrom(textClass)) {
                            method.invoke(target, text, false);
                            return method.getName();
                        }
                        if (params.length == 1 && params[0].isAssignableFrom(textClass)) {
                            method.invoke(target, text);
                            return method.getName();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            return null;
        }

        private String tryBroadcastViaPlayerManager(Object text) {
            try {
                Object playerManager = server.getPlayerManager();
                Class<?> textClass = text.getClass();

                for (Method method : playerManager.getClass().getMethods()) {
                    if (method.getParameterCount() == 2 && method.getReturnType() == void.class) {
                        Class<?>[] params = method.getParameterTypes();
                        if (params[1] == boolean.class && params[0].isAssignableFrom(textClass)) {
                            try {
                                method.setAccessible(true);
                                method.invoke(playerManager, text, false);
                                return method.getName();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }

                for (Method method : playerManager.getClass().getMethods()) {
                    if (method.getParameterCount() == 1
                        && method.getReturnType() == void.class
                        && method.getParameterTypes()[0].isAssignableFrom(textClass)) {
                        try {
                            method.setAccessible(true);
                            method.invoke(playerManager, text);
                            return method.getName();
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            return null;
        }

        private Object createTextObject(String message) {
            Object legacyText = tryCreateLegacyTextObject(message, "net.minecraft.class_2561", "net.minecraft.class_2561$Serializer");
            if (legacyText != null) {
                return legacyText;
            }

            legacyText = tryCreateLegacyTextObject(message, "net.minecraft.text.Text", "net.minecraft.text.Text$Serializer");
            if (legacyText != null) {
                return legacyText;
            }

            legacyText = tryCreateLegacyTextObject(message, "net.minecraft.text.Text", "net.minecraft.text.Text$Serialization");
            if (legacyText != null) {
                return legacyText;
            }

            Object text = tryCreateTextObject(message, "net.minecraft.class_2561", "net.minecraft.class_2585");
            if (text != null) {
                return text;
            }

            text = tryCreateTextObject(message, "net.minecraft.text.Text", "net.minecraft.text.LiteralText");
            if (text != null) {
                return text;
            }

            return tryCreateTextObject(message, "net.minecraft.network.chat.Component", "net.minecraft.network.chat.TextComponent");
        }

        private Object tryCreateLegacyTextObject(String message, String textClassName, String serializerClassName) {
            if (message == null || message.indexOf('§') < 0) {
                return null;
            }

            try {
                Class<?> textClass = Class.forName(textClassName);
                Class<?> serializerClass = Class.forName(serializerClassName);
                String json = buildLegacyTextJson(message);
                for (Method method : serializerClass.getMethods()) {
                    if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                        continue;
                    }
                    if (method.getParameterCount() != 1 || method.getParameterTypes()[0] != String.class) {
                        continue;
                    }
                    if (!textClass.isAssignableFrom(method.getReturnType())) {
                        continue;
                    }
                    try {
                        method.setAccessible(true);
                        return method.invoke(null, json);
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }

            return null;
        }

        private String buildLegacyTextJson(String message) {
            StringBuilder json = new StringBuilder();
            json.append("{\"text\":\"\",\"extra\":[");

            StringBuilder segment = new StringBuilder();
            String color = null;
            boolean bold = false;
            boolean italic = false;
            boolean underlined = false;
            boolean strikethrough = false;
            boolean obfuscated = false;
            boolean appended = false;

            for (int i = 0; i < message.length(); i++) {
                char ch = message.charAt(i);
                if (ch == '§' && i + 1 < message.length()) {
                    char code = Character.toLowerCase(message.charAt(i + 1));
                    if (isLegacyFormatCode(code)) {
                        appended = appendLegacySegmentJson(
                            json,
                            segment,
                            color,
                            bold,
                            italic,
                            underlined,
                            strikethrough,
                            obfuscated,
                            appended
                        );
                        segment.setLength(0);

                        String nextColor = legacyCodeToColor(code);
                        if (nextColor != null) {
                            color = nextColor;
                            bold = false;
                            italic = false;
                            underlined = false;
                            strikethrough = false;
                            obfuscated = false;
                        } else if (code == 'l') {
                            bold = true;
                        } else if (code == 'o') {
                            italic = true;
                        } else if (code == 'n') {
                            underlined = true;
                        } else if (code == 'm') {
                            strikethrough = true;
                        } else if (code == 'k') {
                            obfuscated = true;
                        } else if (code == 'r') {
                            color = null;
                            bold = false;
                            italic = false;
                            underlined = false;
                            strikethrough = false;
                            obfuscated = false;
                        }

                        i += 1;
                        continue;
                    }
                }

                segment.append(ch);
            }

            appendLegacySegmentJson(json, segment, color, bold, italic, underlined, strikethrough, obfuscated, appended);
            json.append("]}");
            return json.toString();
        }

        private boolean appendLegacySegmentJson(
            StringBuilder json,
            StringBuilder segment,
            String color,
            boolean bold,
            boolean italic,
            boolean underlined,
            boolean strikethrough,
            boolean obfuscated,
            boolean appended
        ) {
            if (segment.length() == 0) {
                return appended;
            }

            if (appended) {
                json.append(',');
            }

            json.append("{\"text\":\"").append(escapeJson(segment.toString())).append('"');
            if (color != null) {
                json.append(",\"color\":\"").append(color).append('"');
            }
            if (bold) {
                json.append(",\"bold\":true");
            }
            if (italic) {
                json.append(",\"italic\":true");
            }
            if (underlined) {
                json.append(",\"underlined\":true");
            }
            if (strikethrough) {
                json.append(",\"strikethrough\":true");
            }
            if (obfuscated) {
                json.append(",\"obfuscated\":true");
            }
            json.append('}');
            return true;
        }

        private boolean isLegacyFormatCode(char code) {
            return legacyCodeToColor(code) != null || code == 'k' || code == 'l' || code == 'm'
                || code == 'n' || code == 'o' || code == 'r';
        }

        private String legacyCodeToColor(char code) {
            switch (code) {
                case '0': return "black";
                case '1': return "dark_blue";
                case '2': return "dark_green";
                case '3': return "dark_aqua";
                case '4': return "dark_red";
                case '5': return "dark_purple";
                case '6': return "gold";
                case '7': return "gray";
                case '8': return "dark_gray";
                case '9': return "blue";
                case 'a': return "green";
                case 'b': return "aqua";
                case 'c': return "red";
                case 'd': return "light_purple";
                case 'e': return "yellow";
                case 'f': return "white";
                default: return null;
            }
        }

        private String escapeJson(String value) {
            StringBuilder escaped = new StringBuilder();
            for (int i = 0; i < value.length(); i++) {
                char ch = value.charAt(i);
                switch (ch) {
                    case '\\':
                        escaped.append("\\\\");
                        break;
                    case '"':
                        escaped.append("\\\"");
                        break;
                    case '\n':
                        escaped.append("\\n");
                        break;
                    case '\r':
                        escaped.append("\\r");
                        break;
                    case '\t':
                        escaped.append("\\t");
                        break;
                    default:
                        escaped.append(ch);
                        break;
                }
            }
            return escaped.toString();
        }

        private Object tryCreateTextObject(String message, String textClassName, String literalClassName) {
            try {
                Class<?> textClass = Class.forName(textClassName);
                try {
                    Method literal = textClass.getMethod("literal", String.class);
                    return literal.invoke(null, message);
                } catch (NoSuchMethodException ignored) {
                }
                try {
                    Method of = textClass.getMethod("of", String.class);
                    return of.invoke(null, message);
                } catch (NoSuchMethodException ignored) {
                }
                for (Method method : textClass.getMethods()) {
                    if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                        continue;
                    }
                    if (method.getParameterCount() != 1 || method.getParameterTypes()[0] != String.class) {
                        continue;
                    }
                    if (!textClass.isAssignableFrom(method.getReturnType())) {
                        continue;
                    }
                    try {
                        method.setAccessible(true);
                        return method.invoke(null, message);
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }

            try {
                Class<?> literalTextClass = Class.forName(literalClassName);
                Constructor<?> ctor = literalTextClass.getConstructor(String.class);
                return ctor.newInstance(message);
            } catch (Exception ignored) {
            }

            return null;
        }

        private Path resolveWorldRoot() {
            Path cached = cachedResolvedWorldRoots.get(server);
            if (isWorldRoot(cached)) {
                return cached;
            }

            Path candidate = tryResolveSavePathRoot();
            if (isWorldRoot(candidate)) {
                return rememberResolvedWorldRoot(candidate, "getSavePath");
            }

            candidate = resolveWorldRootFromSaveProperties();
            if (isWorldRoot(candidate)) {
                return rememberResolvedWorldRoot(candidate, "save properties");
            }

            candidate = resolveWorldRootFromServerFields();
            if (isWorldRoot(candidate)) {
                return rememberResolvedWorldRoot(candidate, "server fields");
            }

            candidate = resolveWorldRootFromSavesDirectory();
            if (isWorldRoot(candidate)) {
                return rememberResolvedWorldRoot(candidate, "saves directory scan");
            }

            candidate = resolveGameRoot().resolve("world");
            if (isWorldRoot(candidate)) {
                return rememberResolvedWorldRoot(candidate, "legacy fallback");
            }

            McBackupMod.LOGGER.warn("Falling back to non-validated world root path: {}", candidate.toAbsolutePath());
            return candidate;
        }

        private Path rememberResolvedWorldRoot(Path candidate, String source) {
            Path normalized = candidate.toAbsolutePath().normalize();
            cachedResolvedWorldRoots.put(server, normalized);
            String newSourceKey = source + "|" + normalized.toString();
            String previousSourceKey = cachedResolvedWorldRootSources.put(server, newSourceKey);
            if (!newSourceKey.equals(previousSourceKey)) {
                McBackupMod.LOGGER.info("Resolved world root via {}: {}", source, normalized);
            }
            return normalized;
        }

        private void waitForSaveFlushToSettle() {
            try {
                TimeUnit.MILLISECONDS.sleep(350L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private Path tryResolveSavePathRoot() {
            try {
                Class<?> wspClass = Class.forName("net.minecraft.util.WorldSavePath");
                Object root = wspClass.getField("ROOT").get(null);
                Method getSavePath = server.getClass().getMethod("getSavePath", wspClass);
                Object pathObj = getSavePath.invoke(server, root);
                return toPath(pathObj);
            } catch (Exception ignored) {
            }
            return null;
        }

        private Path resolveWorldRootFromServerFields() {
            for (Class<?> type = server.getClass(); type != null; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    try {
                        field.setAccessible(true);
                        Object value = field.get(server);
                        Path candidate = resolvePathFromSaveHandle(value);
                        if (isWorldRoot(candidate)) {
                            return candidate;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            return null;
        }

        private Path resolveWorldRootFromSaveProperties() {
            try {
                Method getSaveProperties = server.getClass().getMethod("getSaveProperties");
                Object saveProps = getSaveProperties.invoke(server);
                if (saveProps == null) {
                    return null;
                }
                Object levelName = invokeStringNoArg(saveProps, "getLevelName", "getLevelName", "method_27424");
                if (!(levelName instanceof String)) {
                    return null;
                }

                Path gameRoot = resolveGameRoot();
                Path savesCandidate = gameRoot.resolve("saves").resolve((String) levelName);
                if (isWorldRoot(savesCandidate)) {
                    return savesCandidate;
                }

                Path directCandidate = gameRoot.resolve((String) levelName);
                if (isWorldRoot(directCandidate)) {
                    return directCandidate;
                }
            } catch (Exception ignored) {
            }
            return null;
        }

        private Path resolveWorldRootFromSavesDirectory() {
            Path savesDir = resolveGameRoot().resolve("saves");
            if (!Files.isDirectory(savesDir)) {
                return null;
            }

            try {
                List<Path> candidates = new ArrayList<Path>();
                try (java.util.stream.Stream<Path> stream = Files.list(savesDir)) {
                    stream.filter(Files::isDirectory)
                        .filter(this::isWorldRoot)
                        .forEach(candidates::add);
                }

                if (candidates.isEmpty()) {
                    return null;
                }

                if (candidates.size() == 1) {
                    return candidates.get(0);
                }

                Collections.sort(candidates, new Comparator<Path>() {
                    @Override
                    public int compare(Path a, Path b) {
                        return getLastModifiedSafe(b).compareTo(getLastModifiedSafe(a));
                    }
                });
                return candidates.get(0);
            } catch (Exception ignored) {
            }

            return null;
        }

        private Path resolvePathFromSaveHandle(Object value) {
            if (value == null) {
                return null;
            }

            Path direct = toPath(value);
            if (isWorldRoot(direct)) {
                return direct;
            }

            try {
                Class<?> wspClass = Class.forName("net.minecraft.util.WorldSavePath");
                Object root = wspClass.getField("ROOT").get(null);
                for (Method method : value.getClass().getMethods()) {
                    if (method.getParameterCount() == 1 && method.getParameterTypes()[0] == wspClass) {
                        try {
                            method.setAccessible(true);
                            Path candidate = toPath(method.invoke(value, root));
                            if (isWorldRoot(candidate)) {
                                return candidate;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            Path fromFields = resolvePathFromFields(value);
            if (isWorldRoot(fromFields)) {
                return fromFields;
            }

            return null;
        }

        private Path resolvePathFromFields(Object value) {
            if (value == null || value instanceof Iterable || value.getClass().isArray()) {
                return null;
            }

            for (Class<?> type = value.getClass(); type != null; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    try {
                        field.setAccessible(true);
                        Path candidate = toPath(field.get(value));
                        if (isWorldRoot(candidate)) {
                            return candidate;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            return null;
        }

        private Path toPath(Object value) {
            if (value instanceof Path) {
                return ((Path) value).toAbsolutePath().normalize();
            }
            if (value instanceof File) {
                return ((File) value).toPath().toAbsolutePath().normalize();
            }
            if (value instanceof String) {
                String text = ((String) value).trim();
                if (!text.isEmpty()) {
                    Path candidate = Paths.get(text);
                    if (!candidate.isAbsolute()) {
                        candidate = resolveGameRoot().resolve(candidate);
                    }
                    return candidate.normalize();
                }
            }
            return null;
        }

        private boolean isWorldRoot(Path candidate) {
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

        private Object invokeStringNoArg(Object target, String... methodNames) {
            if (target == null) {
                return null;
            }

            for (String methodName : methodNames) {
                try {
                    Method method = target.getClass().getMethod(methodName);
                    Object result = method.invoke(target);
                    if (result instanceof String) {
                        return result;
                    }
                } catch (Exception ignored) {
                }
            }

            return null;
        }

        private FileTime getLastModifiedSafe(Path path) {
            try {
                return Files.getLastModifiedTime(path);
            } catch (Exception ignored) {
                return FileTime.fromMillis(0L);
            }
        }

        private String describePathState(Path path) {
            if (path == null) {
                return "<null>";
            }

            try {
                if (!Files.exists(path)) {
                    return path.toAbsolutePath() + " [missing]";
                }

                StringBuilder builder = new StringBuilder();
                builder.append(path.toAbsolutePath());
                builder.append(Files.isDirectory(path) ? " [dir" : " [file");
                builder.append(", mtime=").append(getLastModifiedSafe(path).toMillis());
                if (Files.isDirectory(path)) {
                    try (java.util.stream.Stream<Path> children = Files.list(path)) {
                        builder.append(", children=").append(children.count());
                    }
                } else {
                    builder.append(", size=").append(Files.size(path));
                }
                builder.append(']');
                return builder.toString();
            } catch (Exception e) {
                return path.toAbsolutePath() + " [error=" + e.getMessage() + "]";
            }
        }

        private Path findNewestChild(Path directory, String suffix) {
            if (directory == null || !Files.isDirectory(directory)) {
                return null;
            }

            try (java.util.stream.Stream<Path> children = Files.list(directory)) {
                return children
                    .filter(Files::isRegularFile)
                    .filter(path -> suffix == null || suffix.isEmpty() || path.getFileName().toString().endsWith(suffix))
                    .max(Comparator.comparingLong(path -> getLastModifiedSafe(path).toMillis()))
                    .orElse(null);
            } catch (Exception ignored) {
                return null;
            }
        }

        private void logWorldFlushDiagnostics(String phase, Path worldRoot) {
            if (worldRoot == null) {
                return;
            }

            Path levelDat = worldRoot.resolve("level.dat");
            Path levelDatOld = worldRoot.resolve("level.dat_old");
            Path playerDataDir = worldRoot.resolve("playerdata");
            Path regionDir = worldRoot.resolve("region");
            Path netherRegionDir = worldRoot.resolve("DIM-1").resolve("region");
            Path endRegionDir = worldRoot.resolve("DIM1").resolve("region");

            McBackupMod.LOGGER.info(
                "World flush diagnostics [{}]: level.dat={}, level.dat_old={}, playerdata={}, newest_player={}, region={}, newest_region={}, dim-1-region={}, newest_dim-1_region={}, dim1-region={}, newest_dim1_region={}",
                phase,
                describePathState(levelDat),
                describePathState(levelDatOld),
                describePathState(playerDataDir),
                describePathState(findNewestChild(playerDataDir, ".dat")),
                describePathState(regionDir),
                describePathState(findNewestChild(regionDir, ".mca")),
                describePathState(netherRegionDir),
                describePathState(findNewestChild(netherRegionDir, ".mca")),
                describePathState(endRegionDir),
                describePathState(findNewestChild(endRegionDir, ".mca"))
            );
        }

        private Path resolveGameRoot() {
            Path cwd = Paths.get(System.getProperty("user.dir")).normalize();
            if (cwd.getFileName() != null && "bin".equals(cwd.getFileName().toString())) {
                Path parent = cwd.getParent();
                if (parent != null) {
                    return parent;
                }
            }
            return cwd;
        }

        private Path resolveRestoreSessionBase() {
            Path base = new File(McBackupConfig.getTempCopyBase()).toPath().resolve("restore-sessions").toAbsolutePath().normalize();
            try {
                Files.createDirectories(base);
            } catch (IOException e) {
                McBackupMod.LOGGER.warn("Failed to create restore session base {}: {}", base, e.getMessage());
            }
            return base;
        }

        private Iterable<Object> getWorlds() {
            try {
                Method getWorlds = server.getClass().getMethod("getWorlds");
                Object result = getWorlds.invoke(server);
                if (result instanceof Iterable) {
                    @SuppressWarnings("unchecked")
                    Iterable<Object> worlds = (Iterable<Object>) result;
                    return worlds;
                }
            } catch (Exception ignored) {
            }
            return Collections::emptyIterator;
        }

        private void pauseWorldSaving() {
            Path worldRoot = resolveWorldRoot();
            logWorldFlushDiagnostics("before-save-off", worldRoot);

            String serverSaveMethod = invokeServerSaveCompat();

            Object playerManager = server.getPlayerManager();
            String playerSaveMethod = invokePlayerSaveCompat(playerManager);
            McBackupMod.LOGGER.info("Player save compatibility path for {}: {}", worldRoot.toAbsolutePath(), playerSaveMethod);

            List<String> worldSaveMethods = new ArrayList<String>();
            for (Object world : getWorlds()) {
                worldSaveMethods.add(world.getClass().getName() + "=" + invokeWorldSaveCompat(world));
            }

            McBackupMod.LOGGER.info(
                "World save compatibility path for {}: server={}, worlds={}",
                worldRoot.toAbsolutePath(),
                serverSaveMethod,
                worldSaveMethods.isEmpty() ? "<none>" : String.join(", ", worldSaveMethods)
            );

            logWorldFlushDiagnostics("after-save-flush", worldRoot);

            for (Object world : getWorlds()) {
                setBooleanFieldIfPresent(world, "savingDisabled", true);
            }

            logWorldFlushDiagnostics("after-save-off", worldRoot);
        }

        private String invokePlayerSaveCompat(Object playerManager) {
            if (playerManager == null) {
                return "player-manager-missing";
            }

            for (String methodName : new String[] {
                "saveAllPlayerData",
                "savePlayerData",
                "saveAll"
            }) {
                Object result = invokeNoArg(playerManager, methodName);
                if (result != null || hasNoArgMethod(playerManager, methodName)) {
                    return methodName + "()";
                }
            }

            List<Object> onlinePlayers = getOnlinePlayers();
            for (Method method : playerManager.getClass().getMethods()) {
                String methodName = method.getName().toLowerCase(java.util.Locale.ROOT);
                if (!methodName.contains("save")) {
                    continue;
                }

                Class<?>[] params = method.getParameterTypes();
                try {
                    method.setAccessible(true);
                    if (params.length == 0) {
                        method.invoke(playerManager);
                        return method.getName() + "()";
                    }
                    if (params.length == 1 && !onlinePlayers.isEmpty()) {
                        boolean invoked = false;
                        for (Object player : onlinePlayers) {
                            if (player != null && params[0].isAssignableFrom(player.getClass())) {
                                method.invoke(playerManager, player);
                                invoked = true;
                            }
                        }
                        if (invoked) {
                            return method.getName() + "(player)";
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            McBackupMod.LOGGER.warn(
                "No compatible player save method found on {}. Save-like methods: {}",
                playerManager.getClass().getName(),
                describeSaveLikeMethods(playerManager)
            );
            return "no-compatible-player-save-method";
        }

        private String describeSaveLikeMethods(Object target) {
            if (target == null) {
                return "<null>";
            }

            List<String> methods = new ArrayList<String>();
            for (Method method : target.getClass().getMethods()) {
                String methodName = method.getName().toLowerCase(java.util.Locale.ROOT);
                if (!methodName.contains("save") && !methodName.contains("write")) {
                    continue;
                }

                StringBuilder builder = new StringBuilder();
                builder.append(method.getName()).append('(');
                Class<?>[] params = method.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (i > 0) {
                        builder.append(',');
                    }
                    builder.append(params[i].getSimpleName());
                }
                builder.append(')');
                methods.add(builder.toString());
            }

            if (methods.isEmpty()) {
                return "<none>";
            }
            Collections.sort(methods);
            return String.join(", ", methods);
        }

        private String invokeServerSaveCompat() {
            for (Method method : server.getClass().getMethods()) {
                if (!method.getName().equals("save")) {
                    continue;
                }

                Class<?>[] params = method.getParameterTypes();
                Object[] args = new Object[params.length];
                boolean supported = true;
                for (int i = 0; i < params.length; i++) {
                    if (params[i] == boolean.class) {
                        args[i] = Boolean.TRUE;
                    } else if (params[i] == int.class) {
                        args[i] = 0;
                    } else {
                        supported = false;
                        break;
                    }
                }

                if (!supported) {
                    continue;
                }

                try {
                    method.invoke(server, args);
                    return method.getName() + describeMethodSignature(method);
                } catch (Exception ignored) {
                }
            }

            McBackupMod.LOGGER.warn("No compatible server save method found on {}", server.getClass().getName());
            return "no-compatible-server-save-method";
        }

        private String invokeWorldSaveCompat(Object world) {
            for (Method method : world.getClass().getMethods()) {
                if (!method.getName().equals("save")) {
                    continue;
                }

                Class<?>[] params = method.getParameterTypes();
                Object[] args = new Object[params.length];
                for (int i = 0; i < params.length; i++) {
                    if (params[i] == boolean.class) {
                        args[i] = Boolean.TRUE;
                    } else if (params[i] == int.class) {
                        args[i] = 0;
                    } else {
                        args[i] = null;
                    }
                }

                try {
                    method.invoke(world, args);
                    return method.getName() + describeMethodSignature(method);
                } catch (Exception ignored) {
                }
            }

            McBackupMod.LOGGER.warn("No compatible world save method found on {}", world.getClass().getName());
            return "no-compatible-world-save-method";
        }

        private String describeMethodSignature(Method method) {
            StringBuilder builder = new StringBuilder();
            builder.append('(');
            Class<?>[] params = method.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(params[i].getSimpleName());
            }
            builder.append(')');
            return builder.toString();
        }

        private void setBooleanFieldIfPresent(Object target, String fieldName, boolean value) {
            try {
                Field field = target.getClass().getField(fieldName);
                if (field.getType() == boolean.class) {
                    field.setBoolean(target, value);
                }
            } catch (Exception ignored) {
            }
        }

        private Object invokeNoArg(Object target, String methodName) {
            if (target == null) {
                return null;
            }
            try {
                Method method = target.getClass().getMethod(methodName);
                return method.invoke(target);
            } catch (Exception ignored) {
                return null;
            }
        }

        private boolean hasNoArgMethod(Object target, String methodName) {
            if (target == null) {
                return false;
            }
            try {
                target.getClass().getMethod(methodName);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }


        public boolean isRunning() {
            return running;
        }

        public boolean isCompleted() {
            return completed;
        }
    }
}
