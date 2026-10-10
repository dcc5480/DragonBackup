package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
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
 * Backups and restores for every loader (through {@link ServerPlatform}):
 * 1. /save-all flush, then /save-off (pause chunk writes)
 * 2. Copy the world to a temporary folder
 * 3. /save-on (the world is live again)
 * 4. Run the backup engine on the copy in a separate process
 * 5. Wait for it and notify players/operators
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
    private static final String RESTORE_STATE_FILE_PREFIX = "dragonbackup_restore_state_";
    private static final String ORPHAN_MANIFEST_FILE_NAME = "orphaned-data.json";
    private static volatile long lastSuccessfulBackupCompletedAtMs = -1L;
    private static volatile long lastSuccessfulBackupWorldTick = -1L;
    private static final double SPACE_WARNING_FRACTION = 0.25;
    private static final long SPACE_WARNING_HEADROOM = 5L * 1024L * 1024L * 1024L;
    private static final List<String> pendingStartupNotifications = new ArrayList<String>();
    private static final long RESTORE_PROGRESS_POLL_INTERVAL_MS = 5000L;
    private static final long RESTORE_PROGRESS_ANNOUNCE_INTERVAL_MS = 60000L;
    private static final String RESTORE_PROGRESS_FILE_PREFIX = "dragonbackup_progress_";
    private static final int SCHEDULED_BACKUP_FAILURE_WARNING_THRESHOLD = 3;
    private static final String SCHEDULED_BACKUP_SKIP_MESSAGE = "§e[DragonBackup] Scheduled backup skipped because another backup is already running. It will try again at the next scheduled time.";
    private static final String SCHEDULED_BACKUP_FAILURE_WARNING = "The last three scheduled backups have failed. Stopping the game or server during a backup will cancel it.";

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
        }, "DragonBackup-Shutdown"));
    }

    /**
     * Start a backup operation.
     * Runs asynchronously to avoid blocking the server.
     */
    public static void startBackup(ServerPlatform server) {
        startBackup(server, null);
    }

    public static synchronized void startBackup(ServerPlatform server, String snapshotName) {
        startBackup(server, snapshotName, null);
    }

    public static synchronized void startBackup(ServerPlatform server, String snapshotName, BackupRequest request) {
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
        currentBackupTask.request = request;
        currentBackupTask.start();
    }

    static synchronized ScheduledBackupStartResult startScheduledBackup(ServerPlatform server) {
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
        currentBackupTask.request = BackupRequest.scheduled();
        currentBackupTask.start();
        return ScheduledBackupStartResult.STARTED;
    }

    private static void broadcastScheduledBackupSkip(ServerPlatform server) {
        queueBroadcastMessage(server, SCHEDULED_BACKUP_SKIP_MESSAGE);
        Log.warn("Scheduled backup skipped because another backup is already running.");
    }

    private static void queueBroadcastMessage(ServerPlatform server, String message) {
        if (server == null || message == null || message.isEmpty()) {
            return;
        }

        try {
            server.execute(() -> {
                try {
                    new AbstractBackupTask(server, null, false)
                        .broadcastMessage(message, DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
                } catch (Exception e) {
                    Log.error("Failed to broadcast scheduler message", e);
                }
            });
        } catch (IllegalStateException e) {
            Log.warn("Server closed before it could broadcast scheduler message: {}", e.getMessage());
        } catch (Exception e) {
            Log.error("Failed to queue scheduler message broadcast", e);
        }
    }

    /**
     * A chunk range backup: saving pauses while only the range's chunks are copied, and the
     * engine stores them as a snapshot that lists the rest of the world as the one before it.
     * Needs the Java engine.
     */
    public static synchronized boolean startChunkBackup(ServerPlatform server, ChunkRestoreRequest range, BackupRequest request) {
        if (isOperationRunning()) {
            return false;
        }
        currentBackupTask = new AbstractBackupTask(server, "Chunk backup", false);
        currentBackupTask.request = request;
        currentBackupTask.chunkRange = range;
        currentBackupTask.start();
        return true;
    }

    /** "blocks x1,z1 to x2,z2 of <folder>, the rest of the world as in snapshot #n", from a manifest's chunk_range. */
    static String describeChunkRange(JsonObject range) {
        try {
            JsonArray from = range.getAsJsonArray("from");
            JsonArray to = range.getAsJsonArray("to");
            JsonElement base = range.get("base_snapshot");
            return "blocks " + from.get(0).getAsInt() * 16 + "," + from.get(1).getAsInt() * 16 + " to "
                + (to.get(0).getAsInt() * 16 + 15) + "," + (to.get(1).getAsInt() * 16 + 15) + " of " + range.get("region_dir").getAsString()
                + (base != null && !base.isJsonNull() ? "; the rest of the world is snapshot #" + base.getAsInt() : "");
        } catch (RuntimeException e) {
            return range.toString();
        }
    }

    public static synchronized boolean startEnvironmentBackup(ServerPlatform server, String snapshotName, BackupRequest request) {
        if (isOperationRunning()) {
            return false;
        }

        currentEnvironmentBackupTask = new EnvironmentBackupTask(server, snapshotName, request);
        currentEnvironmentBackupTask.start();
        return true;
    }

    public static synchronized boolean startAllWorldBackups(ServerPlatform server, String snapshotName, BackupRequest request) {
        if (isOperationRunning()) {
            return false;
        }

        currentAllWorldBackupTask = new AllWorldBackupTask(server, snapshotName, request);
        currentAllWorldBackupTask.start()
        ;
        return true;
    }

    public static synchronized boolean startRestore(ServerPlatform server, int snapshotVersion, Integer environmentSnapshotVersion,
                                                    BackupRequest request) {
        return startRestoreInternal(server, Integer.valueOf(snapshotVersion), environmentSnapshotVersion, request);
    }

    public static synchronized boolean startEnvironmentRestore(ServerPlatform server, int environmentSnapshotVersion, BackupRequest request) {
        return startRestoreInternal(server, null, Integer.valueOf(environmentSnapshotVersion), request);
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

    private static synchronized boolean startRestoreInternal(ServerPlatform server, Integer snapshotVersion, Integer environmentSnapshotVersion,
                                                             BackupRequest request) {
        if (isOperationRunning()) {
            return false;
        }

        currentRestoreTask = new RestoreTask(server, snapshotVersion, environmentSnapshotVersion);
        currentRestoreTask.helper.request = request;
        currentRestoreTask.start();
        return true;
    }

    /**
     * A rectangle of chunks to put back from a world snapshot, leaving the rest of the world
     * as it is now. Corners are block coordinates; dimension is overworld, the_nether,
     * the_end, a dimension id or a region folder (the engine resolves it). force skips the
     * engine's safety checks (chunks saved by a newer Minecraft version, conflicting block
     * ids), for restoring across versions anyway.
     */
    public static final class ChunkRestoreRequest {
        public final int snapshotVersion;
        public final int fromX;
        public final int fromZ;
        public final int toX;
        public final int toZ;
        public final String dimension;
        public final boolean force;

        public ChunkRestoreRequest(int snapshotVersion, int fromX, int fromZ, int toX, int toZ, String dimension, boolean force) {
            this.snapshotVersion = snapshotVersion;
            this.fromX = fromX;
            this.fromZ = fromZ;
            this.toX = toX;
            this.toZ = toZ;
            this.dimension = dimension;
            this.force = force;
        }

        public int chunkCount() {
            return sideX() * sideZ();
        }

        int minChunkX() {
            return Math.min(fromX, toX) >> 4;
        }

        int minChunkZ() {
            return Math.min(fromZ, toZ) >> 4;
        }

        int maxChunkX() {
            return Math.max(fromX, toX) >> 4;
        }

        int maxChunkZ() {
            return Math.max(fromZ, toZ) >> 4;
        }

        /** Chunks along x and z. */
        public int sideX() {
            return Math.abs((toX >> 4) - (fromX >> 4)) + 1;
        }

        public int sideZ() {
            return Math.abs((toZ >> 4) - (fromZ >> 4)) + 1;
        }

        public String describe() {
            return "blocks " + fromX + "," + fromZ + " to " + toX + "," + toZ + " (" + chunkCount() + " chunk"
                + (chunkCount() == 1 ? "" : "s") + ") of " + dimension;
        }

        List<String> engineArguments(Path world, boolean dryRun) {
            List<String> args = new ArrayList<String>(Arrays.asList("restore-chunks", String.valueOf(snapshotVersion),
                world.toAbsolutePath().toString(), "--from", fromX + "," + fromZ, "--to", toX + "," + toZ, "--blocks",
                "--dimension", dimension));
            if (force) {
                args.add("--force");
            }
            if (dryRun) {
                args.add("--dry-run");
            }
            return args;
        }
    }

    /** Outcome of a chunk restore dry run against the live world. */
    public static final class ChunkRestoreCheck {
        /** The engine refused because of a safety check that force overrides. */
        public final boolean refused;
        public final boolean ok;
        public final List<String> messages;

        ChunkRestoreCheck(int exitCode, List<String> messages) {
            this.ok = exitCode == 0;
            this.refused = exitCode == CHUNK_RESTORE_REFUSED_EXIT_CODE;
            this.messages = messages;
        }
    }

    /** Exit code of the engine's restore-chunks when a safety check refuses. */
    static final int CHUNK_RESTORE_REFUSED_EXIT_CODE = 3;

    /**
     * Dry run of a chunk restore against the live world (blocking; run it off the server
     * thread): what it would change, or why the engine refuses.
     */
    public static ChunkRestoreCheck checkChunkRestore(ServerPlatform server, ChunkRestoreRequest request) {
        AbstractBackupTask helper = new AbstractBackupTask(server);
        try {
            Path worldRoot = helper.resolveWorldRoot();
            String worldName = helper.resolveWorldName(worldRoot);
            Path storeDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();
            List<String> output = new ArrayList<String>();
            int exitCode = helper.runEngine(storeDir, request.engineArguments(helper.chunkRestoreTarget(worldRoot), true), output);
            return new ChunkRestoreCheck(exitCode, output);
        } catch (Exception e) {
            Log.error("Chunk restore check failed", e);
            return new ChunkRestoreCheck(1, Collections.singletonList("Error: " + e.getMessage()));
        }
    }

    public static synchronized boolean startChunkRestore(ServerPlatform server, ChunkRestoreRequest request, BackupRequest initiator) {
        if (isOperationRunning()) {
            return false;
        }
        currentRestoreTask = new RestoreTask(server, Integer.valueOf(request.snapshotVersion), null);
        currentRestoreTask.chunks = request;
        currentRestoreTask.helper.request = initiator;
        currentRestoreTask.start();
        return true;
    }

    public static void announceBackupStart(ServerPlatform server) {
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

    public static void onServerStarted(ServerPlatform server) {
        try {
            finalizeDeferredRestoreCleanup(server);
        } catch (Exception e) {
            Log.error("Failed to finalize deferred restore cleanup", e);
        }
    }

    public static void onServerTick(ServerPlatform server) {
        flushPendingStartupNotifications(server);
    }

    /**
     * End of {@code ServerPlatform.shutdown()} (see ServerPlatformMixin): the worlds are
     * saved and closed, so a prepared world restore can be swapped into place. In
     * singleplayer this runs while the client shows the saving screen, and the client
     * then reopens the restored world (SingleplayerRestoreFlow).
     */
    public static void onServerShutdownComplete(ServerPlatform server) {
        boolean singleplayer = DragonBackupWorldSettings.isSingleplayerServer(server);
        boolean swapped = false;
        try {
            swapped = applyDeferredRestoreSwap(server);
        } catch (Exception e) {
            Log.error("Failed to apply deferred restore swap", e);
        } finally {
            if (singleplayer && server.isClient()) {
                SingleplayerRestoreFlow.swapFinished(swapped);
            }
        }
    }

    /**
     * For loaders that disable mods before the worlds are saved (Bukkit: onDisable runs
     * first), so {@link #onServerShutdownComplete} has no place to run: a prepared world
     * restore is swapped by a helper process that starts as the JVM exits and waits for it
     * to end, after the server has saved and closed its worlds.
     */
    public static void onDisabledBeforeWorldsSaved(final ServerPlatform server) {
        try {
            JsonObject state = readRestoreState(server);
            if (state == null || !("prepared".equals(jsonString(state, "status")) || "prepared_chunks".equals(jsonString(state, "status")))) {
                return;
            }
            final Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
            if (restoreSessionRoot == null) {
                Log.warn("A world restore is prepared but its session folder is unknown; it was not applied");
                return;
            }
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    startDetachedWorldRestoreHelper(server, restoreSessionRoot, true);
                }
            }, "DragonBackup-WorldRestoreShutdownHook"));
            Log.info("The prepared world restore will be swapped in after the server process exits");
        } catch (Exception e) {
            Log.error("Failed to arrange the deferred restore swap", e);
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
            completedAt = DragonBackupConfig.load().lastSuccessfulBackupCompletedAtMs;
        }
        if (completedAt <= 0L) {
            return -1L;
        }
        return Math.max(0L, System.currentTimeMillis() - completedAt);
    }

    public static long getTimeSinceLastSuccessfulBackupTicks(ServerPlatform server) {
        long completedTick = DragonBackupWorldSettings.resolve(server).lastSuccessfulBackupWorldTick;
        if (completedTick < 0L) {
            return -1L;
        }

        long currentTick = server.worldTime();
        if (currentTick < completedTick) {
            return -1L;
        }
        return Math.max(0L, currentTick - completedTick);
    }

    public static String getCurrentWorldKey(ServerPlatform server) {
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

    public static List<String> getBackupSpaceWarnings(ServerPlatform server) {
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
            Path storeDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();
            Path gameRoot = probe.resolveGameRoot();
            Path environmentStoreDir = defaultEnvironmentStorePath(storeDir, probe.resolveEnvironmentName(gameRoot));
            Path tempBase = new File(DragonBackupConfig.getTempCopyBase()).toPath();
            boolean firstBackup = !Files.exists(storeDir.resolve("store.db"));
            DragonBackupConfig cfg = DragonBackupConfig.load();
            long worldSize = estimateIncludedSize(
                cfg,
                worldRoot,
                "world",
                storeDir,
                DragonBackupConfig.getWorldPolicyFile(),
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
                DragonBackupConfig.getEnvironmentPolicyFile(),
                Arrays.asList(worldRoot, tempBase, DragonBackupConfig.load().getBackupStoreDir().toPath())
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
            Log.warn("Failed to estimate backup disk space: {}", e.getMessage());
        }

        return warnings;
    }

    public static List<String> getAllWorldBackupSpaceWarnings(ServerPlatform server) {
        List<String> warnings = new ArrayList<String>();
        if (server == null) {
            return warnings;
        }

        try {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            List<WorldBackupTarget> targets = collectWorldBackupTargets(server);
            if (targets.isEmpty()) {
                return warnings;
            }

            long totalWorldSize = 0L;
            long totalStoreRequired = 0L;
            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            Path tempBase = new File(DragonBackupConfig.getTempCopyBase()).toPath();

            for (WorldBackupTarget target : targets) {
                Path storeDir = new File(DragonBackupConfig.getBackupStore(), target.worldName).toPath();
                long worldSize = estimateIncludedSize(
                    cfg,
                    target.worldRoot,
                    "world",
                    storeDir,
                    DragonBackupConfig.getWorldPolicyFile(),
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
            Log.warn("Failed to estimate all-world backup disk space: {}", e.getMessage());
        }

        return warnings;
    }

    public static List<String> getEnvironmentBackupSpaceWarnings(ServerPlatform server) {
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

            DragonBackupConfig cfg = DragonBackupConfig.load();
            String worldName = probe.resolveWorldName(worldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, probe.resolveEnvironmentName(gameRoot));
            long environmentSize = estimateIncludedSize(
                cfg,
                gameRoot,
                "environment",
                environmentStoreDir,
                DragonBackupConfig.getEnvironmentPolicyFile(),
                Arrays.asList(worldRoot, new File(DragonBackupConfig.getTempCopyBase()).toPath(), DragonBackupConfig.load().getBackupStoreDir().toPath())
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
            Log.warn("Failed to estimate environment backup disk space: {}", e.getMessage());
        }

        return warnings;
    }

    private static List<WorldBackupTarget> collectWorldBackupTargets(ServerPlatform server) {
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
                Log.warn("Failed to enumerate saves under {}: {}", savesDir, e.getMessage());
            }
        }

        targets.addAll(byPath.values());
        return targets;
    }

    private static List<WorldBackupTarget> collectAdditionalWorldBackupTargets(ServerPlatform server, Path currentWorldRoot) {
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
                DragonBackupConfig.getTempCopyBase(),
                "dragonbackup_" + timestamp + "_" + System.nanoTime() % 10000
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
            }, "DragonBackup-AllWorldCopyOutput").start();

            boolean finished = copyProcess.waitFor(10, TimeUnit.MINUTES);
            return finished && copyProcess.exitValue() == 0;
        } catch (Exception e) {
            Log.error("Failed to create temp copy for {}", worldRoot, e);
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

    static boolean usesPythonEngine(DragonBackupConfig cfg) {
        return cfg.backupEngine != null && cfg.backupEngine.trim().equalsIgnoreCase("python");
    }

    public static String getEnvironmentIssue() {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        if (!usesPythonEngine(cfg)) {
            return EmbeddedEngine.available() ? null : "The backup engine is missing from the mod jar; reinstall the mod.";
        }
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

            return "DragonBackup Python prerequisites are not configured. Set pythonPath/projectRoot, or enable autoSetupVenv/autoCloneRepo and run /dragonbackup setup.";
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
        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask task = new AbstractBackupTask(null);
        task.engineCommand(cfg);
    }

    /** The world's store, or its environment store. */
    private static Path snapshotStore(AbstractBackupTask probe, boolean environment) throws IOException {
        Path worldRoot = probe.resolveWorldRoot();
        if (!probe.isWorldRoot(worldRoot)) {
            throw new IOException("Failed to resolve live world root");
        }
        Path storeDir = new File(DragonBackupConfig.getBackupStore(), probe.resolveWorldName(worldRoot)).toPath();
        if (environment) {
            storeDir = defaultEnvironmentStorePath(storeDir, probe.resolveEnvironmentName(probe.resolveGameRoot()));
        }
        return storeDir;
    }

    public static List<SnapshotListEntry> listSnapshots(ServerPlatform server, boolean environment) throws IOException, InterruptedException {
        if (server == null) {
            throw new IOException("Failed to resolve server instance");
        }

        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask probe = new AbstractBackupTask(server);
        Path worldRoot = probe.resolveWorldRoot();
        if (!probe.isWorldRoot(worldRoot)) {
            throw new IOException("Failed to resolve live world root");
        }

        Path storeDir = snapshotStore(probe, environment);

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

    public static List<String> pruneOrphanedArtifacts(ServerPlatform server, boolean includeAll) throws IOException, InterruptedException {
        if (server == null) {
            throw new IOException("Failed to resolve server instance");
        }
        if (isOperationRunning()) {
            throw new IOException("Cannot prune orphaned artifacts while a backup or restore operation is in progress");
        }

        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask task = new AbstractBackupTask(server);
        Path worldRoot = task.resolveWorldRoot();
        if (!task.isWorldRoot(worldRoot)) {
            throw new IOException("Failed to resolve live world root");
        }

        String worldName = task.resolveWorldName(worldRoot);
        File storeDir = new File(DragonBackupConfig.getBackupStore(), worldName);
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
        command.add(new File(DragonBackupConfig.getTempCopyBase()).getAbsolutePath());

        return runMaintenanceCommand(command, task.resolvePythonPath(cfg), 5L, "prune orphaned artifacts");
    }

    private static TempCopyQueueSummary advanceTempCopyQueue(AbstractBackupTask task, DragonBackupConfig cfg) throws IOException, InterruptedException {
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
        command.add(new File(DragonBackupConfig.getTempCopyBase()).getAbsolutePath());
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
                entries.add(new SnapshotListEntry(version, createdAt, name, object));
            }
        } catch (Exception e) {
            Log.warn("Failed to parse snapshot list JSON", e);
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
        /** The engine's list --json entry (note, initiated_by, sizes, linked snapshots, chunk_range). */
        public final JsonObject details;

        private SnapshotListEntry(int version, String createdAt, String name, JsonObject details) {
            this.version = version;
            this.createdAt = createdAt;
            this.name = name;
            this.details = details;
        }

        String text(String key) {
            JsonElement value = details.get(key);
            return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? null : value.getAsString();
        }

        Long number(String key) {
            JsonElement value = details.get(key);
            return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? null : Long.valueOf(value.getAsLong());
        }

        JsonObject object(String key) {
            JsonElement value = details.get(key);
            return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
        }
    }

    /** Sets (or with null removes) a snapshot's note: the engine's note command. */
    public static void setNote(ServerPlatform server, boolean environment, int version, String note) throws IOException, InterruptedException {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask probe = new AbstractBackupTask(server);
        Path storeDir = snapshotStore(probe, environment);
        List<String> enginePrefix = probe.engineCommand(cfg);
        if (enginePrefix == null || enginePrefix.isEmpty()) {
            throw new IOException("The backup engine is unavailable");
        }
        List<String> command = new ArrayList<String>(enginePrefix);
        command.add("--store");
        command.add(storeDir.toAbsolutePath().toString());
        command.add("note");
        command.add(String.valueOf(version));
        if (note != null) {
            command.add("--note=" + note);  // one value, even if it starts with "-"
        }
        runStructuredMaintenanceCommand(command, probe.resolvePythonPath(cfg), 5L, "set note");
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

    private static void finalizeDeferredRestoreCleanup(ServerPlatform server) throws IOException {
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
            Log.warn(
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
            Log.warn("Deferred restore cleanup skipped because live world path is missing: {}", liveWorldRoot);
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
        Log.info("Deferred restore cleanup completed for {}", liveWorldRoot);
    }

    /** Swaps a prepared world restore into place; true if it did. */
    private static boolean applyDeferredRestoreSwap(ServerPlatform server) throws IOException {
        JsonObject state = readRestoreState(server);
        if (state == null) {
            return false;
        }

        String status = jsonString(state, "status");
        if ("prepared_external_swap".equals(status) || "prepared_environment_swap".equals(status)) {
            return false;
        }
        if ("prepared_chunks".equals(status)) {
            try {
                return applyPreparedChunkRestore(server);
            } catch (IOException e) {
                JsonObject after = readRestoreState(server);
                if (after != null && "prepared_chunks".equals(jsonString(after, "status"))) {
                    markDeferredRestoreSwapFailed(server, after, e.getMessage());  // never applied later by surprise
                }
                throw e;
            }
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
                moveWithRetries(entry.liveRoot, entry.rollbackRoot);
                moveWithRetries(entry.restoredRoot, entry.liveRoot);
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
            Log.info("Deferred restore swap completed: {} -> {}", rollbackWorldRoot, liveWorldRoot);
            return true;
        } catch (IOException e) {
            markDeferredRestoreSwapFailed(server, state, e.getMessage());
            throw e;
        }
    }

    /**
     * Puts a prepared chunk restore into the closed world: the engine's complete-restore-swap
     * reads the state file, writes the range's chunks and marks it swapped (or swap_failed,
     * reported at the next start).
     */
    private static boolean applyPreparedChunkRestore(ServerPlatform server) throws IOException {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask helper = new AbstractBackupTask(server);
        String output;
        try {
            List<String> command = new ArrayList<String>(helper.engineCommand(cfg));
            command.add("complete-restore-swap");
            command.add("--state-file");
            command.add(getRestoreStatePath(server).toAbsolutePath().normalize().toString());
            output = runStructuredMaintenanceCommand(command, helper.resolvePythonPath(cfg), 30L, "put the chunks back");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while putting the chunks back", e);
        }
        Log.info("Chunk restore: {}", output.trim());
        JsonObject after = readRestoreState(server);
        if (after == null || !"swapped".equals(jsonString(after, "status"))) {
            throw new IOException("The chunk restore did not complete: " + output.trim());
        }
        return true;
    }

    private static boolean startDetachedWorldRestoreHelper(ServerPlatform server, Path restoreSessionRoot, boolean waitForProcessExit) {
        try {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            AbstractBackupTask helper = new AbstractBackupTask(server);
            List<String> enginePrefix = helper.engineCommand(cfg);
            if (enginePrefix == null || enginePrefix.isEmpty()) {
                return false;
            }

            File helperLog = restoreSessionRoot.resolve("world-restore-helper.log").toFile();
            return startDetachedWorldRestoreHelper(
                enginePrefix,
                helper.resolvePythonPath(cfg),
                getRestoreStatePath(server).toAbsolutePath().normalize(),
                helperLog,
                waitForProcessExit
            );
        } catch (Exception e) {
            Log.error("Failed to start deferred world restore helper", e);
            return false;
        }
    }

    private static boolean startDetachedWorldRestoreHelper(
        List<String> enginePrefix,
        String pythonPath,
        Path stateFile,
        File helperLog,
        boolean waitForProcessExit
    ) {
        try {
            List<String> command = new ArrayList<String>();
            command.addAll(enginePrefix);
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
            Log.info("Spawned deferred world restore helper: {}", String.join(" ", command));
            return true;
        } catch (Exception e) {
            Log.error("Failed to start deferred world restore helper", e);
            return false;
        }
    }

    private static void markDeferredRestoreSwapFailed(ServerPlatform server, JsonObject state, String message) {
        if (state == null) {
            return;
        }
        state.addProperty("status", "swap_failed");
        state.addProperty("swap_failed_at", Instant.now().toString());
        state.addProperty("swap_failure_reason", message);
        try {
            writeRestoreState(server, state);
        } catch (IOException writeError) {
            Log.error("Failed to persist deferred restore failure state", writeError);
        }
    }

    private static void notifyDeferredRestoreFailure(ServerPlatform server, JsonObject state) {
        String reason = jsonString(state, "swap_failure_reason");
        enqueueStartupNotification("DragonBackup could not finish the previous restore swap: " + (reason != null ? reason : "unknown error."));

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

    private static void queueFailedDeferredRestore(ServerPlatform server, JsonObject state) throws IOException {
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        queueRestoreArtifactsForDeletion(server, liveWorldRoot, restoreSessionRoot, restoredEnvironmentRoot, "Deferred restore swap failed");
    }

    private static void cleanupRestoreSessionDirectories(ServerPlatform server) throws IOException {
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
                    return name.startsWith("dragonbackup_restore_") || name.startsWith("dragonbackup_env_restore_");
                })
                .forEach(staleDirs::add);
            for (Path staleDir : staleDirs) {
                deleteRecursively(staleDir);
            }
        }
    }

    private static void preserveIgnoredWorldPaths(ServerPlatform server, Path sourceRoot, Path destRoot) throws IOException, InterruptedException {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask helper = new AbstractBackupTask(server);
        List<String> enginePrefix = helper.engineCommand(cfg);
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
        command.add(DragonBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
        command.add("--restore-policy-file");
        command.add(DragonBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());

        List<String> outputLines = runMaintenanceCommand(
            command,
            helper.resolvePythonPath(cfg),
            2,
            "preserve ignored world paths during restore"
        );
        for (String line : outputLines) {
            Log.info("Restore ignored-path preservation: {}", line);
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

    private static JsonObject readRestoreState(ServerPlatform server) throws IOException {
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

    private static void writeRestoreState(ServerPlatform server, JsonObject state) throws IOException {
        Path path = getRestoreStatePath(server);
        Files.createDirectories(path.getParent());
        try (java.io.Writer writer = Files.newBufferedWriter(path)) {
            writer.write(state.toString());
        }
    }

    private static void deleteRestoreState(ServerPlatform server) throws IOException {
        Files.deleteIfExists(getRestoreStatePath(server));
    }

    private static void enqueueStartupNotification(String message) {
        synchronized (pendingStartupNotifications) {
            pendingStartupNotifications.add(message);
        }
    }

    private static void flushPendingStartupNotifications(ServerPlatform server) {
        List<String> messages;
        synchronized (pendingStartupNotifications) {
            if (pendingStartupNotifications.isEmpty()) {
                return;
            }

            if (!DragonBackupPermissions.hasRecipients(server, DragonBackupWorldSettings.shouldNotifyOpsOnly(server))) {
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
        ServerPlatform server,
        Path liveWorldRoot,
        Path restoreSessionRoot,
        Path restoredEnvironmentRoot,
        String reason
    ) throws IOException {
        if (liveWorldRoot == null || restoreSessionRoot == null || !Files.exists(restoreSessionRoot)) {
            return false;
        }

        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask helper = new AbstractBackupTask(server);
        String worldName = helper.resolveWorldName(liveWorldRoot);
        Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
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

    private static Path getRestoreStatePath(ServerPlatform server) {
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
        DragonBackupConfig cfg,
        Path sourceRoot,
        String snapshotKind,
        Path storePath,
        Path policyFile,
        List<Path> excludePaths
    ) throws IOException, InterruptedException {
        AbstractBackupTask task = new AbstractBackupTask(null);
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

    static String formatBytes(long sizeBytes) {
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

    private static Path resolveProjectRootForConfig(DragonBackupConfig cfg) {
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

    private static Path resolveVenvPythonForConfig(DragonBackupConfig cfg, Path projectRoot) {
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
        private final ServerPlatform server;
        private final Integer snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final AbstractBackupTask helper;
        private volatile boolean running = false;
        private long startTime;
        private Path restoreSessionRoot;
        private Path restoredWorldRoot;
        private Path restoredEnvironmentRoot;
        private Path progressFilePath;
        /** Set for a chunk restore: the rest of the prepared world is the world as it is now. */
        ChunkRestoreRequest chunks;

        RestoreTask(ServerPlatform server, Integer snapshotVersion, Integer environmentSnapshotVersion) {
            super("DragonBackup-RestoreTask");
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
                DragonBackupConfig cfg = DragonBackupConfig.load();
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

                if (chunks != null && !usesPythonEngine(cfg)) {
                    runChunkRestoreInPlace(liveWorldRoot);
                    return;
                }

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

                helper.pauseSavingAndWait("restore");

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
                if (chunks != null) {
                    announceRestorePhase("Pre-restore backup complete. Restoring " + chunks.describe() + " from snapshot #"
                        + snapshotVersion + " now...");
                } else if (snapshotVersion != null) {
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
                    restoreSessionRoot = sessionParent.resolve("dragonbackup_env_restore_" + startTime);
                    restoredEnvironmentRoot = restoreSessionRoot.resolve(liveEnvironmentRoot.getFileName().toString());
                    restoredWorldRoot = restoredEnvironmentRoot.resolve(worldRelativePath);
                } else {
                    restoreSessionRoot = helper.resolveRestoreSessionBase().resolve("dragonbackup_restore_" + startTime);
                    restoredWorldRoot = restoreSessionRoot.resolve(liveWorldRoot.getFileName().toString());
                }
                Files.createDirectories(restoreSessionRoot);

                if (restoreEnvironment) {
                    if (!runEnvironmentRestoreProcess(liveWorldRoot, liveEnvironmentRoot, restoredEnvironmentRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    // A world in the environment snapshot (made while a rule let it in) must
                    // not mix with the restored one: the world restore starts from nothing.
                    if (snapshotVersion != null && Files.exists(restoredWorldRoot)) {
                        Log.warn("Environment snapshot #{} holds a copy of the world {}; the world restore replaces it",
                            environmentSnapshotVersion, worldRelativePath);
                        deleteRecursively(restoredWorldRoot);
                    }
                    if (snapshotVersion != null && !runRestoreProcess(liveWorldRoot, restoredWorldRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    List<String> restoredWorldRelpaths = new ArrayList<String>();
                    if (snapshotVersion != null) {
                        restoredWorldRoot = normalizePreparedWorldRoot(restoredWorldRoot, liveWorldRoot);
                        restoredWorldRelpaths = unbundleRestoredWorlds(restoredWorldRoot, restoredEnvironmentRoot);
                    }
                    if (snapshotVersion != null && !verifyPreparedRestoreOutput(restoredWorldRoot, false)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    Path rollbackEnvironmentRoot = liveEnvironmentRoot.getParent() != null
                        ? liveEnvironmentRoot.getParent().resolve(liveEnvironmentRoot.getFileName().toString() + "__dragonbackup_old_" + startTime)
                        : liveEnvironmentRoot.resolveSibling(liveEnvironmentRoot.getFileName().toString() + "__dragonbackup_old_" + startTime);
                    Path rollbackWorldRoot = rollbackEnvironmentRoot.resolve(worldRelativePath);
                    recordPreparedEnvironmentRestoreState(
                        liveWorldRoot,
                        restoredWorldRoot,
                        rollbackWorldRoot,
                        liveEnvironmentRoot,
                        restoredEnvironmentRoot,
                        rollbackEnvironmentRoot,
                        worldRelativePath,
                        snapshotVersion == null,
                        restoredWorldRelpaths
                    );
                    if (!startExternalEnvironmentRestoreHelper()) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                } else {
                    // A chunk restore prepares the world as it is now (the pre-restore
                    // backup just taken) and puts the chunks back into that.
                    Integer rebuild = chunks != null ? preRestoreSnapshotVersion() : snapshotVersion;
                    if (rebuild == null || !runRestoreProcess(liveWorldRoot, restoredWorldRoot, rebuild.intValue())) {
                        if (rebuild == null) {
                            helper.notifyOps("Restore failed: the pre-restore backup's snapshot number is unknown.");
                        }
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    restoredWorldRoot = normalizePreparedWorldRoot(restoredWorldRoot, liveWorldRoot);
                    if (chunks != null && !runChunkRestoreProcess(liveWorldRoot, restoredWorldRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    if (!verifyPreparedRestoreOutput(restoredWorldRoot, false)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    Path rollbackWorldRoot = restoreSessionRoot.resolve("rollback").resolve(liveWorldRoot.getFileName().toString() + "__dragonbackup_old_" + startTime);
                    recordPreparedRestoreState(liveWorldRoot, restoredWorldRoot, rollbackWorldRoot);
                }
                notifyRestorePrepared();
                requestServerShutdown();
            } catch (Exception e) {
                Log.error("Restore task failed with exception", e);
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

        /**
         * A chunk restore with the Java engine: backs up only the range (saving pauses just
         * while its chunks are copied), then puts the snapshot's chunks into the live world's
         * region files once the world has closed (the engine's complete-restore-swap,
         * "prepared_chunks"). Only the range's region files are rewritten, and everything
         * outside the range keeps what was saved up to the shutdown.
         */
        private void runChunkRestoreInPlace(Path liveWorldRoot) throws Exception {
            helper.chunkRange = chunks;
            helper.pauseSavingAndWait("restore");
            boolean copied = helper.createTempWorldCopy();
            helper.enableWorldSaving();
            if (!copied) {
                helper.notifyOps("Restore aborted: could not copy the chunks for the pre-restore backup.");
                return;
            }
            Process preRestoreBackup = helper.spawnBackupProcess(buildCurrentWorldPreRestoreBackupName(), true, false,
                progressFilePath.toAbsolutePath().toString());
            if (preRestoreBackup == null) {
                helper.notifyOps("Restore aborted: failed to start pre-restore backup.");
                return;
            }
            helper.activeBackupProcess = preRestoreBackup;
            int backupExitCode = waitForRestoreProcess(preRestoreBackup, progressFilePath);
            helper.activeBackupProcess = null;
            if (backupExitCode != 0) {
                notifyPreRestoreBackupFailure(backupExitCode);
                return;
            }
            Integer preRestoreVersion = preRestoreSnapshotVersion();
            restoreSessionRoot = helper.resolveRestoreSessionBase().resolve("dragonbackup_restore_" + startTime);
            Files.createDirectories(restoreSessionRoot);
            recordPreparedChunkRestoreState(liveWorldRoot);
            boolean reopen = DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient()
                && DragonBackupConfig.load().reopenWorldAfterRestore;
            announceRestorePhase("Pre-restore backup #" + preRestoreVersion + " of the chunks is done. The world closes now, and "
                + chunks.describe() + " are put back from snapshot #" + snapshotVersion + " while it is closed"
                + (reopen ? "; then it opens again." : "."));
            requestServerShutdown();
        }

        private void recordPreparedChunkRestoreState(Path liveWorldRoot) throws IOException {
            JsonObject state = new JsonObject();
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), helper.resolveWorldName(liveWorldRoot)).toPath()
                .toAbsolutePath().normalize();
            state.addProperty("status", "prepared_chunks");
            state.addProperty("snapshot_version", snapshotVersion);
            state.addProperty("prepared_at", Instant.now().toString());
            state.addProperty("live_world_path", liveWorldRoot.toAbsolutePath().toString());
            state.addProperty("chunk_restore_target", helper.chunkRestoreTarget(liveWorldRoot).toAbsolutePath().toString());
            state.addProperty("store_path", worldStoreDir.toString());
            state.addProperty("rollback_world_path", restoreSessionRoot.resolve("rollback-chunks").toAbsolutePath().toString());
            JsonArray from = new JsonArray();
            from.add(new com.google.gson.JsonPrimitive(chunks.minChunkX()));
            from.add(new com.google.gson.JsonPrimitive(chunks.minChunkZ()));
            JsonArray to = new JsonArray();
            to.add(new com.google.gson.JsonPrimitive(chunks.maxChunkX()));
            to.add(new com.google.gson.JsonPrimitive(chunks.maxChunkZ()));
            state.add("chunks_from", from);
            state.add("chunks_to", to);
            state.addProperty("dimension", chunks.dimension);
            state.addProperty("force", chunks.force);
            state.addProperty("restore_session_root", restoreSessionRoot.toAbsolutePath().toString());
            writeRestoreState(server, state);
        }

        private String buildCurrentWorldPreRestoreBackupName() {
            if (chunks != null) {
                return "Pre-restore chunks " + snapshotVersion;
            }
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
            trackedHelper.request = helper.request;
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
                helper.broadcastMessage("§e[DragonBackup] " + message, DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast restore phase update");
        }

        private boolean runRestoreProcess(Path liveWorldRoot, Path outputPath) {
            return runRestoreProcess(liveWorldRoot, outputPath, snapshotVersion.intValue());
        }

        /** Snapshot written by the pre-restore backup (from its notification file). */
        private Integer preRestoreSnapshotVersion() {
            JsonObject notify = helper.readNotificationFile();
            if (notify == null || !notify.has("latest_snapshot_version") || notify.get("latest_snapshot_version").isJsonNull()) {
                return null;
            }
            return Integer.valueOf(notify.get("latest_snapshot_version").getAsInt());
        }

        /** Puts the requested chunks from the snapshot into the prepared world. */
        private boolean runChunkRestoreProcess(Path liveWorldRoot, Path preparedRoot) {
            try {
                String worldName = helper.resolveWorldName(liveWorldRoot);
                Path storeDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();
                List<String> output = new ArrayList<String>();
                int exitCode = helper.runEngine(storeDir, chunks.engineArguments(preparedRoot, false), output);
                if (exitCode != 0) {
                    String reason = output.isEmpty() ? "exit code " + exitCode : output.get(output.size() - 1);
                    helper.notifyOps("Chunk restore failed: " + reason);
                    return false;
                }
                for (String line : output) {
                    if (line.startsWith("Restored") || line.contains("Warning")) {
                        helper.notifyOps(line.trim());
                    }
                }
                return true;
            } catch (Exception e) {
                Log.error("Failed to run chunk restore process", e);
                helper.notifyOps("Chunk restore failed: " + e.getMessage());
                return false;
            }
        }

        private boolean runRestoreProcess(Path liveWorldRoot, Path outputPath, int version) {
            try {
                DragonBackupConfig cfg = DragonBackupConfig.load();
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("Restore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot);
                Path storeDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();

                List<String> command = new ArrayList<String>();
                command.addAll(enginePrefix);
                command.add("--store");
                command.add(storeDir.toAbsolutePath().toString());
                command.add("restore");
                command.add(String.valueOf(version));
                command.add(outputPath.toAbsolutePath().toString());
                command.add("--progress-file");
                command.add(progressFilePath.toAbsolutePath().toString());

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = helper.resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                Log.info("Spawning restore process: {}", String.join(" ", command));
                Process restoreProcess = pb.start();
                int exitCode = waitForRestoreProcess(restoreProcess, progressFilePath);
                if (exitCode != 0) {
                    helper.notifyOps("Restore failed while rebuilding snapshot #" + version + " (exit code " + exitCode + ").");
                    return false;
                }

                return true;
            } catch (Exception e) {
                Log.error("Failed to run restore process", e);
                helper.notifyOps("Restore failed: " + e.getMessage());
                return false;
            }
        }

        private boolean runEnvironmentRestoreProcess(Path liveWorldRoot, Path liveEnvironmentRoot, Path outputPath) {
            try {
                DragonBackupConfig cfg = DragonBackupConfig.load();
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("Restore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot);
                Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot));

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

                Log.info("Spawning environment restore process: {}", String.join(" ", command));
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
                Log.error("Failed to run environment restore process", e);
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
                            if (DragonBackupConfig.isVerbose()) {
                                Log.info("[backup] {}", line);
                            }
                        }
                    }
                }, "DragonBackup-RestoreOutputReader").start();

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
                Log.error("Restore process interrupted", e);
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
            DragonBackupConfig cfg = DragonBackupConfig.load();
            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();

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

        private int[] querySnapshotCounts(DragonBackupConfig cfg, Path storeDir, int version) throws IOException, InterruptedException {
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
                Log.warn("Could not read progress file {}: {}", progressPath, e.getMessage());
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
                DragonBackupConfig.load().getNotifyDirectory(worldName),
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

        /**
         * A world restored with the environment from a snapshot of several folders (Bukkit's
         * <level>, <level>_nether, ...) comes out as a folder holding them: puts each where
         * it belongs in the restored game folder, replacing any old copy the environment
         * snapshot held. Returns the folders the world restore wrote, relative to the game folder.
         */
        private List<String> unbundleRestoredWorlds(Path restoredWorld, Path restoredEnvironment) throws IOException {
            List<String> relpaths = new ArrayList<String>();
            String name = restoredWorld.getFileName().toString();
            Path nested = restoredWorld.resolve(name);
            if (!helper.isWorldRoot(restoredWorld) && Files.isDirectory(nested) && helper.isWorldRoot(nested)) {
                Path bundle = restoredWorld.resolveSibling(name + ".dragonbackup_bundle");
                moveWithRetries(restoredWorld, bundle);
                try (java.util.stream.Stream<Path> children = Files.list(bundle)) {
                    for (Path child : children.toArray(Path[]::new)) {
                        Path target = restoredWorld.resolveSibling(child.getFileName().toString());
                        if (Files.exists(target)) {
                            Log.warn("Environment snapshot #{} holds a copy of the world folder {}; the world restore replaces it",
                                environmentSnapshotVersion, child.getFileName());
                            deleteRecursively(target);
                        }
                        moveWithRetries(child, target);
                        relpaths.add(restoredEnvironment.relativize(target).toString().replace(File.separatorChar, '/'));
                    }
                }
                Files.deleteIfExists(bundle);
            }
            return relpaths;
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

            Log.warn("Prepared restore world was nested one level too deep; collapsing {} into {}", nestedRoot, preparedRoot);
            try (java.util.stream.Stream<Path> nestedChildren = Files.list(nestedRoot)) {
                for (Path child : nestedChildren.toArray(Path[]::new)) {
                    moveWithRetries(child, preparedRoot.resolve(child.getFileName()));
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
                Log.warn("Failed to queue restore temp directory {} for later cleanup: {}", restoreSessionRoot, e.getMessage());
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
                message.append("\nDragonBackup must wait for the current game process to exit before swapping the restored environment into place safely.");
                message.append("\nIf this is singleplayer, Minecraft should close completely; if it does not, close it manually and the restore will finish after exit.");
            } else if (DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient()) {
                message.append("\nThe world will now close so DragonBackup can swap the restored world into place"
                    + (DragonBackupConfig.load().reopenWorldAfterRestore ? ", then open again." : "."));
            } else {
                message.append("\nThe world/server will now close automatically so DragonBackup can swap the restored world into place safely.");
            }
            message.append("\nAfter the world/server starts again, DragonBackup will remove the preserved old on-disk copy if startup succeeds.");

            helper.runServerTaskSafely(() -> {
                helper.broadcastMultilineMessage("§a[DragonBackup] ✓ ", message.toString(), DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast restore preparation completion");
        }

        private void recordPreparedRestoreState(Path liveWorldRoot, Path restoredRoot, Path rollbackWorldRoot) throws IOException {
            JsonObject state = new JsonObject();
            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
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
            state.addProperty("world_backup_policy_file", DragonBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
            state.addProperty("world_restore_policy_file", DragonBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());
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
            boolean environmentOnlyRestore,
            List<String> restoredWorldRelpaths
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
            JsonArray restoredWorlds = new JsonArray();
            for (String relative : restoredWorldRelpaths) {
                restoredWorlds.add(new com.google.gson.JsonPrimitive(relative));
            }
            state.add("restored_world_relpaths", restoredWorlds);
            state.addProperty("world_backup_policy_file", DragonBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
            state.addProperty("world_restore_policy_file", DragonBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());
            state.addProperty("environment_backup_policy_file", DragonBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString());
            state.addProperty("environment_restore_policy_file",
                DragonBackupConfig.getEnvironmentRestorePolicyFile().toAbsolutePath().toString());
            if (restoreSessionRoot != null) {
                state.addProperty("restore_session_root", restoreSessionRoot.toAbsolutePath().toString());
            }

            JsonArray excludePaths = new JsonArray();
            excludePaths.add(new com.google.gson.JsonPrimitive(worldRelativePath.toString().replace(File.separatorChar, '/')));

            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot)).toAbsolutePath().normalize();
            state.addProperty("store_path", worldStoreDir.toString());
            state.addProperty("environment_store_path", environmentStoreDir.toString());
            Path tempBaseDir = new File(DragonBackupConfig.getTempCopyBase()).toPath().toAbsolutePath().normalize();
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, worldStoreDir);
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, environmentStoreDir);
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, tempBaseDir);
            // Everything environment backups leave out stays as it is, including the other
            // folders of a split world (Bukkit's <level>_nether) and worlds the server has not loaded.
            for (Path excluded : helper.environmentExcludePaths(liveWorldRoot)) {
                addRelativeExcludePath(excludePaths, liveEnvironmentRoot, excluded);
            }
            state.add("environment_preserve_exclude_relpaths", excludePaths);
            writeRestoreState(server, state);
        }

        private static boolean containsString(JsonArray values, String value) {
            for (com.google.gson.JsonElement element : values) {
                if (value.equals(element.getAsString())) {
                    return true;
                }
            }
            return false;
        }

        private void addRelativeExcludePath(JsonArray values, Path root, Path candidate) {
            try {
                Path relative = root.toAbsolutePath().normalize().relativize(candidate.toAbsolutePath().normalize());
                if (!relative.toString().startsWith("..")) {
                    String value = relative.toString().replace(File.separatorChar, '/');
                    if (!value.isEmpty() && !containsString(values, value)) {
                        values.add(new com.google.gson.JsonPrimitive(value));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private boolean startExternalEnvironmentRestoreHelper() {
            try {
                DragonBackupConfig cfg = DragonBackupConfig.load();
                List<String> enginePrefix = helper.engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("Restore failed: no usable Python executable found for deferred environment swap.");
                    return false;
                }

                long pid = currentProcessId();
                if (pid <= 0L) {
                    helper.notifyOps("Restore failed: could not determine the current process ID for deferred environment swap.");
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
                Log.info("Spawned deferred environment restore helper: {}", String.join(" ", command));
                return true;
            } catch (Exception e) {
                Log.error("Failed to start deferred environment restore helper", e);
                helper.notifyOps("Restore failed: could not start the deferred environment restore helper.");
                return false;
            }
        }

        private void requestServerShutdown() {
            helper.runServerTaskSafely(() -> {
                if (environmentSnapshotVersion != null) {
                    if (DragonBackupWorldSettings.isSingleplayerServer(server) && invokeClientShutdown()) {
                        Log.info("Requested full client shutdown for deferred environment restore");
                        return;
                    }
                    if (requestServerStop()) {
                        Log.info("Requested process shutdown for deferred environment restore");
                        if (DragonBackupWorldSettings.isSingleplayerServer(server)) {
                            helper.notifyOps("Environment restore is waiting for the Minecraft process to exit. If the client stays open, close it manually.");
                        }
                        return;
                    }
                    Log.error("Could not find a compatible shutdown method for deferred environment restore");
                    helper.notifyOps("Restore failed: could not request shutdown for the environment restore.");
                    helper.enableWorldSaving();
                    return;
                }
                if (DragonBackupWorldSettings.isSingleplayerServer(server) && restoreSessionRoot != null && server.isClient()) {
                    // World-only restore: back to the title screen; the swap runs when the
                    // integrated server has finished shutting down, and the world reopens.
                    String worldFolder = liveWorldFolderName();
                    if (server.requestLeaveToTitle(worldFolder, DragonBackupConfig.load().reopenWorldAfterRestore)) {
                        Log.info("Requested leaving world {} to the title screen for the restore swap", worldFolder);
                        return;
                    }
                }
                if (requestServerStop()) {
                    Log.info("Requested server shutdown for deferred restore swap");
                    return;
                }
                if (DragonBackupWorldSettings.isSingleplayerServer(server)) {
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
                                Log.info("Requested full client shutdown fallback for deferred restore swap");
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
                Log.warn("Could not find a compatible server shutdown method for deferred restore; waiting for manual shutdown");
                helper.notifyOps("Restore is still prepared, but DragonBackup could not close the server automatically.");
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
                }, "DragonBackup-WorldRestoreShutdownHook");
            } catch (Exception e) {
                Log.error("Failed to prepare deferred world restore helper", e);
                return null;
            }
        }

        /** Folder name of the world being restored (its saves/ directory entry), or null. */
        private String liveWorldFolderName() {
            try {
                JsonObject state = readRestoreState(server);
                Path live = state == null ? null : pathFromJson(state, "live_world_path");
                return live == null || live.getFileName() == null ? null : live.getFileName().toString();
            } catch (Exception e) {
                Log.warn("Could not read the restore state for the world folder name", e);
                return null;
            }
        }

        private boolean invokeClientShutdown() {
            try {
                return server.isClient() && server.requestClientExit();
            } catch (Throwable t) {
                Log.error("Failed to request client shutdown", t);
                return false;
            }
        }

        private long currentProcessId() {
            return currentProcessIdStatic();
        }

        private boolean requestServerStop() {
            try {
                return server.requestServerStop();
            } catch (Throwable t) {
                Log.error("Failed to request server stop", t);
                return false;
            }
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
        private final ServerPlatform server;
        private final String snapshotName;
        private final BackupRequest request;
        private final long startTimeMillis;
        private volatile boolean running = false;

        private AllWorldBackupTask(ServerPlatform server, String snapshotName, BackupRequest request) {
            super("DragonBackup-AllWorldBackupTask");
            this.server = server;
            this.snapshotName = snapshotName;
            this.request = request;
            this.startTimeMillis = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            AbstractBackupTask helper = new AbstractBackupTask(server);
            helper.request = request;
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
                        try {
                            helper.pauseSavingAndWait("all-world backup");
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
                Log.error("All-world backup task failed", e);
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
        private final ServerPlatform server;
        private final String snapshotName;
        private final BackupRequest request;
        private final long startTimeMillis;
        private volatile boolean running = false;

        private EnvironmentBackupTask(ServerPlatform server, String snapshotName, BackupRequest request) {
            super("DragonBackup-EnvironmentBackupTask");
            this.server = server;
            this.snapshotName = snapshotName;
            this.request = request;
            this.startTimeMillis = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            AbstractBackupTask helper = new AbstractBackupTask(server);
            helper.request = request;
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
                Log.error("Environment backup task failed", e);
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

    /** Attempts made by the retrying file helpers; the waits add up to about 5 s. */
    private static final int FILE_ATTEMPTS = 10;

    /**
     * Deletes a tree, retrying: on Windows antivirus, indexing or sync tools briefly hold
     * files open, and on macOS Finder can write a new .DS_Store into a folder being deleted.
     */
    private static void deleteRecursively(Path root) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < FILE_ATTEMPTS; attempt++) {
            if (root == null || !Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try {
                deleteTreeOnce(root);
                return;
            } catch (IOException e) {
                last = e;
                pauseBeforeRetry(attempt, e);
            }
        }
        throw last;
    }

    private static void deleteTreeOnce(Path root) throws IOException {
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
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Renames a file or folder, retrying while another program holds a file in it open (Windows). */
    private static void moveWithRetries(Path from, Path to) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < FILE_ATTEMPTS; attempt++) {
            try {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (java.nio.file.NoSuchFileException e) {
                throw e;
            } catch (IOException e) {
                last = e;
                pauseBeforeRetry(attempt, e);
            }
        }
        throw last;
    }

    private static void pauseBeforeRetry(int attempt, IOException cause) throws IOException {
        try {
            Thread.sleep(100L * (attempt + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw cause;
        }
    }

    static class AbstractBackupTask extends Thread {
        private static final String ENVIRONMENT_WARNING = "Warning: environment: ";
        /** How long a backup or restore waits for the world save before it gives up. */
        static final long SAVE_OFF_TIMEOUT_MINUTES = 10;

        private final ServerPlatform server;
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
        private List<Path> extraWorldRoots = Collections.emptyList();
        private long startTime;
        /** Who asked for this backup and their note (null: not recorded). */
        BackupRequest request;
        /** A chunk range backup: only these chunks are copied and backed up. */
        ChunkRestoreRequest chunkRange;
        /** The range's region folder in the live world, found when the chunks are copied. */
        private ChunkCopier.Location chunkLocation;

        public AbstractBackupTask(ServerPlatform server) {
            this(server, null);
        }

        public AbstractBackupTask(ServerPlatform server, String defaultSnapshotName) {
            this(server, defaultSnapshotName, false);
        }

        public AbstractBackupTask(ServerPlatform server, String defaultSnapshotName, boolean scheduledBackup) {
            super("DragonBackup-BackupTask");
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
                DragonBackupConfig cfg = DragonBackupConfig.load();
                TempCopyQueueSummary tempCopyQueueSummary = advanceTempCopyQueue(this, cfg);
                announceTempCopyQueueSummary(tempCopyQueueSummary);
                announceStart();

                // Step 1: Save-off on the server thread (flush and pause writes)
                pauseSavingAndWait("backup");

                // Step 2: Create temp world copy while saves are paused
                if (!createTempWorldCopy()) {
                    // Re-enable saving before aborting
                    enableWorldSaving();
                    notifyFailure("Failed to create temp world copy");
                    return;
                }

                // Step 3: Save-on (resume writes) - world is live again
                enableWorldSaving();

                // Step 4: Run the backup engine on the temp copy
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
                Log.error("Backup task failed with exception", e);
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
                    Log.warn("Failed to resume world saving during shutdown: {}", e.getMessage());
                }
            }
        }

        private void enableWorldSaving() {
            CompletableFuture<Void> saveOn = new CompletableFuture<>();
            server.execute(() -> {
                try {
                    server.resumeSaving();
                    savePaused = false;
                    Log.info("World saving resumed (save-on)");
                } catch (Exception e) {
                    Log.error("Error during save-on", e);
                } finally {
                    saveOn.complete(null);
                }
            });
            try {
                saveOn.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                Log.error("Timeout waiting for save-on to complete", e);
            }
        }

        /** Runs a copy command; logs its output on failure when {@code logFailure}. */
        private boolean runCopyCommand(List<String> command, boolean logFailure) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process copyProcess = pb.start();
            StringBuilder copyOutput = new StringBuilder();
            // Drain output so the copy process doesn't block
            Thread reader = new Thread(() -> {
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
            }, "DragonBackup-CopyOutputReader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = copyProcess.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                copyProcess.destroyForcibly();
            }
            if (finished && copyProcess.exitValue() == 0) {
                return true;
            }
            if (logFailure) {
                Log.error("World copy failed (finished={}, exitCode={})", finished, finished ? copyProcess.exitValue() : "timeout");
                synchronized (copyOutput) {
                    if (copyOutput.length() > 0) {
                        Log.error("World copy output: {}", copyOutput.toString().trim());
                    }
                }
            }
            return false;
        }

        /** The server's further world folders, other than the main one (empty for most loaders). */
        /**
         * Folder a chunk restore works in: the world folder, or for a world kept in several
         * folders (Bukkit before 26.1) the folder holding them, as the snapshot bundles them.
         */
        Path chunkRestoreTarget(Path worldRoot) {
            return additionalWorldRoots(worldRoot).isEmpty() ? worldRoot : worldRoot.getParent();
        }

        /** Runs an engine command on a store and collects its output lines; returns the exit code. */
        int runEngine(Path storeDir, List<String> arguments, List<String> output) throws IOException, InterruptedException {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            List<String> enginePrefix = engineCommand(cfg);
            if (enginePrefix == null || enginePrefix.isEmpty()) {
                output.add("Error: the backup engine is unavailable");
                return 1;
            }
            List<String> command = new ArrayList<String>(enginePrefix);
            command.add("--store");
            command.add(storeDir.toAbsolutePath().toString());
            command.addAll(arguments);
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            String pythonPath = resolvePythonPath(cfg);
            if (pythonPath != null && !pythonPath.isEmpty()) {
                pb.environment().put("PYTHONPATH", pythonPath);
            }
            Log.info("Running engine: {}", String.join(" ", command));
            Process process = pb.start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null; ) {
                    output.add(line);
                    Log.info("[engine] {}", line);
                }
            }
            return process.waitFor();
        }

        private List<Path> additionalWorldRoots(Path worldRoot) {
            List<Path> out = new ArrayList<Path>();
            Path main = worldRoot.toAbsolutePath().normalize();
            for (Path root : server.additionalWorldRoots()) {
                Path normalized = root.toAbsolutePath().normalize();
                if (!normalized.equals(main) && !out.contains(normalized) && Files.isDirectory(normalized)) {
                    out.add(normalized);
                }
            }
            return out;
        }

        /**
         * Copies a folder's contents with a system command. Copy-on-write clones (APFS,
         * Btrfs, XFS) take well under a second and no extra space, which keeps saving paused
         * only briefly; a plain copy is the fallback (other filesystems, Windows, or a temp
         * folder on another drive).
         */
        private boolean copyTree(Path sourceDir, Path dest) throws IOException, InterruptedException {
            String source = sourceDir.toAbsolutePath().toString();
            String target = dest.toAbsolutePath().toString();
            String os = System.getProperty("os.name").toLowerCase();
            List<List<String>> attempts = new ArrayList<>();
            if (os.contains("win")) {
                attempts.add(Arrays.asList("xcopy", source + "\\*", target, "/I", "/E", "/Y", "/H", "/Q"));
            } else {
                if (os.contains("mac")) {
                    attempts.add(Arrays.asList("cp", "-c", "-a", source + "/.", target));
                } else {
                    attempts.add(Arrays.asList("cp", "-a", "--reflink=auto", source + "/.", target));
                }
                attempts.add(Arrays.asList("cp", "-a", source + "/.", target));
            }
            for (int i = 0; i < attempts.size(); i++) {
                boolean last = i == attempts.size() - 1;
                if (runCopyCommand(attempts.get(i), last)) {
                    return true;
                }
                if (!last) {
                    Log.info("Fast world copy unavailable here, using a plain copy");
                }
            }
            return false;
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
                    DragonBackupConfig.getTempCopyBase(),
                    "dragonbackup_" + timestamp + "_" + System.nanoTime() % 10000
                );
                tempCopySessionPath = tempSessionDir.getAbsolutePath();

                if (chunkRange != null) {
                    // Only the range's chunks, at their store paths.
                    List<Path> roots = new ArrayList<Path>();
                    roots.add(worldRoot);
                    roots.addAll(additionalWorldRoots(worldRoot));
                    chunkLocation = ChunkCopier.locate(roots, chunkRange.dimension);
                    File chunkDir = new File(tempSessionDir, "chunks");
                    tempCopyPath = chunkDir.getAbsolutePath();
                    chunkDir.mkdirs();
                    long copyStart = System.nanoTime();
                    int copied = ChunkCopier.copy(chunkLocation, chunkRange.minChunkX(), chunkRange.minChunkZ(), chunkRange.maxChunkX(),
                        chunkRange.maxChunkZ(), chunkDir.toPath());
                    Log.info("Copied {} chunk(s) of {} in {} ms", copied, chunkLocation.storeKey, (System.nanoTime() - copyStart) / 1_000_000);
                    return true;
                }

                // Servers that split one world across folders (Bukkit: world, world_nether,
                // ...) copy every folder into a bundle named after each; the engine backs
                // the bundle up as one snapshot and a restore puts each folder back.
                extraWorldRoots = additionalWorldRoots(worldRoot);
                File tempCopyDir = extraWorldRoots.isEmpty() ? new File(tempSessionDir, backupWorldName)
                        : new File(tempSessionDir, "worlds");
                tempCopyPath = tempCopyDir.getAbsolutePath();
                tempSessionDir.mkdirs();
                tempCopyDir.mkdirs();

                long copyStart = System.nanoTime();
                if (extraWorldRoots.isEmpty()) {
                    Log.info("Preparing temp world copy from {} to {}", worldRoot.toAbsolutePath(), tempCopyPath);
                    if (!copyTree(worldRoot, tempCopyDir.toPath())) {
                        return false;
                    }
                } else {
                    List<Path> roots = new ArrayList<Path>();
                    roots.add(worldRoot);
                    roots.addAll(extraWorldRoots);
                    for (Path root : roots) {
                        Path dest = tempCopyDir.toPath().resolve(root.getFileName().toString());
                        Log.info("Preparing temp world copy from {} to {}", root.toAbsolutePath(), dest);
                        Files.createDirectories(dest);
                        if (!copyTree(root, dest)) {
                            return false;
                        }
                    }
                }
                Log.info("World copy took {} ms", (System.nanoTime() - copyStart) / 1_000_000);

                logWorldFlushDiagnostics("temp-copy-ready", extraWorldRoots.isEmpty() ? tempCopyDir.toPath()
                        : tempCopyDir.toPath().resolve(worldRoot.getFileName().toString()));
                Log.info("Temp world copy created at: {}", tempCopyPath);
                return true;

            } catch (Exception e) {
                Log.error("Failed to create temp world copy", e);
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
                    DragonBackupConfig.load().getNotifyDirectory(worldName),
                    "dragonbackup_notify_" + startTime + ".json"
                ).getAbsolutePath();

                DragonBackupConfig cfg = DragonBackupConfig.load();
                List<String> enginePrefix = engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    Log.error("The backup engine is unavailable");
                    return null;
                }

                File worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName);
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir.toPath(), environmentName);
                List<String> command = new ArrayList<String>();
                command.addAll(enginePrefix);
                command.add("mod-backup-environment");
                command.add("--environment-path");
                command.add(gameRoot.toAbsolutePath().toString());
                command.add("--store-path");
                command.add(environmentStoreDir.toAbsolutePath().toString());
                command.add("--environment-name");
                command.add(environmentName);
                command.add("--environment-policy-file");
                command.add(DragonBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString());
                // The server's own world folders (whatever level-name says), and DragonBackup's
                // store and temporary copies wherever they are configured.
                for (Path excluded : environmentExcludePaths(worldRoot)) {
                    command.add("--exclude-path");
                    command.add(excluded.toString());
                }
                command.add("--project-root");
                command.add(resolveProjectRoot(cfg).toAbsolutePath().toString());
                command.add("--mod-loader");
                command.add(server.loaderName());
                command.add("--mod-version");
                command.add(server.modVersion());
                command.add("--mod-minecraft-version");
                command.add(server.minecraftVersion());
                if (snapshotName != null && !snapshotName.isEmpty()) {
                    command.add("--name");
                    command.add(snapshotName);
                }
                if (request != null) {
                    command.addAll(request.engineArguments());
                }
                command.add(forceValidate || cfg.validate ? "--validate" : "--no-validate");
                command.add("--diff-threshold");
                command.add(String.valueOf(DragonBackupConfig.load().diffThreshold));
                command.add("--notify-failure-path");
                command.add(notifyPath);
                if (DragonBackupConfig.isVerbose()) {
                    command.add("--verbose");
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                Log.info("Spawning environment backup process: {}", String.join(" ", command));
                return pb.start();
            } catch (Exception e) {
                Log.error("Failed to spawn environment backup process", e);
                return null;
            }
        }

        /** Directories environment backups leave out: world folders, the backup store, temporary copies. */
        List<Path> environmentExcludePaths(Path worldRoot) {
            java.util.LinkedHashSet<Path> paths = new java.util.LinkedHashSet<Path>();
            if (worldRoot != null) {
                paths.add(worldRoot.toAbsolutePath().normalize());
            }
            for (Path root : server.additionalWorldRoots()) {
                paths.add(root.toAbsolutePath().normalize());
            }
            for (Path root : server.worldFoldersToExcludeFromEnvironment()) {
                paths.add(root.toAbsolutePath().normalize());
            }
            paths.add(new File(DragonBackupConfig.getBackupStore()).toPath().toAbsolutePath().normalize());
            paths.add(new File(DragonBackupConfig.getTempCopyBase()).toPath().toAbsolutePath().normalize());
            return new ArrayList<Path>(paths);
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
                    DragonBackupConfig.load().getNotifyDirectory(worldName),
                    "dragonbackup_notify_" + startTime + ".json"
                ).getAbsolutePath();

                DragonBackupConfig cfg = DragonBackupConfig.load();
                List<String> enginePrefix = engineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    Log.error("The backup engine is unavailable");
                    return null;
                }

                List<String> command = new ArrayList<>();
                command.addAll(enginePrefix);
                command.add("mod-backup");
                command.add("--world-path");
                command.add(worldRoot.toAbsolutePath().toString());
                for (Path extra : extraWorldRoots) {
                    command.add("--additional-world-path");
                    command.add(extra.toString());
                }
                command.add("--store-path");
                File storeDir = new File(DragonBackupConfig.getBackupStore(), worldName);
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
                if (request != null) {
                    command.addAll(request.engineArguments());
                }
                command.add("--policy-file");
                command.add(DragonBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
                command.add("--project-root");
                command.add(resolveProjectRoot(cfg).toAbsolutePath().toString());
                command.add("--mod-loader");
                command.add(server.loaderName());
                command.add("--mod-version");
                command.add(server.modVersion());
                command.add("--mod-minecraft-version");
                command.add(server.minecraftVersion());
                if (chunkRange != null && chunkLocation != null) {
                    command.add("--from=" + chunkRange.minChunkX() + "," + chunkRange.minChunkZ());
                    command.add("--to=" + chunkRange.maxChunkX() + "," + chunkRange.maxChunkZ());
                    command.add("--dimension");
                    command.add(chunkLocation.storeKey);
                    includeEnvironment = false;
                }
                if (includeEnvironment) {
                    command.add("--environment-path");
                    command.add(gameRoot.toAbsolutePath().toString());
                    command.add("--environment-name");
                    command.add(environmentName);
                    command.add("--environment-policy-file");
                    command.add(DragonBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString());
                    // Every world folder the server uses (including ones not loaded right
                    // now), DragonBackup's store and its temporary copies.
                    for (Path excluded : environmentExcludePaths(worldRoot)) {
                        command.add("--exclude-path");
                        command.add(excluded.toString());
                    }
                }

                if (forceValidate || cfg.validate) {
                    command.add("--validate");
                } else {
                    command.add("--no-validate");
                }

                if (DragonBackupConfig.isVerbose()) {
                    command.add("--verbose");
                }

                command.add("--diff-threshold");
                command.add(String.valueOf(DragonBackupConfig.load().diffThreshold));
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

                Log.info("Spawning backup process: {}", String.join(" ", command));
                return pb.start();

            } catch (Exception e) {
                Log.error("Failed to spawn backup process", e);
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

        /** The command prefix that runs the configured backup engine's CLI, or null. */
        private List<String> engineCommand(DragonBackupConfig cfg) throws IOException, InterruptedException {
            if (!usesPythonEngine(cfg)) {
                return EmbeddedEngine.command(DragonBackupConfig.getPolicyDirectory(), cfg.backupThreads);
            }
            String python = resolvePythonExecutable(cfg);
            if (python == null || python.isEmpty()) {
                return null;
            }
            return Arrays.asList(python, "-m", "dragonbackup");
        }

        private String resolvePythonExecutable(DragonBackupConfig cfg) throws IOException, InterruptedException {
            if (!cfg.autoSetupVenv) {
                return cfg.pythonExecutable;
            }

            Path venvDir = resolveVenvDirectory(cfg);
            Path venvPython = resolveVenvPython(venvDir);
            if (!Files.exists(venvPython)) {
                Log.info("Bootstrapping DragonBackup virtual environment at {}", venvDir);
                bootstrapVenv(cfg, venvDir, venvPython);
            }
            return venvPython.toAbsolutePath().toString();
        }

        private String resolvePythonPath(DragonBackupConfig cfg) {
            if (!usesPythonEngine(cfg)) {
                return null;
            }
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

        private Path resolveVenvDirectory(DragonBackupConfig cfg) {
            if (cfg.venvPath != null && !cfg.venvPath.isEmpty()) {
                Path configured = Paths.get(cfg.venvPath);
                if (configured.isAbsolute()) {
                    return configured;
                }
                return Paths.get(System.getProperty("user.dir")).resolve(configured).normalize();
            }

            return resolveProjectRoot(cfg).resolve(".venv");
        }

        private Path resolveProjectRoot(DragonBackupConfig cfg) {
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

        private void bootstrapVenv(DragonBackupConfig cfg, Path venvDir, Path venvPython) throws IOException, InterruptedException {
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

        private void ensureProjectRootAvailable(DragonBackupConfig cfg) throws IOException, InterruptedException {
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
                        Log.info("[venv:{}] {}", description, scanner.nextLine());
                    }
                }
            }, "DragonBackup-Venv-" + description.replace(' ', '-')).start();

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
                List<String> environmentWarnings = Collections.synchronizedList(new ArrayList<String>());
                Thread reader = new Thread(() -> {
                    try (Scanner scanner = new Scanner(process.getInputStream())) {
                        while (scanner.hasNextLine()) {
                            String line = scanner.nextLine();
                            if (line.startsWith(ENVIRONMENT_WARNING)) {
                                environmentWarnings.add(line.substring(ENVIRONMENT_WARNING.length()));
                            }
                            if (DragonBackupConfig.isVerbose()) {
                                Log.info("[backup] {}", line);
                            }
                        }
                    }
                }, "DragonBackup-OutputReader");
                reader.start();

                int exitCode = process.waitFor();
                reader.join(5000);
                notifyEnvironmentWarnings(environmentWarnings);
                return exitCode;

            } catch (InterruptedException e) {
                Log.error("Backup process interrupted", e);
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                return -1;
            }
        }

        /**
         * Shows operators what the engine found in the environment: an old world or a large
         * archive left in the server folder is backed up too, unless an ignore rule leaves it
         * out. The engine reports each one once, when it first appears.
         */
        private void notifyEnvironmentWarnings(List<String> warnings) {
            List<String> copy;
            synchronized (warnings) {
                copy = new ArrayList<String>(warnings);
            }
            if (copy.isEmpty()) {
                return;
            }
            runServerTaskSafely(() -> {
                for (String warning : copy) {
                    broadcastMessage("§e[DragonBackup] Environment: " + warning, true);
                }
            }, "broadcast environment warnings");
        }

        private void handleBackupResult(int exitCode) {
            long duration = (System.currentTimeMillis() - startTime) / 1000;

            switch (exitCode) {
                case 0:
                    // Success (a chunk range backup does not count as a backup of the world)
                    if (chunkRange == null) {
                        recordSuccessfulBackup();
                    }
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
                broadcastMultilineMessage("§a[DragonBackup] ✓ ", message, DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup success");

            Log.info("Backup succeeded in {} seconds", durationSeconds);
        }

        private void recordSuccessfulBackup() {
            long completedAt = System.currentTimeMillis();
            long worldTick = server.worldTime();

            lastSuccessfulBackupCompletedAtMs = completedAt;
            lastSuccessfulBackupWorldTick = worldTick;
            DragonBackupWorldSettings.update(server, worldSettings -> {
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
                Log.warn("Could not read failure notification file: {}", e.getMessage());
            }

            String message = "Backup validation FAILED";
            if (reason != null) {
                message += ": " + reason;
            }
            notifyOps(message);

            if (copyPath != null) {
                final String path = copyPath;
                Log.error("Backup copy preserved for troubleshooting at: {}", path);
                notifyOps("Temp copy preserved at: " + path);
            }

            recordScheduledBackupFailureIfNeeded();
        }

        private void notifyFailure(String reason) {
            notifyOps("Backup failed: " + reason);
            //Keep temp copy for analysis
            Log.error("Backup failed: {}", reason);
            recordScheduledBackupFailureIfNeeded();
        }

        private void recordScheduledBackupFailureIfNeeded() {
            if (!scheduledBackup) {
                return;
            }

            final int[] failureCount = new int[] {0};
            DragonBackupWorldSettings.update(server, worldSettings -> {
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
                DragonBackupConfig.load().getNotifyDirectory(worldName),
                "dragonbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();

            try (FileReader reader = new FileReader(notifyPath)) {
                return new JsonParser().parse(reader).getAsJsonObject();
            } catch (Exception e) {
                Log.warn("Could not read notification file {}: {}", notifyPath, e.getMessage());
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
            if (chunkRange != null) {
                message.append(String.format("Chunk backup #%s of %s complete (%d seconds).", version, chunkRange.describe(), durationSeconds));
                message.append("\nCopied: ").append(sourceSize).append(". Added: ").append(addedSize)
                    .append(". Store total: ").append(totalStoreSize).append('.');
                return message.toString();
            }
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
                broadcastMessage(chatMessage, DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup warning");
        }

        private void announceTempCopyQueueSummary(TempCopyQueueSummary summary) {
            if (summary == null || !summary.hasChanges()) {
                return;
            }
            runServerTaskSafely(() -> {
                boolean opsOnly = DragonBackupWorldSettings.shouldNotifyOpsOnly(server);
                for (String message : summary.toMessages()) {
                    broadcastMessage("§e[DragonBackup] " + message, opsOnly);
                }
            }, "broadcast temp copy queue summary");
        }

        private void announceStart() {
            runServerTaskSafely(() -> {
                broadcastMessage("§a[DragonBackup] Starting backup...", DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup start");
        }

        private String formatNotificationMessage(String message) {
            if (message == null) {
                return "§e[DragonBackup]";
            }
            if (message.startsWith("§")) {
                return message.length() >= 2
                    ? message.substring(0, 2) + "[DragonBackup] " + message.substring(2)
                    : "§e[DragonBackup] " + message;
            }

            String normalized = message.toLowerCase(java.util.Locale.ROOT);
            if (normalized.contains("failed") || normalized.contains("aborted") || normalized.contains("error")) {
                return "§c[DragonBackup] ⚠ " + message;
            }
            if (normalized.startsWith("starting ") || normalized.contains(" complete") || normalized.startsWith("restore of ")) {
                return "§a[DragonBackup] " + message;
            }
            return "§e[DragonBackup] " + message;
        }

        private void runServerTaskSafely(Runnable action, String description) {
            try {
                server.execute(() -> {
                    try {
                        action.run();
                    } catch (Exception e) {
                        Log.error("Failed to {}", description, e);
                    }
                });
            } catch (IllegalStateException e) {
                Log.warn("Server closed before it could {}: {}", description, e.getMessage());
            } catch (Exception e) {
                Log.error("Failed to queue task to {}", description, e);
            }
        }

        private void broadcastMessage(String message, boolean opsOnly) {
            DragonBackupPermissions.broadcast(server, message, opsOnly);
        }

        /** The world folder the server reports; never guessed from folder names. */
        private Path resolveWorldRoot() {
            Path root = server.worldRoot();
            return root == null ? null : root.toAbsolutePath().normalize();
        }

        private void waitForSaveFlushToSettle() {
            try {
                TimeUnit.MILLISECONDS.sleep(350L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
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

            Log.info(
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
            return server.gameRoot().toAbsolutePath().normalize();
        }

        private Path resolveRestoreSessionBase() {
            Path base = new File(DragonBackupConfig.getTempCopyBase()).toPath().resolve("restore-sessions").toAbsolutePath().normalize();
            try {
                Files.createDirectories(base);
            } catch (IOException e) {
                Log.warn("Failed to create restore session base {}: {}", base, e.getMessage());
            }
            return base;
        }

        /** Flush players, level data and all chunks to disk, then disable autosave (server thread). */
        /**
         * Flushes the world and pauses saving on the server thread, and waits for that. A
         * full save of a large world can take minutes; if it never finishes, the save-on a
         * caller queues on failure still runs after it, so saving is never left paused.
         */
        void pauseSavingAndWait(String purpose) throws Exception {
            CompletableFuture<Void> saveOff = new CompletableFuture<Void>();
            server.execute(() -> {
                try {
                    pauseWorldSaving();
                    savePaused = true;
                    Log.info("World saving paused (save-off) for {}", purpose);
                    saveOff.complete(null);
                } catch (Throwable e) {
                    Log.error("Error during save-off for " + purpose, e);
                    saveOff.completeExceptionally(e);
                }
            });
            try {
                saveOff.get(SAVE_OFF_TIMEOUT_MINUTES, TimeUnit.MINUTES);
            } catch (java.util.concurrent.TimeoutException e) {
                throw new IOException("the world save did not finish within " + SAVE_OFF_TIMEOUT_MINUTES + " minutes");
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                throw new IOException("the world could not be saved: " + cause, cause);
            }
        }

        private void pauseWorldSaving() throws Exception {
            Path worldRoot = resolveWorldRoot();
            logWorldFlushDiagnostics("before-save-off", worldRoot);
            server.flushAndPauseSaving();
            logWorldFlushDiagnostics("after-save-off", worldRoot);
        }


        public boolean isRunning() {
            return running;
        }

        public boolean isCompleted() {
            return completed;
        }
    }
}
