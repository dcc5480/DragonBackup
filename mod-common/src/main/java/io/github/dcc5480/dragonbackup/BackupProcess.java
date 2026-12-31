package io.github.dcc5480.dragonbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.dcc5480.dragonbackup.platform.ServerPlatform;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    /** Restore sessions beside a world on a drive the temp-copy base is not on (see worldRestoreSessionBase). */
    static final String WORLD_SIDE_SESSIONS = ".dragonbackup-restore-sessions";
    private static final String ORPHAN_MANIFEST_FILE_NAME = "orphaned-data.json";
    /** The folders a restore replaced, in the deletion queue (core's Orphans.PRE_RESTORE). */
    private static final String PRE_RESTORE_CATEGORY = "pre-restore";
    private static final double SPACE_WARNING_FRACTION = 0.25;
    private static final long SPACE_WARNING_HEADROOM = 5L * 1024L * 1024L * 1024L;
    /** A temp copy that failed with less than this left on its disk failed because the disk is full. */
    private static final long LOW_SPACE = 64L * 1024L * 1024L;
    private static final List<String> pendingStartupNotifications = new ArrayList<String>();
    /** The store location notice is among pendingStartupNotifications (see queueStoreLocationNotice). */
    private static boolean storeLocationNoticePending;
    private static final String PROGRESS_FILE_PREFIX = "dragonbackup_progress_";
    private static final int SCHEDULED_BACKUP_FAILURE_WARNING_THRESHOLD = 3;
    private static final String SCHEDULED_BACKUP_SKIP_MESSAGE = "§e[DragonBackup] Scheduled backup skipped because another backup is already running. It will try again at the next scheduled time.";
    private static final String SCHEDULED_BACKUP_FAILURE_WARNING = "The last three scheduled backups failed: /dragonbackup problems shows why.";

    private static final String REPAIR_BACKUP_NAME = "Repair after damage";
    private static final long REPAIR_AGAIN_AFTER_MS = 3_600_000L;
    /** When a backup last started by itself because the store's check found damage. */
    private static volatile long lastRepairStartedMs;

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
        if ((currentRestoreTask != null && currentRestoreTask.isRunning()) || StoreMove.isRunning()) {
            return ScheduledBackupStartResult.BLOCKED;
        }

        currentBackupTask = new AbstractBackupTask(server, "Scheduled backup", true);
        currentBackupTask.request = BackupRequest.scheduled();
        currentBackupTask.start();
        return ScheduledBackupStartResult.STARTED;
    }

    private static void broadcastScheduledBackupSkip(ServerPlatform server) {
        if (!DragonBackupConfig.load().quietScheduledBackups) {
            queueBroadcastMessage(server, SCHEDULED_BACKUP_SKIP_MESSAGE);
        }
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
     */
    public static synchronized boolean startChunkBackup(ServerPlatform server, ChunkRestoreRequest range, BackupRequest request) {
        if (isOperationRunning()) {
            return false;
        }
        currentBackupTask = new AbstractBackupTask(server, "Chunk backup", false);
        currentBackupTask.problemKind = RecentProblems.CHUNK_BACKUP;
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

    /**
     * Why a restore that would replace a world folder that is a symbolic link (or junction)
     * is not started, or null. Its swap would move aside, and in time delete, the folder the
     * link leads to, outside the game folder, and a link someone else made (in a world or
     * pack of theirs) could choose that folder: only with linkedWorlds "on", and never
     * together with the game folder, whose swap would put a real folder in the link's place
     * (docs/what-is-backed-up.md, "Symbolic links"). A chunk restore rewrites region files
     * where the game does, and is not refused.
     */
    static String linkedWorldRefusal(ServerPlatform server, boolean world, boolean environment) {
        if (!world) {
            return null;
        }
        AbstractBackupTask helper = new AbstractBackupTask(server);
        Path root = helper.resolveWorldRoot();
        if (root == null) {
            return null;
        }
        List<Path> roots = new ArrayList<Path>();
        roots.add(root);
        roots.addAll(helper.additionalWorldRoots(root));
        for (Path folder : roots) {
            Path target = linkTarget(folder);
            if (target == null) {
                continue;
            }
            String what = "The world folder " + folder.getFileName() + " is a link to " + target;
            if (environment) {
                return what + ". Restore the world and the game folder one at a time: restoring the game folder would put a"
                    + " folder of its own in the link's place.";
            }
            if (!"on".equals(DragonBackupConfig.load().linkedWorldsMode())) {
                return what + ", so a restore would replace that folder, outside the game folder. If you made that link"
                    + " yourself, set linkedWorlds to \"on\" in " + configFileShown(server)
                    + ", then restart the game (or server) and ask again.";
            }
        }
        return null;
    }

    /**
     * Why a backup of a world whose folder (or one of its folders) is a symbolic link or
     * junction is not made, or null: a link that came with a world or pack from someone else
     * could lead anywhere, such as a folder of theirs to fill the store with. Backed up
     * through it with linkedWorlds "backup" or "on".
     */
    static String linkedWorldBackupRefusal(ServerPlatform server, List<Path> roots) {
        if (!"off".equals(DragonBackupConfig.load().linkedWorldsMode())) {
            return null;
        }
        for (Path folder : roots) {
            Path target = linkTarget(folder);
            if (target != null) {
                return "The world folder " + folder.getFileName() + " is a link to " + target + ", which is backed up only"
                    + " when allowed. If you made that link yourself, set linkedWorlds to \"backup\" (backups only) or \"on\""
                    + " (restores too) in " + configFileShown(server) + ", then restart the game (or server).";
            }
        }
        return null;
    }

    /** The config file, as from the game folder when it is in it. */
    private static Path configFileShown(ServerPlatform server) {
        Path gameRoot = server.gameRoot().toAbsolutePath().normalize();
        Path configFile = DragonBackupConfig.getConfigFile().toAbsolutePath().normalize();
        return configFile.startsWith(gameRoot) ? gameRoot.relativize(configFile) : configFile;
    }

    /** Where a folder that is a symbolic link (or a Windows junction) leads, or null for a folder of its own. */
    static Path linkTarget(Path folder) {
        try {
            java.nio.file.attribute.BasicFileAttributes attrs = Files.readAttributes(folder,
                java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            Path parent = folder.toAbsolutePath().getParent();
            if (attrs.isSymbolicLink()) {
                return Files.isDirectory(folder) ? folder.toRealPath() : null;
            }
            // A junction (Java calls it "other"); so are OneDrive's folders, which lead nowhere else.
            if (attrs.isOther() && attrs.isDirectory() && parent != null) {
                Path real = folder.toRealPath();
                return real.equals(parent.toRealPath().resolve(folder.getFileName().toString())) ? null : real;
            }
            return null;
        } catch (IOException e) {
            return null;
        }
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

        /** The whole chunks the range covers, as blocks (the corners rounded out to chunk borders). */
        public String describe() {
            return "blocks " + (minChunkX() * 16) + "," + (minChunkZ() * 16) + " to " + (maxChunkX() * 16 + 15) + ","
                + (maxChunkZ() * 16 + 15) + " (" + chunkCount() + " chunk" + (chunkCount() == 1 ? "" : "s") + ") of " + dimension;
        }

        /** How the corners were rounded out to whole chunks, or null if they lie on chunk borders. */
        public String roundingNote() {
            if (Math.min(fromX, toX) == minChunkX() * 16 && Math.min(fromZ, toZ) == minChunkZ() * 16
                && Math.max(fromX, toX) == maxChunkX() * 16 + 15 && Math.max(fromZ, toZ) == maxChunkZ() * 16 + 15) {
                return null;
            }
            return "Ranges are whole chunks: the corners " + fromX + "," + fromZ + " and " + toX + "," + toZ
                + " round out to the chunk borders around them.";
        }

        List<String> engineArguments(Path world, boolean dryRun) {
            List<String> args = new ArrayList<String>(Arrays.asList("restore-chunks", String.valueOf(snapshotVersion),
                world.toAbsolutePath().toString(), "--from", fromX + "," + fromZ, "--to", toX + "," + toZ, "--blocks",
                "--dimension", dimension));
            if (force) {
                args.add("--force");
                args.add("--keep-free=0");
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
        return isBackupRunning() || isRestoreRunning() || StoreMove.isRunning();
    }

    public static void onServerStarted(ServerPlatform server) {
        DragonBackupCommands.forgetPendingConfirmations();
        BackupScheduler.onServerStarted();
        try {
            WorldOpenLock.take(server);
        } catch (RuntimeException e) {
            Log.warn("Could not record that the world is open: {}", e.getMessage());
        }
        try {
            finalizeDeferredRestoreCleanup(server);
        } catch (Exception e) {
            Log.error("Failed to finalize deferred restore cleanup", e);
        }
        try {
            DragonBackupConfig.load();  // creates the shared rule files
            DragonBackupConfig.ensureWorldRuleFiles(server.worldRoot());
        } catch (Exception e) {
            Log.warn("Could not create the world's rule files: {}", e.getMessage());
        }
        try {
            StoreMove.onServerStarted(server, BackupProcess::enqueueStartupNotification);
        } catch (Exception e) {
            Log.warn("Could not check whether the backups need moving: {}", e.getMessage());
        }
        try {
            queueStoreLocationNotice(server);
        } catch (Exception e) {
            Log.warn("Could not check where backups are kept: {}", e.getMessage());
        }
    }

    /** A prepared restore waits for its swap (its state file says so). */
    static boolean restorePending(ServerPlatform server) {
        try {
            Path path = getRestoreStatePath(server);
            if (!Files.isRegularFile(path)) {
                return false;
            }
            JsonObject state = new JsonParser().parse(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).getAsJsonObject();
            String status = state.has("status") ? state.get("status").getAsString() : "";
            return status.startsWith("prepared") || status.equals("swapping");
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Once per game folder, while backups are kept inside it: a launcher's "Delete Pack" or
     * a reinstall deletes the whole folder, backups included. Marked shown once someone has
     * received it.
     */
    private static void queueStoreLocationNotice(ServerPlatform server) {
        DragonBackupConfig config = DragonBackupConfig.load();
        Path gameRoot = server.gameRoot().toAbsolutePath().normalize();
        Path store = config.getBackupStoreDir().toPath().toAbsolutePath().normalize();
        if (config.storeLocationNoticeShown || !store.startsWith(gameRoot)) {
            return;
        }
        Path configFile = DragonBackupConfig.getConfigFile().toAbsolutePath().normalize();
        String configName = configFile.startsWith(gameRoot) ? gameRoot.relativize(configFile).toString() : configFile.toString();
        synchronized (pendingStartupNotifications) {
            if (storeLocationNoticePending) {
                return;
            }
            storeLocationNoticePending = true;
            pendingStartupNotifications.add(storeLocationNotice(gameRoot.relativize(store).toString(), configName));
        }
    }

    /** What to change when the engine ran out of memory, given engineMemoryMB. */
    static String outOfMemoryMessage(int engineMemoryMb) {
        return "The backup ran out of memory" + (engineMemoryMb > 0
            ? " (engineMemoryMB is " + engineMemoryMb + "). Raise engineMemoryMB in Dragon Backup's settings, or set it to 0 for "
                + "Java's default (a quarter of this computer's memory)."
            : " (Java's default limit, a quarter of this computer's memory). Set engineMemoryMB in Dragon Backup's settings "
                + "higher, such as 4096.") + " Fewer backupThreads also needs less.";
    }

    static String storeLocationNotice(String store, String configFile) {
        return "Backups are kept in " + store + ", inside this game folder: a launcher that deletes or reinstalls "
            + "the pack deletes them too. To keep them apart, set backupStore in " + configFile
            + " to a folder outside it. (Shown once.)";
    }

    public static void onServerTick(ServerPlatform server) {
        flushPendingStartupNotifications(server);
        RecentProblems.onServerTick(server);
    }

    /**
     * End of {@code ServerPlatform.shutdown()} (see ServerPlatformMixin): the worlds are
     * saved and closed, so a prepared world restore can be swapped into place, and the client
     * then reopens the restored world (SingleplayerRestoreFlow).
     *
     * <p>When a singleplayer restore closed the world, the swap runs on a thread of its own and
     * this returns at once: the game draws nothing until the integrated server's thread has
     * ended, so on the server thread the swap would leave the game's frozen saving screen up
     * for its whole length. Nothing opens the world before {@link SingleplayerRestoreFlow#swapFinished}
     * (the restore screen stays up, without buttons), the worlds are already saved and closed,
     * and the engine records each step of the swap in the restore state, so a game closed
     * meanwhile has the swap finished at its next start, as one closed during it on the server
     * thread would.
     */
    public static void onServerShutdownComplete(ServerPlatform server) {
        onServerStopping(server);  // if the server never said it was stopping (a crash)
        WorldOpenLock.release();
        boolean client = DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient();
        if (client && SingleplayerRestoreFlow.waiting()) {
            final long stopped = System.currentTimeMillis();
            SingleplayerRestoreFlow.swapping();  // before the game, no longer waiting, draws the restore screen
            Thread swap = new Thread(() -> {
                try {
                    finishAfterShutdown(server, true);
                } catch (RuntimeException | Error e) {
                    Log.error("The restore swap failed", e);
                    SingleplayerRestoreFlow.swapFinished(false);  // else the restore screen would stay up
                }
                Log.info("The restore swap after the world closed took {} ms", System.currentTimeMillis() - stopped);
            }, "DragonBackup-RestoreSwap");
            swap.setDaemon(true);
            swap.start();
            return;
        }
        finishAfterShutdown(server, client);
    }

    /** The server that is closing its worlds, or has: no backup may pause its saving any more. */
    private static volatile java.lang.ref.WeakReference<ServerPlatform> stopping = new java.lang.ref.WeakReference<ServerPlatform>(null);
    /** The operations that paused saving, or are about to, until they resume it. */
    private static final Set<AbstractBackupTask> SAVING_PAUSED = Collections.synchronizedSet(new java.util.LinkedHashSet<AbstractBackupTask>());

    /**
     * Server thread, before the worlds are saved and closed. A backup still copying the world
     * is cancelled: the game's last save would change files under the copy, which would then
     * hold some from before it and some from after. Saving is resumed right here, since tasks
     * queued for the server thread no longer run, and Minecraft before 1.16 (and Bukkit) saves
     * no chunks at the close while saving is off. A backup past its copy is left to finish.
     */
    public static void onServerStopping(ServerPlatform server) {
        if (server == null) {
            return;
        }
        stopping = new java.lang.ref.WeakReference<ServerPlatform>(server);
        List<AbstractBackupTask> tasks;
        synchronized (SAVING_PAUSED) {
            tasks = new ArrayList<AbstractBackupTask>(SAVING_PAUSED);
            SAVING_PAUSED.clear();
        }
        for (AbstractBackupTask task : tasks) {
            if (task.server == server) {
                task.worldClosing();
            }
        }
    }

    private static void finishAfterShutdown(ServerPlatform server, boolean client) {
        cancelRestoreNotReady(server);
        boolean swapped = false;
        boolean later = false;
        try {
            swapped = applyDeferredRestoreSwap(server, true);
        } catch (Exception e) {
            later = swapLater(server, client);
            if (!later) {
                Log.error("Failed to apply deferred restore swap", e);
            }
        } finally {
            if (client && !later) {
                SingleplayerRestoreFlow.swapFinished(swapped);
            }
            AbstractBackupTask last = currentBackupTask;
            if (last != null && last.server == server && !last.isRunning()) {
                currentBackupTask = null;  // it would keep the closed world in memory
            }
        }
    }

    private static String closing(ServerPlatform server) {
        return DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient() ? "the world closing" : "the server stopping";
    }

    /**
     * The world closed (or the server stopped) while a restore was still being prepared:
     * nothing was swapped yet, so the restore is cancelled and its engine stopped, rather than
     * prepared once the world is gone and swapped in, unasked, when it next closes. A restore
     * prepared just before is given a moment to record that, and is swapped in as usual. The
     * cancel is recorded in the restore state ("cancelled"), told at the next start.
     */
    private static void cancelRestoreNotReady(ServerPlatform server) {
        RestoreTask restore = currentRestoreTask;
        if (restore == null || restore.helper.server != server || !restore.isRunning()) {
            return;  // one onServerStopping cancelled may have ended by now: it recorded that itself
        }
        restore.helper.canceller.cancelForClose(closing(server));
        try {
            restore.join(TimeUnit.SECONDS.toMillis(30));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        recordCancelledByClose(restore);  // it may still be ending
    }

    /**
     * Records in the restore state that the world closing cancelled this restore, once. The restore
     * does so as it ends, which can be before the worlds are closed or after, and
     * cancelRestoreNotReady for one that takes long to end.
     */
    private static synchronized void recordCancelledByClose(RestoreTask restore) {
        if (!restore.helper.canceller.closing() || restore.closeRecorded) {
            return;
        }
        restore.closeRecorded = true;
        ServerPlatform server = restore.helper.server;
        Log.warn("The world closed before the restore was ready: the restore is cancelled");
        try {
            if (readRestoreState(server) == null) {
                boolean client = DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient();
                JsonObject state = new JsonObject();
                state.addProperty("status", "cancelled");
                state.addProperty("cancelled_at", Instant.now().toString());
                state.addProperty("cancelled_because", client ? "the world closed" : "the server stopped");
                Path world = restore.helper.resolveWorldRoot();
                if (world != null) {
                    state.addProperty("live_world_path", world.toString());
                }
                writeRestoreState(server, state);
            }
        } catch (IOException | RuntimeException e) {
            Log.warn("Could not record that the restore was cancelled: {}", e.getMessage());
        }
    }

    /**
     * After the engine left a world restore prepared because Windows found the world still in
     * use (see ModCommands.deferred): it is swapped once the game lets go of the world, by a
     * helper after the server process exits. In singleplayer it is tried again for a few
     * seconds, as the game may only be about to let go; then the game closes, which lets go
     * of everything, and the helper swaps it in after that (closeToFinishRestore). False if
     * the restore is not waiting.
     */
    private static boolean swapLater(final ServerPlatform server, boolean client) {
        JsonObject state = preparedRestore(server);
        if (state == null) {
            return false;
        }
        final Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
        if (client) {
            Thread retry = new Thread(() -> {
                boolean swapped = false;
                for (int attempt = 1; attempt <= SWAP_RETRIES && !swapped; attempt++) {
                    try {
                        Thread.sleep(2000L);
                        swapped = applyDeferredRestoreSwap(server, true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        if (preparedRestore(server) == null) {
                            Log.error("Failed to apply deferred restore swap", e);
                            break;
                        }
                    }
                }
                if (swapped || preparedRestore(server) == null || !closeToFinishRestore(server, restoreSessionRoot)) {
                    SingleplayerRestoreFlow.swapFinished(swapped);
                }
            }, "DragonBackup-RestoreSwap");
            retry.setDaemon(true);
            retry.start();
            Log.info("The world is still in use; the restored world is swapped in as soon as the game lets go of it");
            return true;
        }
        if (restoreSessionRoot == null) {
            return false;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> swapAtExit(server, restoreSessionRoot),
            "DragonBackup-WorldRestoreShutdownHook"));
        Log.info("The world is still in use; the restored world will be swapped in after the server process exits");
        return true;
    }

    private static final int SWAP_RETRIES = 3;
    // One short line each: the game's message screen does not wrap. Why, and whether it worked,
    // is in the log and in what the next start says.
    static final String CLOSING_TO_FINISH = "Minecraft closes in a moment to finish the restore";
    static final String CLOSE_TO_FINISH = "Close Minecraft to finish the restore";

    /**
     * Singleplayer, when Windows still finds the world in use after the tries: closes the game,
     * and a helper started as it exits swaps the restored world in once it has (as for a
     * server, or a game folder restore). The restore screen says so first, and asks the
     * player to close the game if it cannot be closed from here. False if the helper could
     * not be arranged (the swap then counts as failed, the restore left prepared).
     */
    private static boolean closeToFinishRestore(ServerPlatform server, final Path restoreSessionRoot) {
        if (restoreSessionRoot == null) {
            return false;
        }
        Log.warn("The world is still in use after {} tries; closing the game to finish the restore", SWAP_RETRIES);
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> swapAtExit(server, restoreSessionRoot),
                "DragonBackup-WorldRestoreShutdownHook"));
        } catch (IllegalStateException e) {
            return false;  // the game is exiting already
        }
        try {
            JsonObject state = preparedRestore(server);
            if (state != null) {
                state.addProperty("closed_to_finish", Instant.now().toString());  // for what the next start says
                writeRestoreState(server, state);
            }
        } catch (IOException e) {
            Log.warn("Could not note in the restore state that the game closes to finish it: {}", e.getMessage());
        }
        SingleplayerRestoreFlow.closing(CLOSING_TO_FINISH);
        boolean closing = false;
        try {
            Thread.sleep(5000L);  // time to read it
            closing = server.requestClientExit();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            Log.error("Could not close the game to finish the restore", t);
        }
        if (!closing) {
            SingleplayerRestoreFlow.closing(CLOSE_TO_FINISH);
        }
        return true;
    }

    /** The restore state if a world restore is prepared (not yet swapped), else null. */
    private static JsonObject preparedRestore(ServerPlatform server) {
        try {
            JsonObject state = readRestoreState(server);
            return state != null && "prepared".equals(jsonString(state, "status")) ? state : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * For loaders that disable mods before the worlds are saved (Bukkit: onDisable runs
     * first), so {@link #onServerShutdownComplete} has no place to run: a prepared world
     * restore is swapped by a helper process that starts as the JVM exits, after the server
     * has saved and closed its worlds (swapAtExit).
     */
    public static void onDisabledBeforeWorldsSaved(final ServerPlatform server) {
        onServerStopping(server);
        cancelRestoreNotReady(server);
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
                    swapAtExit(server, restoreSessionRoot);
                }
            }, "DragonBackup-WorldRestoreShutdownHook"));
            Log.info(staysForTheSwap(server) ? "The prepared world restore is swapped in once the server has saved its worlds; the server's process ends after that"
                : "The prepared world restore will be swapped in after the server process exits");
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
        if (StoreMove.isRunning()) {
            return "backup store move";
        }
        return null;
    }

    /** The running backup or restore as /dragonbackup cancel sees it. */
    public static final class Running {
        public final String label;
        public final boolean restore;
        /** The Dragon Backup level starting it needs (a scheduled backup: setting the schedule). */
        public final int level;
        private final Canceller canceller;

        private Running(String label, boolean restore, int level, Canceller canceller) {
            this.label = label;
            this.restore = restore;
            this.level = level;
            this.canceller = canceller;
        }

        /** Cancels it on behalf of {@code by}: null when it is being cancelled, otherwise why it cannot be. */
        public String cancel(String by) {
            return canceller.cancel(by);
        }
    }

    /** The running backup or restore, or null. */
    public static Running running() {
        RestoreTask restore = currentRestoreTask;
        if (restore != null && restore.isRunning()) {
            return restore.chunks != null
                ? new Running("chunk restore", true, DragonBackupPermissions.CHUNK_RESTORE, restore.helper.canceller)
                : new Running("restore", true, DragonBackupPermissions.RESTORE, restore.helper.canceller);
        }
        AllWorldBackupTask all = currentAllWorldBackupTask;
        if (all != null && all.isRunning()) {
            return new Running("all-world backup", false, DragonBackupPermissions.BACKUP, all.canceller);
        }
        EnvironmentBackupTask environment = currentEnvironmentBackupTask;
        if (environment != null && environment.isRunning()) {
            return new Running("game folder backup", false, DragonBackupPermissions.BACKUP, environment.canceller);
        }
        AbstractBackupTask task = currentBackupTask;
        if (task != null && task.isRunning()) {
            if (task.chunkRange != null) {
                return new Running("chunk backup", false, DragonBackupPermissions.CHUNK_BACKUP, task.canceller);
            }
            return task.scheduledBackup ? new Running("scheduled backup", false, DragonBackupPermissions.CHUNK_RESTORE, task.canceller)
                : new Running("backup", false, DragonBackupPermissions.BACKUP, task.canceller);
        }
        return null;
    }

    /**
     * Cancelling one operation: /dragonbackup cancel stops the engine or copy process it runs
     * (and any it would start next), and the operation ends as after a failure, but saying
     * only who cancelled it. A stopped backup leaves no snapshot, and the next backup reuses
     * what it had stored. A restore can be cancelled until it is prepared; after that the
     * world is closing for the swap.
     */
    static final class Canceller {
        private String by;
        private boolean committed;
        private Process current;

        synchronized String cancel(String who) {
            if (committed) {
                return "The restore is ready and the world is closing to put it in place; it can no longer be cancelled.";
            }
            if (by != null) {
                return "It is already being cancelled.";
            }
            by = who;
            stop(current);
            return null;
        }

        private boolean closing;

        /** Cancels because the world is closing; false if it was committed or cancelled before. */
        synchronized boolean cancelForClose(String why) {
            if (cancel(why) != null) {
                return false;
            }
            closing = true;
            return true;
        }

        /** Cancelled because the world closed. */
        synchronized boolean closing() {
            return closing;
        }

        /** The process the operation now waits for (stopped at once if it was cancelled). */
        synchronized Process track(Process process) {
            current = process;
            if (by != null) {
                stop(process);
            }
            return process;
        }

        /** The restore is prepared and can no longer be cancelled; false if it was cancelled first. */
        synchronized boolean commit() {
            if (by != null) {
                return false;
            }
            committed = true;
            return true;
        }

        synchronized boolean cancelled() {
            return by != null;
        }

        synchronized boolean committed() {
            return committed;
        }

        private boolean halted;

        /** Stops the running copy for a reason other than a cancel (too little space left). */
        synchronized void halt() {
            halted = true;
            stop(current);
        }

        /** Cancelled, or halted. */
        synchronized boolean stopping() {
            return by != null || halted;
        }

        synchronized void clearHalt() {
            halted = false;
        }

        synchronized String by() {
            return by;
        }

        private static void stop(final Process process) {
            if (process == null || !process.isAlive()) {
                return;
            }
            process.destroy();
            Thread force = new Thread(() -> {
                try {
                    if (!process.waitFor(10, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    process.destroyForcibly();
                }
            }, "DragonBackup-Cancel");
            force.setDaemon(true);
            force.start();
        }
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
            // Asked every tick (the schedule): the last world's key, without looking at the disk again.
            Path root = server.worldRoot();
            Object[] last = lastWorldKey;
            if (root != null && last != null && root.equals(last[0])) {
                return (String) last[1];
            }
            AbstractBackupTask probe = new AbstractBackupTask(server);
            Path worldRoot = probe.resolveWorldRoot();
            if (!probe.isWorldRoot(worldRoot)) {
                return null;
            }
            String key = probe.resolveWorldName(worldRoot);
            lastWorldKey = new Object[] {root, key};
            return key;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static volatile Object[] lastWorldKey;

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

            long environmentSize = !cfg.backupGameFolder ? 0L : estimateIncludedSize(
                cfg,
                gameRoot,
                "environment",
                environmentStoreDir,
                DragonBackupConfig.getEnvironmentPolicyFile(),
                Arrays.asList(worldRoot, tempBase, DragonBackupConfig.load().getBackupStoreDir().toPath())
            );
            boolean firstEnvironmentBackup = cfg.backupGameFolder && !Files.exists(environmentStoreDir.resolve("store.db"));

            long worldTempRequired = worldSize;
            long environmentTempRequired = environmentSize;
            long worldStoreRequired = firstBackup ? worldSize : 0L;
            long environmentStoreRequired = firstEnvironmentBackup ? environmentSize : 0L;
            if (firstBackup || firstEnvironmentBackup) {
                warnings.add(
                    "The first backup may add up to " + formatBytes(worldStoreRequired + environmentStoreRequired)
                        + " to the backups, and needs " + formatBytes(worldTempRequired + environmentTempRequired)
                        + " more for temporary copies while it runs."
                );
            }

            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            requirements.add(new SpaceRequirement(tempBase, worldTempRequired, "temporary world copy"));
            requirements.add(new SpaceRequirement(tempBase, environmentTempRequired, "temporary game folder copy"));
            requirements.add(new SpaceRequirement(storeDir, worldStoreRequired, "world backups"));
            requirements.add(new SpaceRequirement(environmentStoreDir, environmentStoreRequired, "game folder backups"));

            warnings.addAll(buildGroupedSpaceWarnings(requirements));

            if (!firstBackup) {
                long storeFree = findUsableSpace(storeDir);
                if (storeFree > 0L && storeFree < SPACE_WARNING_HEADROOM) {
                    warnings.add("Low disk space: " + formatBytes(storeFree) + " free where the world's backups are kept.");
                }
            }
            if (!firstEnvironmentBackup) {
                long environmentStoreFree = findUsableSpace(environmentStoreDir);
                if (environmentStoreFree > 0L && environmentStoreFree < SPACE_WARNING_HEADROOM) {
                    warnings.add("Low disk space: " + formatBytes(environmentStoreFree) + " free where the game folder backups are kept.");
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
                requirements.add(new SpaceRequirement(storeDir, storeRequired, "backups of " + target.worldName));
            }

            if (totalWorldSize <= 0L) {
                return warnings;
            }

            warnings.add(
                "Backing up every world may add up to " + formatBytes(totalStoreRequired)
                    + " to the backups, and needs up to " + formatBytes(totalWorldSize) + " more for temporary copies while it runs."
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
                "The game folder holds " + formatBytes(environmentSize) + " to back up; this may add up to "
                    + formatBytes(storeRequired) + " to the backups."
            );

            List<SpaceRequirement> requirements = new ArrayList<SpaceRequirement>();
            requirements.add(new SpaceRequirement(environmentStoreDir, storeRequired, "game folder backups"));
            warnings.addAll(buildGroupedSpaceWarnings(requirements));
        } catch (Exception e) {
            Log.warn("Failed to estimate game folder backup disk space: {}", e.getMessage());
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
        List<Path> previousExtraRoots = helper.extraWorldRoots;
        String previousCarried = helper.carriedPath;
        long previousCopyStart = helper.copyStartedAtMs;

        helper.liveWorldRoot = target.worldRoot;
        helper.backupWorldName = target.worldName;
        helper.tempCopyPath = null;
        helper.tempCopySessionPath = null;
        helper.startTime = System.currentTimeMillis();
        helper.extraWorldRoots = Collections.emptyList();  // this world's copy is whole: nothing of the world before it
        helper.carriedPath = null;
        helper.copyStartedAtMs = 0L;

        try {
            if (!prepareTempWorldCopy(helper, target.worldRoot, target.worldName)) {
                return StandaloneBackupResult.failed(target.worldName, helper.tempCopyFailure, false);
            }

            Process backupProcess = helper.spawnBackupProcess(snapshotName, forceValidate, includeEnvironment);
            if (backupProcess == null) {
                return StandaloneBackupResult.failed(target.worldName, "the backup engine could not start", false);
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
            if (helper.canceller.cancelled()) {
                helper.deleteTempCopy();
            }
            helper.liveWorldRoot = previousLiveWorldRoot;
            helper.backupWorldName = previousBackupWorldName;
            helper.tempCopyPath = previousTempCopyPath;
            helper.tempCopySessionPath = previousTempCopySessionPath;
            helper.activeBackupProcess = previousProcess;
            helper.extraWorldRoots = previousExtraRoots;
            helper.carriedPath = previousCarried;
            helper.copyStartedAtMs = previousCopyStart;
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

            return helper.tempCopyDone(helper.copyTree(worldRoot, tempCopyDir.toPath()));
        } catch (Exception e) {
            Log.error("Failed to create temp copy for {}", worldRoot, e);
            return helper.tempCopyDone(false);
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

    /** A path the engine's notification names, or null. */
    static Path notifyPath(JsonObject notify, String key) {
        if (notify == null || !notify.has(key) || notify.get(key).isJsonNull()) {
            return null;
        }
        try {
            return java.nio.file.Paths.get(notify.get(key).getAsString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** "Mirror ... not updated: why" for each mirror the engine could not sync (mod-mirror's notification "mirrors"). */
    static List<String> mirrorProblems(JsonObject notify) {
        List<String> out = new ArrayList<String>();
        if (notify == null || !notify.has("mirrors") || !notify.get("mirrors").isJsonArray()) {
            return out;
        }
        for (JsonElement e : notify.getAsJsonArray("mirrors")) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject m = e.getAsJsonObject();
            boolean ok = m.has("ok") && m.get("ok").isJsonPrimitive() && m.get("ok").getAsBoolean();
            if (!ok) {
                String path = m.has("path") && !m.get("path").isJsonNull() ? m.get("path").getAsString() : "?";
                String why = m.has("message") && !m.get("message").isJsonNull() ? m.get("message").getAsString() : "unknown";
                out.add("Mirror " + ChatPaths.show(path) + " not updated: " + ChatPaths.redact(why));
            }
            if (ok && m.has("storeDamaged") && m.get("storeDamaged").isJsonPrimitive()) {
                out.add("Mirror " + ChatPaths.show(m.has("path") && !m.get("path").isJsonNull() ? m.get("path").getAsString() : "?")
                    + ": " + ChatPaths.redact(m.get("storeDamaged").getAsString()));
            }
            if (ok && m.has("storeMissing") && m.get("storeMissing").isJsonPrimitive()) {
                out.add("Mirror " + ChatPaths.show(m.has("path") && !m.get("path").isJsonNull() ? m.get("path").getAsString() : "?")
                    + ": " + ChatPaths.redact(m.get("storeMissing").getAsString()));
            }
            if (ok && m.has("files") && m.get("files").isJsonPrimitive()) {
                out.add("Mirror " + ChatPaths.show(m.has("path") && !m.get("path").isJsonNull() ? m.get("path").getAsString() : "?")
                    + ": " + ChatPaths.redact(m.get("files").getAsString()));
            }
            if (ok && m.has("damaged") && m.get("damaged").isJsonPrimitive()) {
                String path = m.has("path") && !m.get("path").isJsonNull() ? m.get("path").getAsString() : "?";
                out.add("Mirror " + ChatPaths.show(path) + " is damaged: " + ChatPaths.redact(m.get("damaged").getAsString()));
            }
        }
        return out;
    }

    private static String buildEnvironmentBackupSuccessMessage(JsonObject notify, long durationSeconds) {
        if (notify == null) {
            return String.format("Game folder backup successful (%d seconds)", durationSeconds);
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
        return "Game folder backup #" + version + " complete (" + durationSeconds + " seconds)."
            + " Source: " + formatBytes(sourceSize)
            + ". Added: " + formatBytes(addedSize)
            + ". Store total: " + formatBytes(storeTotalSize) + ".";
    }

    public static String getEnvironmentIssue() {
        return EmbeddedEngine.available() ? null : "The backup engine is missing from the mod jar; reinstall the mod.";
    }

    /** The world's store, or its game folder store. */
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

    private static final Pattern SNAPSHOT_FILE = Pattern.compile(".+_(\\d+)\\.json");

    /**
     * The numbers of the world's snapshots (or its game folder's), newest first; empty if
     * there is no backup yet. Read from the names in the store's snapshots folder, so it takes
     * one listing however many there are; readSnapshots reads the ones that are shown.
     */
    public static List<Integer> snapshotNumbers(ServerPlatform server, boolean environment) throws IOException {
        if (server == null) {
            throw new IOException("Failed to resolve server instance");
        }
        return snapshotNumbers(snapshotStore(new AbstractBackupTask(server), environment));
    }

    static List<Integer> snapshotNumbers(Path storeDir) throws IOException {
        TreeSet<Integer> numbers = new TreeSet<Integer>(Collections.reverseOrder());
        Path snapshots = storeDir.resolve("snapshots");
        if (Files.isRegularFile(storeDir.resolve("store.db")) && Files.isDirectory(snapshots)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(snapshots, "*_*.json")) {
                for (Path file : files) {
                    Matcher name = SNAPSHOT_FILE.matcher(file.getFileName().toString());
                    if (name.matches()) {
                        try {
                            numbers.add(Integer.valueOf(name.group(1)));
                        } catch (NumberFormatException ignored) {
                            // not a snapshot's
                        }
                    }
                }
            } catch (java.nio.file.DirectoryIteratorException e) {
                throw e.getCause();
            }
        }
        return new ArrayList<Integer>(numbers);
    }

    /** What the engine's list --json says of these snapshots (null: all of them), newest first. */
    public static List<SnapshotListEntry> readSnapshots(ServerPlatform server, boolean environment, List<Integer> versions)
        throws IOException, InterruptedException {
        if (versions != null && versions.isEmpty()) {
            return Collections.emptyList();
        }
        AbstractBackupTask probe = new AbstractBackupTask(server);
        List<String> command = new ArrayList<String>(probe.engineCommand(DragonBackupConfig.load()));
        command.add("--store");
        command.add(snapshotStore(probe, environment).toAbsolutePath().toString());
        command.add("list");
        command.add("--json");
        if (versions != null) {
            StringBuilder numbers = new StringBuilder();
            for (Integer version : versions) {
                numbers.append(numbers.length() > 0 ? "," : "").append(version);
            }
            command.add("--snapshots");
            command.add(numbers.toString());
        }
        return parseSnapshotList(runStructuredMaintenanceCommand(command, 5L, "list snapshots"), environment ? "environment" : "world");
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

        return runMaintenanceCommand(command, 5L, "prune orphaned artifacts");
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
        // The queue is the orphaned-data.json beside the world stores, the one backups and
        // restores add to (the engine finds it from any store's path).
        command.add("--store");
        command.add(new File(DragonBackupConfig.getBackupStore(), task.resolveWorldName(task.resolveWorldRoot())).getAbsolutePath());
        command.add("advance-tempcopy-queue");
        command.add("--temp-base");
        command.add(new File(DragonBackupConfig.getTempCopyBase()).getAbsolutePath());
        command.add("--json");

        try {
            return TempCopyQueueSummary.fromJson(runStructuredMaintenanceCommand(command, 5L, "advance temp copy queue"));
        } catch (IOException | RuntimeException e) {
            // Tidying up is no reason not to back up or restore: the queue is tried again next time.
            Log.warn("Old temp copies were not deleted this time: {}", e.getMessage());
            return TempCopyQueueSummary.empty();
        }
    }

    private static final String HELPER_PREFIX = "[restore-helper] ";

    /**
     * Runs an engine command whose standard output is JSON (--json) and returns that output.
     * Its standard error is read apart (a notice there, or a JVM warning, must not end up in
     * the JSON) and only goes into the message when the command fails.
     */
    static String runStructuredMaintenanceCommand(
        List<String> command,
        long timeoutMinutes,
        String action
    ) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).start();
        final StringBuilder errors = new StringBuilder();
        final java.io.InputStream errorStream = process.getErrorStream();
        Thread errorReader = new Thread(() -> {
            try (Scanner scanner = new Scanner(errorStream, "UTF-8")) {
                while (scanner.hasNextLine()) {
                    String line = scanner.nextLine();
                    synchronized (errors) {
                        if (errors.length() < 8192) {
                            errors.append(line).append('\n');
                        }
                    }
                }
            }
        }, "DragonBackup-EngineStderr");
        errorReader.setDaemon(true);
        errorReader.start();
        StringBuilder output = new StringBuilder();
        try (Scanner scanner = new Scanner(process.getInputStream(), "UTF-8")) {
            while (scanner.hasNextLine()) {
                output.append(scanner.nextLine()).append('\n');
            }
        }

        boolean finished = process.waitFor(timeoutMinutes, TimeUnit.MINUTES);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("Timed out while attempting to " + action);
        }
        errorReader.join(5000);

        if (process.exitValue() != 0) {
            String detail;
            synchronized (errors) {
                detail = (errors.toString().trim() + "\n" + output.toString().trim()).trim();
            }
            throw new IOException("Failed to " + action + ": " + (detail.isEmpty() ? "exit code " + process.exitValue() : detail));
        }
        // A swap's steps (what it moved, the chunks a chunk restore put back) go to the game log.
        synchronized (errors) {
            for (String line : errors.toString().split("\n")) {
                if (line.startsWith(HELPER_PREFIX)) {
                    Log.info("{}", line.substring(HELPER_PREFIX.length()));
                }
            }
        }

        return output.toString();
    }

    static List<SnapshotListEntry> parseSnapshotList(String json, String requiredKind) {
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
                if (requiredKind != null && !requiredKind.equals(snapshotKind) && !object.has("error")) {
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
        /** The engine's list --json entry (error if its file cannot be read; note, initiated_by, sizes, linked snapshots, chunk_range). */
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
        runStructuredMaintenanceCommand(command, 5L, "set note");
    }

    private static final class TempCopyQueueSummary {
        private final int deletedWorld;
        private final int deletedEnvironment;
        private final int queuedWorld;
        private final int queuedEnvironment;
        /** Copies of what restores replaced: deleted now, and queued (by path). */
        private final int deletedPreRestore;
        private final List<String> queuedPreRestore;
        /** A store's old copy after a move to another drive: deleted now, and queued (by path). */
        private final int deletedMovedStore;
        private final List<String> queuedMovedStore;

        private TempCopyQueueSummary(int deletedWorld, int deletedEnvironment, int queuedWorld, int queuedEnvironment, int deletedPreRestore,
                                     List<String> queuedPreRestore, int deletedMovedStore, List<String> queuedMovedStore) {
            this.deletedWorld = deletedWorld;
            this.deletedEnvironment = deletedEnvironment;
            this.queuedWorld = queuedWorld;
            this.queuedEnvironment = queuedEnvironment;
            this.deletedPreRestore = deletedPreRestore;
            this.queuedPreRestore = queuedPreRestore;
            this.deletedMovedStore = deletedMovedStore;
            this.queuedMovedStore = queuedMovedStore;
        }

        private static TempCopyQueueSummary empty() {
            return new TempCopyQueueSummary(0, 0, 0, 0, 0, Collections.<String>emptyList(), 0, Collections.<String>emptyList());
        }

        private static TempCopyQueueSummary fromJson(String json) throws IOException {
            try {
                JsonObject object = new JsonParser().parse(json).getAsJsonObject();
                List<String> queuedPreRestore = jsonStrings(object, "queued_pre_restore_paths");
                List<String> queuedMovedStore = jsonStrings(object, "queued_moved_store_paths");
                return new TempCopyQueueSummary(
                    jsonInt(object, "deleted_world"),
                    jsonInt(object, "deleted_environment"),
                    jsonInt(object, "queued_world"),
                    jsonInt(object, "queued_environment"),
                    jsonInt(object, "deleted_pre_restore"),
                    queuedPreRestore,
                    jsonInt(object, "deleted_moved_store"),
                    queuedMovedStore
                );
            } catch (Exception e) {
                throw new IOException("Failed to parse temp copy queue summary", e);
            }
        }

        private boolean hasChanges() {
            return deletedWorld > 0 || deletedEnvironment > 0 || queuedWorld > 0 || queuedEnvironment > 0 || deletedPreRestore > 0
                || !queuedPreRestore.isEmpty() || deletedMovedStore > 0 || !queuedMovedStore.isEmpty();
        }

        private List<String> toMessages() {
            List<String> messages = new ArrayList<String>();
            String deletedCounts = formatCounts(deletedWorld, deletedEnvironment);
            if (deletedCounts != null) {
                messages.add("Deleted " + deletedCounts + " left by an interrupted backup or restore.");
            }

            String queuedCounts = formatCounts(queuedWorld, queuedEnvironment);
            if (queuedCounts != null) {
                messages.add("An interrupted backup or restore left " + queuedCounts + ", deleted at the next backup start; move what you want to keep elsewhere.");
            }
            for (String path : queuedPreRestore) {
                messages.add("What a restore replaced, kept at " + ChatPaths.show(path) + ", is deleted at the next backup start; move it elsewhere to keep it.");
            }
            if (deletedPreRestore > 0) {
                messages.add("Deleted " + (deletedPreRestore == 1 ? "the copy" : deletedPreRestore + " copies")
                    + " of what a restore replaced, kept since the restore.");
            }
            for (String path : queuedMovedStore) {
                messages.add("The backups' old folder, " + ChatPaths.show(path) + ", left after moving them, is deleted at the next "
                    + "backup start; move it elsewhere to keep it.");
            }
            if (deletedMovedStore > 0) {
                messages.add("Deleted the backups' old folder, kept since they were moved.");
            }

            return messages;
        }

        private static List<String> jsonStrings(JsonObject object, String key) {
            List<String> out = new ArrayList<String>();
            if (object.has(key) && object.get(key).isJsonArray()) {
                for (JsonElement e : object.getAsJsonArray(key)) {
                    out.add(e.getAsString());
                }
            }
            return out;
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
                parts.add(worldCount + " temporary world " + (worldCount == 1 ? "copy" : "copies"));
            }
            if (environmentCount > 0) {
                parts.add(environmentCount + " temporary game folder " + (environmentCount == 1 ? "copy" : "copies"));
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
        if ("cancelled".equals(status)) {
            Path world = pathFromJson(state, "live_world_path");
            String message = "The restore" + (world != null ? " of " + world.getFileName() : "") + " was cancelled: "
                + jsonString(state, "cancelled_because") + " before it was ready, so nothing was changed. Run the restore again to restore it.";
            Log.warn(message);
            enqueueStartupNotification(message);
            deleteRestoreState(server);
            return;
        }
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
            if (jsonString(state, "preserve_failure_told") == null) {
                enqueueStartupNotification("The restore is done, but files it leaves alone (your ignore rules) could not all be moved back: "
                    + jsonString(state, "ignored_preserve_error"));
                Path old = pathFromJson(state, "rollback_world_path");
                Path oldGame = pathFromJson(state, "rollback_environment_path");
                Path kept = oldGame != null && Files.exists(oldGame) ? oldGame : old;
                if (kept != null && Files.exists(kept)) {
                    enqueueStartupNotification("They are in " + kept.toAbsolutePath() + ", which is kept until you delete it.");
                }
                state.addProperty("preserve_failure_told", Instant.now().toString());
                writeRestoreState(server, state);
            }
            return;
        }
        if (!"swapped".equals(status)) {
            return;
        }
        if (jsonString(state, "swap_resumed_at") != null) {
            enqueueStartupNotification("The last restore was cut short while it swapped folders (the game or the computer stopped);"
                + " it was finished at this start.");
        }
        if (jsonString(state, "closed_to_finish") != null) {
            enqueueStartupNotification("The restore was finished after Minecraft closed (Windows had kept some of the world's files in use).");
        }

        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");
        Path rollbackEnvironmentRoot = pathFromJson(state, "rollback_environment_path");
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");

        if (liveWorldRoot == null || !Files.exists(liveWorldRoot)) {
            Log.warn("Deferred restore cleanup skipped because live world path is missing: {}", liveWorldRoot);
            return;
        }

        // What the restore replaced stays for a while, in case something went wrong: it is
        // queued for deletion like a temp copy (at the second backup start from now).
        List<Path> replaced = new ArrayList<Path>();
        if (rollbackEnvironmentRoot != null && Files.exists(rollbackEnvironmentRoot)) {
            replaced.add(rollbackEnvironmentRoot);
        }
        if (restoreSessionRoot != null && Files.exists(restoreSessionRoot)) {
            replaced.add(restoreSessionRoot);  // holds the world's rollback copy, or the region files' before a chunk restore
        } else if (rollbackWorldRoot != null && Files.exists(rollbackWorldRoot)
            && (rollbackEnvironmentRoot == null || !rollbackWorldRoot.startsWith(rollbackEnvironmentRoot))) {
            replaced.add(rollbackWorldRoot);
        }
        for (Path path : replaced) {
            if (!queueForDeletion(server, liveWorldRoot, PRE_RESTORE_CATEGORY, path, "Replaced by a restore", null)) {
                Log.warn("Could not queue {} for deletion: it is kept", path);
            }
        }
        for (Path through : queueThroughLinkSessions(server, state, liveWorldRoot, "Replaced by a restore")) {
            enqueueStartupNotification("What the restore replaced where a link leads is kept at " + through.toAbsolutePath() + " "
                + (DragonBackupConfig.load().autoPruneTempCopies
                    ? "until the second backup from now, in case something went wrong. Move it elsewhere to keep it."
                    : "in case something went wrong; delete it, or run /dragonbackup prune orphaned all, once you no longer need it."));
        }
        Path oldCopy = rollbackEnvironmentRoot != null && Files.exists(rollbackEnvironmentRoot) ? rollbackEnvironmentRoot
            : rollbackWorldRoot != null && Files.exists(rollbackWorldRoot) ? rollbackWorldRoot : null;
        if (oldCopy != null) {
            String what = oldCopy == rollbackEnvironmentRoot ? "What the restore replaced in the game folder"
                : oldCopy.getFileName().toString().equals("rollback-chunks") ? "What the restore replaced in the world's region files" : "What the restore replaced in the world";
            enqueueStartupNotification(what + " is kept at " + oldCopy.toAbsolutePath() + " "
                + (DragonBackupConfig.load().autoPruneTempCopies
                    ? "until the second backup from now, in case something went wrong. Move it elsewhere to keep it."
                    : "in case something went wrong; delete it, or run /dragonbackup prune orphaned all, once you no longer need it."));
        }
        String notPutBack = removedOnCloseMessage(state);
        if (notPutBack != null) {
            Log.info(notPutBack);
            enqueueStartupNotification(notPutBack);
        }
        cleanupRestoreSessionDirectories(server);
        cleanupLegacyRestoreDirectoriesInSaves(liveWorldRoot.getParent());

        deleteRestoreState(server);
        Log.info("Deferred restore cleanup completed for {}", liveWorldRoot);
    }

    /**
     * What of the backup the helper did not put back, as it was removed while the game closed
     * (removed_on_close, ModCommands.removedOnClose), and where the backup's copies are; null
     * if nothing.
     */
    private static String removedOnCloseMessage(JsonObject state) {
        Path restored = pathFromJson(state, "restored_environment_path");
        if (restored == null || !state.has("removed_on_close") || !state.get("removed_on_close").isJsonArray()) {
            return null;
        }
        StringBuilder names = new StringBuilder();
        for (com.google.gson.JsonElement name : state.getAsJsonArray("removed_on_close")) {
            if (Files.exists(restored.resolve(name.getAsString()))) {
                names.append(names.length() == 0 ? "" : ", ").append(name.getAsString());
            }
        }
        return names.length() == 0 ? null : "The restore did not put these back, as they were removed while the game closed"
            + " (usually by a launcher, which sets them up again itself): " + names + ". The backup's copies are in "
            + restored.toAbsolutePath() + " " + (DragonBackupConfig.load().autoPruneTempCopies ? "until the second backup from now."
                : "until you delete them, or run /dragonbackup prune orphaned all.");
    }

    /** Swaps a prepared world restore into place; true if it did. */
    private static boolean applyDeferredRestoreSwap(ServerPlatform server, boolean mayDefer) throws IOException {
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
                return applyEngineSwap(server, "put the chunks back", false);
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
        try {
            applyEngineSwap(server, "swap the restored world in", mayDefer);
            Log.info("Deferred restore swap completed: {} -> {}", jsonString(state, "rollback_world_path"),
                jsonString(state, "live_world_path"));
            return true;
        } catch (IOException e) {
            JsonObject after = readRestoreState(server);
            if (!mayDefer && after != null && "prepared".equals(jsonString(after, "status"))) {
                markDeferredRestoreSwapFailed(server, after, e.getMessage());  // never applied later by surprise
            }
            throw e;
        }
    }

    /**
     * Swaps a prepared restore in with the engine's complete-restore-swap, which records each
     * step in the state file, so a swap cut short (the game or the computer stopping) is
     * finished at the next start (resumeInterruptedSwap). True once the state says swapped.
     * mayDefer: on Windows, a world still in use leaves the restore prepared (swapLater).
     */
    private static boolean applyEngineSwap(ServerPlatform server, String action, boolean mayDefer) throws IOException {
        DragonBackupConfig cfg = DragonBackupConfig.load();
        AbstractBackupTask helper = new AbstractBackupTask(server);
        String output;
        try {
            List<String> command = new ArrayList<String>(helper.engineCommand(cfg));
            command.add("complete-restore-swap");
            command.add("--state-file");
            command.add(getRestoreStatePath(server).toAbsolutePath().normalize().toString());
            if (mayDefer) {
                command.add("--defer-if-busy");
            }
            output = runStructuredMaintenanceCommand(command, 30L, action);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while trying to " + action, e);
        }
        Log.info("Restore swap: {}", output.trim());
        JsonObject after = readRestoreState(server);
        if (after == null || !"swapped".equals(jsonString(after, "status"))) {
            throw new IOException("Could not " + action + ": " + output.trim());
        }
        return true;
    }

    /**
     * Whether this process stays until its restore is swapped in, rather than leaving that to a
     * helper that outlives it: containers (most hosting panels) and service managers stop every
     * program with the server, the helper too, which would leave such a restore undone every
     * time. Not on Windows, which moves no file the server still has open, and not in the
     * game's client, whose helper nothing stops.
     */
    private static boolean staysForTheSwap(ServerPlatform server) {
        return !server.isClient() && !System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /** In a shutdown hook: a helper swaps the prepared world restore in, once the server is done or has exited. */
    private static void swapAtExit(ServerPlatform server, Path restoreSessionRoot) {
        try {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            List<String> enginePrefix = new AbstractBackupTask(server).engineCommand(cfg);
            if (enginePrefix == null || enginePrefix.isEmpty()) {
                return;
            }
            boolean stay = staysForTheSwap(server);
            Process helper = startDetachedWorldRestoreHelper(
                runFromCopy(enginePrefix, restoreSessionRoot),
                getRestoreStatePath(server).toAbsolutePath().normalize(),
                restoreSessionRoot.resolve("world-restore-helper.log").toFile(),
                stay
            );
            if (helper != null && stay) {
                letHelperSwap(helper);
            }
        } catch (Exception e) {
            Log.error("Failed to start deferred world restore helper", e);
        }
    }

    /** orWhenTold: the helper also starts once letHelperSwap says so, before this process has exited. Null if it could not be started. */
    private static Process startDetachedWorldRestoreHelper(List<String> enginePrefix, Path stateFile, File helperLog, boolean orWhenTold) {
        try {
            long pid = currentProcessIdStatic();
            if (pid <= 0L) {
                return null;
            }
            List<String> command = new ArrayList<String>(enginePrefix);
            Collections.addAll(command, "complete-restore-swap", "--state-file", stateFile.toAbsolutePath().toString(),
                "--wait-pid", String.valueOf(pid));
            if (holdGameLock(stateFile)) {
                Collections.addAll(command, "--wait-lock", gameLock(stateFile).toAbsolutePath().toString());
            }
            if (orWhenTold) {
                command.add("--or-when-told");
            }
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(helperLog));
            markHelperStarting(stateFile);
            Process helper = pb.start();
            Log.info("Spawned deferred restore helper: {}", String.join(" ", command));
            return helper;
        } catch (Exception e) {
            Log.error("Failed to start deferred restore helper", e);
            return null;
        }
    }

    /**
     * In a shutdown hook of a server that stays for its swap: once the server is done with its
     * files, tells the helper so and waits until it has swapped the restore in. A server that
     * does not finish is not waited for: the helper then waits for its exit, as elsewhere.
     */
    private static void letHelperSwap(Process helper) {
        try {
            if (!awaitServerDone()) {
                Log.warn("The server has not finished stopping; the restore is swapped in after its process exits");
                return;
            }
            Log.info("Putting the restore in place; the server's process ends after that");
            try (OutputStream tell = helper.getOutputStream()) {
                tell.write('\n');
                tell.flush();
                if (!helper.waitFor(HELPER_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    Log.warn("The restore is still being put in place; its helper goes on");
                }
            }
        } catch (IOException e) {
            Log.warn("The restore helper ended early ({}); the next start says what became of the restore", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final long SERVER_DONE_MS = 5L * 60_000L;
    private static final long OTHERS_DONE_MS = 10_000L;

    /**
     * In a shutdown hook: waits until the server thread has ended, its worlds saved and closed,
     * then up to ten seconds for other threads still at work (other mods' shutdown hooks may
     * save their settings). False if the server thread goes on for five minutes.
     */
    private static boolean awaitServerDone() throws InterruptedException {
        long start = System.currentTimeMillis();
        long serverDone = -1L;
        while (true) {
            boolean serverRuns = false;
            boolean othersRun = false;
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                Thread t = e.getKey();
                if (t == Thread.currentThread() || t.isDaemon() || e.getValue().length == 0 || waitsForExit(e.getValue())) {
                    continue;
                }
                serverRuns |= t.getName().equals("Server thread");
                othersRun |= t.getState() == Thread.State.RUNNABLE || t.getState() == Thread.State.BLOCKED;
            }
            long now = System.currentTimeMillis();
            if (serverRuns) {
                if (now - start >= SERVER_DONE_MS) {
                    return false;
                }
            } else {
                serverDone = serverDone < 0L ? now : serverDone;
                if (!othersRun || now - serverDone >= OTHERS_DONE_MS) {
                    return true;
                }
            }
            Thread.sleep(100L);
        }
    }

    /** A thread that called System.exit: it stays there until the shutdown hooks are done. */
    private static boolean waitsForExit(StackTraceElement[] stack) {
        for (StackTraceElement frame : stack) {
            if (frame.getClassName().equals("java.lang.Shutdown")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The engine command with its jar copied into the restore's session folder: a helper that
     * swaps the game folder's entries must not run from a file in config/ (Windows cannot move
     * a folder that holds an open file).
     */
    private static List<String> runFromCopy(List<String> enginePrefix, Path sessionRoot) throws IOException {
        int at = enginePrefix.indexOf("-jar") + 1;
        if (at <= 0 || at >= enginePrefix.size()) {
            return enginePrefix;
        }
        Path jar = Paths.get(enginePrefix.get(at));
        Path copy = sessionRoot.resolve(jar.getFileName().toString());
        if (!Files.isRegularFile(copy) || Files.size(copy) != Files.size(jar)) {
            Files.copy(jar, copy, StandardCopyOption.REPLACE_EXISTING);
        }
        List<String> command = new ArrayList<String>(enginePrefix);
        command.set(at, copy.toAbsolutePath().toString());
        return command;
    }

    /** The lock a restore helper holds while it swaps (the engine's ModCommands.helperLock). */
    static Path helperLock(Path stateFile) {
        return stateFile.resolveSibling(stateFile.getFileName() + ".lock");
    }

    /** The lock a game with a prepared restore holds until its process ends; its helper takes it before it swaps. */
    static Path gameLock(Path stateFile) {
        return stateFile.resolveSibling(stateFile.getFileName() + ".game");
    }

    /** Open, and locked, until this process ends: the system lets go of it then, after a crash too. */
    private static java.nio.channels.FileChannel gameLockChannel;

    /**
     * Takes the lock that tells a restore's helper this game is still running (the engine's
     * ModCommands.waitForGameExit). A launcher's sandbox may keep the helper from looking
     * processes up; what it can always see is a file in the game folder. False if it cannot be
     * had: another process holds it, or the drive has no locks.
     */
    private static synchronized boolean holdGameLock(Path stateFile) {
        if (gameLockChannel != null) {
            return true;
        }
        java.nio.channels.FileChannel ch = null;
        try {
            ch = java.nio.channels.FileChannel.open(gameLock(stateFile), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
            if (ch.tryLock() != null) {
                gameLockChannel = ch;
                return true;
            }
        } catch (IOException | RuntimeException e) {
            Log.warn("Could not lock {}: {}", gameLock(stateFile), e.getMessage());
        }
        try {
            if (ch != null) {
                ch.close();
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    /** Written just before a helper starts, so a server started meanwhile waits for it to take the lock. */
    private static void markHelperStarting(Path stateFile) {
        try {
            Files.write(helperLock(stateFile), Instant.now().toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.warn("Could not write {}: {}", helperLock(stateFile), e.getMessage());
        }
    }

    private static final long HELPER_START_MS = 60_000L;
    private static final long HELPER_WAIT_MS = 30L * 60_000L;

    /**
     * At startup, before any world opens: waits while a restore helper is still swapping in
     * a restore the last run prepared (on Bukkit for every world restore, elsewhere for game
     * folder restores, which happen after the process exits). A script that starts the
     * server again at once would otherwise open the world, or the game folder, mid-swap.
     * Waits while the helper holds its lock, or for a minute after it was started for it to
     * take it. A swap that has begun is waited for however long it takes (a large world on a
     * slow disk, or from another drive). One that has not is given up on: after a minute if the
     * last run has ended and the helper did not notice (giveUpOnHelper), after half an hour if
     * the last run still goes on. Then a swap that was cut short (the game, the helper or the
     * computer stopped during it) is undone or finished, still before any world opens
     * (resumeInterruptedSwap), and a restore stopped before its swap began is cancelled
     * (cancelUnswappedRestore).
     */
    public static void waitForRestoreHelper(Path gameRoot) {
        Path root = gameRoot.toAbsolutePath().normalize();
        Path stateFile = restoreStatePath(root);
        Path lock = helperLock(stateFile);
        long start = System.currentTimeMillis();
        long nextNote = start;
        while (Files.exists(lock) && pendingSwap(stateFile)) {
            boolean held = helperHolds(lock);
            boolean starting = false;
            try {
                starting = System.currentTimeMillis() - Files.getLastModifiedTime(lock).toMillis() < HELPER_START_MS;
            } catch (IOException ignored) {
            }
            if (!held && !starting) {
                break;  // finished, or died: what the state file says is handled below and at startup
            }
            long waited = System.currentTimeMillis() - start;
            boolean begun = "swapping".equals(swapStatus(stateFile));
            if (!begun && waited >= helperStuckMs && giveUpOnHelper(stateFile)) {
                break;
            }
            if (!begun && waited >= helperWaitMs) {
                cancelPrepared(stateFile, "the last run of the game had not ended half an hour after the restore was ready; nothing was changed");
                break;
            }
            if (System.currentTimeMillis() >= nextNote) {
                Log.info(begun ? "Waiting for the restore helper to finish swapping in the restore before opening the world"
                    : "Waiting for the last run of the game to end, and the restore helper to swap in the restore, before opening the world");
                nextNote = System.currentTimeMillis() + 30_000L;
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        resumeInterruptedSwap(stateFile);
        cancelUnswappedRestore(stateFile);
        forgetSettledHelper(stateFile);
    }

    /**
     * Cancels a restore the last run prepared but nothing swapped: the server, its helper or the
     * computer stopped first. Nothing was moved, so everything is as it was before the restore,
     * as after a swap cut short while it moved folders, which is undone. Left prepared, it would
     * be swapped in at some later stop, undoing what was played since. Operators hear of it once
     * the server has started (notifyDeferredRestoreFailure).
     */
    private static void cancelUnswappedRestore(Path stateFile) {
        String status = swapStatus(stateFile);
        if (status == null || !status.startsWith("prepared") || !helperGone(helperLock(stateFile))) {
            return;
        }
        cancelPrepared(stateFile, "the game or the computer stopped before the restore was put in place; nothing was changed");
    }

    /** Tests shorten these. */
    static long helperStuckMs = HELPER_START_MS;
    static long helperWaitMs = HELPER_WAIT_MS;

    /**
     * At startup, a minute into waiting for a helper that has moved nothing yet: if the last run
     * has let go of its lock (gameLock), the helper should have taken it within a second, so it
     * hangs. This run takes the lock and cancels the restore, rather than keep the game from
     * starting. The helper gets the lock once this run ends, and then finds nothing to do. False
     * while the last run is still going, or once the helper has begun.
     */
    private static boolean giveUpOnHelper(Path stateFile) {
        String status = swapStatus(stateFile);
        if (status == null || !status.startsWith("prepared") || !holdGameLock(stateFile)) {
            return false;
        }
        status = swapStatus(stateFile);  // the helper may have begun, and finished, just before
        if (status != null && status.startsWith("prepared")) {
            Log.warn("The restore helper did not notice that the last run of the game ended");
            cancelPrepared(stateFile, "the restore helper did not notice that the game had closed; nothing was changed");
        }
        return true;
    }

    private static void cancelPrepared(Path stateFile, String reason) {
        try {
            JsonObject state = new JsonParser().parse(new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8)).getAsJsonObject();
            if (!preparedByAnEarlierRun(state)) {
                return;  // Bukkit's /reload: this run still swaps it in as it exits
            }
            state.addProperty("status", "swap_failed");
            state.addProperty("swap_failed_at", Instant.now().toString());
            state.addProperty("swap_not_begun", true);
            state.addProperty("swap_failure_reason", reason);
            writeDurably(stateFile, state.toString());
            Log.warn("The last restore was stopped before it was put in place: it is cancelled, and nothing was changed");
        } catch (IOException | RuntimeException e) {
            Log.error("Could not cancel the restore the last run prepared (see the state file " + stateFile + ")", e);
        }
    }

    /** Whether a restore was prepared before this process started, so no swap this run arranged is still to come. */
    private static boolean preparedByAnEarlierRun(JsonObject state) {
        try {
            return Instant.parse(jsonString(state, "prepared_at")).toEpochMilli()
                < java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The helper settleAfterExit started has done its work: its log goes to the game's, its folder away. */
    private static void forgetSettledHelper(Path stateFile) {
        Path helperRoot = stateFile.resolveSibling(stateFile.getFileName() + ".helper");
        if (!Files.isDirectory(helperRoot) || "swapping".equals(swapStatus(stateFile)) || helperHolds(helperLock(stateFile))) {
            return;
        }
        try {
            Path log = helperRoot.resolve("restore-helper.log");
            if (Files.isRegularFile(log)) {
                Log.info("The restore helper that settled the last swap said: {}",
                    new String(Files.readAllBytes(log), StandardCharsets.UTF_8).trim());
            }
            deleteRecursively(helperRoot);
        } catch (IOException | RuntimeException e) {
            Log.warn("Could not remove {}: {}", helperRoot, e.getMessage());
        }
    }

    /**
     * Settles a restore swap the last run left half done (state "swapping": the engine
     * records each step before taking it), so no world opens half moved and no later
     * shutdown swaps again: the engine's complete-restore-swap moves the folders back if it
     * was cut short while moving them (the restore is then to be run again), or finishes it
     * if it was carrying over what persists. Operators hear which at startup.
     */
    private static void resumeInterruptedSwap(Path stateFile) {
        if (!"swapping".equals(swapStatus(stateFile)) || helperHolds(helperLock(stateFile))) {
            return;
        }
        Log.warn("The last restore was cut short while it swapped folders; undoing or finishing it before any world opens");
        try {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            List<String> command = new ArrayList<String>(EmbeddedEngine.command(DragonBackupConfig.getModDirectory(), cfg.backupThreads,
                cfg.engineMemoryMB));
            Collections.addAll(command, "complete-restore-swap", "--state-file", stateFile.toAbsolutePath().normalize().toString());
            String output = runStructuredMaintenanceCommand(command, 30L, "finish the restore swap");
            Log.info("Restore swap: {}", output.trim());
        } catch (Exception e) {
            Log.error("Could not finish the restore swap the last run left half done (see the state file " + stateFile + ")", e);
        }
        if ("swapping".equals(swapStatus(stateFile))) {
            settleAfterExit(stateFile);
        }
    }

    private static String swapStatus(Path stateFile) {
        try {
            return Files.isRegularFile(stateFile) ? jsonString(new JsonParser().parse(
                new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8)).getAsJsonObject(), "status") : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The swap could not be settled from inside the game: on Windows a game folder restore
     * moves files this process has open (its own jars), which cannot be moved while it runs.
     * No world may open half moved, so a helper, run from a copy of the engine that the swap
     * leaves in place, settles it once this process has exited, and the game stops now.
     */
    private static void settleAfterExit(Path stateFile) {
        boolean started = false;
        try {
            Path helperRoot = Files.createDirectories(stateFile.resolveSibling(stateFile.getFileName() + ".helper"));
            DragonBackupConfig cfg = DragonBackupConfig.load();
            List<String> engine = runFromCopy(EmbeddedEngine.command(DragonBackupConfig.getModDirectory(), cfg.backupThreads,
                cfg.engineMemoryMB), helperRoot);
            started = startDetachedWorldRestoreHelper(engine, stateFile, helperRoot.resolve("restore-helper.log").toFile(), false) != null;
        } catch (Exception e) {
            Log.error("Could not start a helper to finish the restore swap", e);
        }
        Log.error(started
            ? "The last restore swap could not be settled while the game runs (its files are in use): the game stops now, and a"
                + " helper settles it once the game has closed. Start the game again in a minute (the helper's log: "
                + stateFile.resolveSibling(stateFile.getFileName() + ".helper").resolve("restore-helper.log") + ")."
            : "The last restore swap could not be settled while the game runs, and no helper could be started: the game stops"
                + " rather than open a half moved folder. With the game closed, run the engine's complete-restore-swap --state-file "
                + stateFile + ".");
        ProcessExit.halt(1);
    }

    private static boolean pendingSwap(Path stateFile) {
        try {
            String status = jsonString(new JsonParser().parse(new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8))
                .getAsJsonObject(), "status");
            return status != null && (status.startsWith("prepared") || status.equals("swapping"));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether no helper is left to swap a prepared restore in: none holds the lock, which one
     * takes before it waits for the game to exit, and none was started in the last minute.
     */
    private static boolean helperGone(Path lock) {
        try {
            return !helperHolds(lock) && (!Files.exists(lock)
                || System.currentTimeMillis() - Files.getLastModifiedTime(lock).toMillis() >= HELPER_START_MS);
        } catch (IOException e) {
            return false;
        }
    }

    /** Whether another process holds the helper's lock. */
    private static boolean helperHolds(Path lock) {
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.channels.FileLock l = ch.tryLock();
            if (l == null) {
                return true;
            }
            l.release();
            return false;
        } catch (java.nio.channels.OverlappingFileLockException e) {
            return true;
        } catch (IOException e) {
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
        if (state.has("swap_not_begun")) {
            enqueueStartupNotification("The last restore was cancelled before it was put in place."
                + " Nothing was changed. Run the restore again to restore it.");
            return;
        }
        if (state.has("swap_interrupted") && reason != null && reason.endsWith("put back as it was before the restore")) {
            String what = pathFromJson(state, "restored_environment_path") != null ? "the game folder" : "the world";
            Log.warn("The last restore was cut short while it swapped folders and was undone");
            enqueueStartupNotification("The last restore was cut short while it swapped folders (the game or the computer stopped),"
                + " so it was undone: " + what + " is as it was before the restore. Run the restore again to restore it.");
            return;
        }
        enqueueStartupNotification("Dragon Backup could not finish the last restore, which failed: " + (reason != null ? reason : "unknown error."));
        Path session = pathFromJson(state, "restore_session_root");
        Path helperLog = session == null ? null : session.resolve("world-restore-helper.log");
        if (helperLog != null && Files.isRegularFile(helperLog)) {
            enqueueStartupNotification("What happened is in " + helperLog.toAbsolutePath() + ".");
        }

        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        Path restoredWorldRoot = pathFromJson(state, "restored_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");

        boolean partly = state.has("kept_files") || state.has("kept_environment_files");
        if (partly) {
            // The prepared copy lacks what the restore left where it was: no use in its place.
            enqueueStartupNotification("Run the restore again to restore the " + (restoredEnvironmentRoot != null ? "game folder." : "world."));
        } else if (restoredEnvironmentRoot != null && Files.exists(restoredEnvironmentRoot)) {
            enqueueStartupNotification("The restored game folder is ready in " + restoredEnvironmentRoot.toAbsolutePath() + ".");
            enqueueStartupNotification("Run the restore again, or close Minecraft and put those files in place of the current ones yourself.");
        } else if (restoredWorldRoot != null && Files.exists(restoredWorldRoot)) {
            enqueueStartupNotification("The restored world is ready in " + restoredWorldRoot.toAbsolutePath() + ".");
            enqueueStartupNotification("Run the restore again, or close Minecraft and put that folder in place of the world yourself.");
        }

        if (rollbackWorldRoot != null && Files.exists(rollbackWorldRoot)) {
            enqueueStartupNotification("The world as it was before the restore is in " + rollbackWorldRoot.toAbsolutePath() + ".");
        }

        enqueueStartupNotification(session != null && holdsReplaced(session)
            ? "It is kept, since it may be the only copy of what you had: delete " + session.toAbsolutePath() + " once you no longer need it."
            : partly ? "What it had prepared is deleted by the second backup from now."
            : "What it had prepared is deleted by the second backup from now; move it elsewhere to keep it.");
    }

    private static void queueFailedDeferredRestore(ServerPlatform server, JsonObject state) throws IOException {
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");
        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path restoredEnvironmentRoot = pathFromJson(state, "restored_environment_path");
        if (restoreSessionRoot != null && holdsReplaced(restoreSessionRoot)) {
            // What was moved aside could not be put back: never deleted unasked.
            Files.write(restoreSessionRoot.resolve(KEPT_NOTE), ("A restore failed while it swapped folders, and what it had moved aside could not be put back."
                + System.lineSeparator() + "It is in this folder (rollback). Dragon Backup leaves this folder alone: delete it once you no longer need it."
                + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
        } else {
            queueRestoreArtifactsForDeletion(server, liveWorldRoot, restoreSessionRoot, restoredEnvironmentRoot, "Deferred restore swap failed");
        }
        queueThroughLinkSessions(server, state, liveWorldRoot, "Deferred restore swap failed");
    }

    /**
     * The session folders a restore through links (restoreThroughLinks) used beside what each
     * link leads to: after a swap, they hold what it replaced there; after a failure, the
     * restored copy. Returns the replaced copies, which are kept for now.
     */
    private static List<Path> queueThroughLinkSessions(ServerPlatform server, JsonObject state, Path liveWorldRoot, String reason)
        throws IOException {
        List<Path> replaced = new ArrayList<Path>();
        if (!state.has("through_links") || !state.get("through_links").isJsonArray()) {
            return replaced;
        }
        for (JsonElement element : state.getAsJsonArray("through_links")) {
            JsonArray entry = element.isJsonArray() ? element.getAsJsonArray() : null;
            if (entry == null || entry.size() < 5) {
                continue;
            }
            Path rollback = Paths.get(entry.get(3).getAsString());
            Path session = Paths.get(entry.get(4).getAsString());
            if (Files.exists(rollback, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                replaced.add(rollback);
            }
            if (Files.exists(session) && !queueForDeletion(server, liveWorldRoot, PRE_RESTORE_CATEGORY, session, reason, null)) {
                Log.warn("Could not queue {} for deletion: it is kept", session);
            }
        }
        return replaced;
    }

    /**
     * Deletes restore sessions left behind, except those the deletion queue keeps for now. One
     * holding what a restore replaced is queued instead: the queue may have lost it (written
     * when the disk was full, or cut short by a power cut), and it may be the only copy left
     * of the world as it was before the restore.
     */
    private static void cleanupRestoreSessionDirectories(ServerPlatform server) throws IOException {
        AbstractBackupTask helper = new AbstractBackupTask(server);
        Set<Path> queued = new HashSet<Path>();
        Path worldRoot = helper.resolveWorldRoot();
        Path manifestPath = orphanManifestPath(server, worldRoot);
        if (manifestPath != null && Files.exists(manifestPath)) {
            for (JsonElement element : loadOrphanManifest(manifestPath).getAsJsonArray("entries")) {
                String path = element.isJsonObject() ? jsonString(element.getAsJsonObject(), "path") : null;
                if (path != null) {
                    queued.add(Paths.get(path).toAbsolutePath().normalize());
                }
            }
        }
        Set<Path> bases = new java.util.LinkedHashSet<Path>();
        bases.add(helper.resolveRestoreSessionBase());
        bases.add(restoreFolder(helper.resolveGameRoot()));
        Path worldParent = worldRoot.toAbsolutePath().getParent();
        if (worldParent != null) {
            bases.add(worldParent.resolve(WORLD_SIDE_SESSIONS));
            try {
                Path realParent = worldRoot.toRealPath().getParent();
                if (realParent != null && !realParent.equals(worldParent)) {
                    bases.add(realParent.resolve(WORLD_SIDE_SESSIONS));
                }
            } catch (IOException e) {
                // no world yet
            }
        }
        for (Path base : bases) {
            for (Path session : staleRestoreDirectories(base, queued)) {
                if (Files.exists(session.resolve(KEPT_NOTE))) {
                    continue;
                }
                if (!holdsReplaced(session)) {
                    deleteRecursively(session);
                } else if (!queueForDeletion(server, worldRoot, PRE_RESTORE_CATEGORY, session, "Left by an earlier restore", null)) {
                    Log.warn("Kept {}: it holds what an earlier restore replaced", session);
                }
            }
            if (base.getFileName() != null && base.getFileName().toString().equals(WORLD_SIDE_SESSIONS)) {
                try {
                    Files.deleteIfExists(base);  // only once nothing is left in it
                } catch (IOException notEmpty) {
                    // sessions still queued for deletion
                }
            }
        }
    }

    /** In a restore session only its owner deletes (queueFailedDeferredRestore). */
    private static final String KEPT_NOTE = "KEPT-AFTER-A-FAILED-RESTORE.txt";

    /** Whether a restore session holds what its restore replaced (a world or region files moved aside). */
    static boolean holdsReplaced(Path session) {
        for (String name : new String[] {"rollback", "rollback-chunks"}) {
            try (java.util.stream.Stream<Path> children = Files.list(session.resolve(name))) {
                if (children.findAny().isPresent()) {
                    return true;
                }
            } catch (IOException e) {
                // not there
            }
        }
        return false;
    }

    private static void cleanupLegacyRestoreDirectoriesInSaves(Path savesDir) throws IOException {
        for (Path session : staleRestoreDirectories(savesDir, Collections.<Path>emptySet())) {
            if (holdsReplaced(session)) {
                Log.warn("Kept {}: it holds what an earlier restore replaced", session);
            } else {
                deleteRecursively(session);
            }
        }
    }

    private static List<Path> staleRestoreDirectories(Path baseDir, Set<Path> keep) throws IOException {
        List<Path> staleDirs = new ArrayList<Path>();
        if (baseDir == null || !Files.isDirectory(baseDir)) {
            return staleDirs;
        }

        try (java.util.stream.Stream<Path> children = Files.list(baseDir)) {
            children.filter(Files::isDirectory)
                .filter(path -> {
                    String name = path.getFileName() != null ? path.getFileName().toString() : "";
                    return (name.startsWith("dragonbackup_restore_") || name.startsWith("dragonbackup_env_restore_"))
                        && !keep.contains(path.toAbsolutePath().normalize());
                })
                .forEach(staleDirs::add);
        }
        return staleDirs;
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
        Path gameRoot = new AbstractBackupTask(server).resolveGameRoot();
        writeDurably(restoreFolder(gameRoot).resolve(restoreStateName(gameRoot)), state.toString());
        deleteEarlierRestoreState(gameRoot);
    }

    /**
     * Writes a small file whole: on the disk for good before it replaces the old one, so a
     * power cut or a full disk leaves the old file or the new one, never a cut-short one (the
     * deletion queue and the restore state go by theirs; a lost queue entry is a folder the
     * startup cleanup would otherwise take for a leftover).
     */
    static void writeDurably(Path path, String text) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (buffer.hasRemaining()) {
                ch.write(buffer);
            }
            ch.force(true);
        }
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            moveWithRetries(tmp, path);  // no atomic rename here, or another program has the file open (Windows)
        }
        TreeCopy.force(path.toAbsolutePath().getParent());
    }

    private static void deleteRestoreState(ServerPlatform server) throws IOException {
        Path gameRoot = new AbstractBackupTask(server).resolveGameRoot();
        Path path = restoreFolder(gameRoot).resolve(restoreStateName(gameRoot));
        Files.deleteIfExists(path);
        deleteEarlierRestoreState(gameRoot);
        try {
            Files.deleteIfExists(helperLock(path));
            if (gameLockChannel == null) {
                Files.deleteIfExists(gameLock(path));  // else in use until this run ends
            }
            Files.deleteIfExists(path.getParent());
        } catch (IOException e) {
            // what the restore replaced is kept in it for now (or Windows still has the lock open)
        }
    }

    /** The state a version before 2026-12-28 kept beside the game folder (earlierRestoreStatePath): it must not be found again. */
    private static void deleteEarlierRestoreState(Path gameRoot) throws IOException {
        Path earlier = earlierRestoreStatePath(gameRoot);
        if (earlier != null && Files.exists(earlier)) {
            Files.delete(earlier);
            Files.deleteIfExists(helperLock(earlier));
        }
    }

    private static void enqueueStartupNotification(String message) {
        synchronized (pendingStartupNotifications) {
            pendingStartupNotifications.add(message);
        }
    }

    private static void flushPendingStartupNotifications(ServerPlatform server) {
        List<String> messages;
        boolean noticeSent;
        synchronized (pendingStartupNotifications) {
            if (pendingStartupNotifications.isEmpty()) {
                return;
            }

            if (!DragonBackupPermissions.hasRecipients(server, DragonBackupWorldSettings.shouldNotifyOpsOnly(server))) {
                return;
            }

            messages = new ArrayList<String>(pendingStartupNotifications);
            pendingStartupNotifications.clear();
            noticeSent = storeLocationNoticePending;
            storeLocationNoticePending = false;
        }

        AbstractBackupTask helper = new AbstractBackupTask(server);
        helper.problemKind = RecentProblems.RESTORE;  // what a start has to tell of is nearly always one
        for (String message : messages) {
            helper.notifyOps(message);
        }
        if (noticeSent) {
            DragonBackupConfig config = DragonBackupConfig.load();
            config.storeLocationNoticeShown = true;
            config.save();
        }
    }

    private static boolean queueRestoreArtifactsForDeletion(
        ServerPlatform server,
        Path liveWorldRoot,
        Path restoreSessionRoot,
        Path restoredEnvironmentRoot,
        String reason
    ) throws IOException {
        if (restoreSessionRoot == null || !Files.exists(restoreSessionRoot)) {
            return false;
        }
        return queueForDeletion(server, liveWorldRoot, "tempcopy", restoreSessionRoot, reason, restoredEnvironmentRoot);
    }

    /** The deletion queue (orphaned-data.json beside the world stores), or null without a world. */
    private static Path orphanManifestPath(ServerPlatform server, Path liveWorldRoot) {
        if (liveWorldRoot == null) {
            return null;
        }
        String worldName = new AbstractBackupTask(server).resolveWorldName(liveWorldRoot);
        Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
        Path backupRoot = worldStoreDir.getParent() != null ? worldStoreDir.getParent() : worldStoreDir;
        return backupRoot.resolve(ORPHAN_MANIFEST_FILE_NAME);
    }

    /**
     * Adds a folder to the deletion queue, the way the engine adds an interrupted backup's
     * temp copy: the next backup start queues it, the one after deletes it. False if it
     * could not be added.
     */
    private static boolean queueForDeletion(ServerPlatform server, Path liveWorldRoot, String category, Path path, String reason,
                                            Path environmentCopy) throws IOException {
        Path manifestPath = orphanManifestPath(server, liveWorldRoot);
        if (manifestPath == null || path == null || !Files.exists(path)) {
            return false;
        }
        String worldName = new AbstractBackupTask(server).resolveWorldName(liveWorldRoot);
        Path worldStoreDir = manifestPath.resolveSibling(worldName);

        JsonObject manifest = loadOrphanManifest(manifestPath);
        JsonArray entries = manifest.has("entries") && manifest.get("entries").isJsonArray()
            ? manifest.getAsJsonArray("entries")
            : new JsonArray();

        String restorePath = path.toAbsolutePath().normalize().toString();
        JsonObject entry = null;
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject object = element.getAsJsonObject();
            if (!category.equals(jsonString(object, "category"))) {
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

        entry.addProperty("category", category);
        entry.addProperty("path", restorePath);
        entry.addProperty("status", "orphaned");
        entry.addProperty("reason", reason);
        entry.addProperty("world_name", worldName);
        entry.addProperty("store_path", worldStoreDir.toString());
        entry.addProperty("last_seen_at", Instant.now().toString());
        if (environmentCopy != null) {
            entry.addProperty("temp_environment_copy_path", environmentCopy.toAbsolutePath().normalize().toString());
        }

        manifest.addProperty("version", 1);
        manifest.addProperty("updated_at", Instant.now().toString());
        manifest.add("entries", entries);
        writeDurably(manifestPath, manifest.toString());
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
        return restoreStatePath(new AbstractBackupTask(server).resolveGameRoot());
    }

    /**
     * A game folder's restore state, in restoreFolder. Versions before 2026-12-28 kept it beside
     * the game folder: one still there, from a restore just before an update, is used until it
     * is settled.
     */
    static Path restoreStatePath(Path gameRoot) {
        Path inside = restoreFolder(gameRoot).resolve(restoreStateName(gameRoot));
        Path earlier = earlierRestoreStatePath(gameRoot);
        return earlier != null && !Files.exists(inside) && Files.exists(earlier) ? earlier : inside;
    }

    private static Path earlierRestoreStatePath(Path gameRoot) {
        return gameRoot.getParent() == null ? null : gameRoot.getParent().resolve(restoreStateName(gameRoot));
    }

    private static String restoreStateName(Path gameRoot) {
        String name = gameRoot.getFileName() == null ? "" : gameRoot.getFileName().toString().replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return RESTORE_STATE_FILE_PREFIX + (name.isEmpty() ? "environment" : name) + ".json";
    }

    /**
     * Where a restore keeps its state, and a game folder restore its files and what it replaced:
     * a folder in the game folder that backups leave out and swaps keep in place. Never outside
     * the game folder: a server in a container often owns only its own folder (and what is above
     * a mounted one goes with the container), a launcher's sandbox lets the game write to little
     * else, and in here every move is a rename on one drive.
     */
    static Path restoreFolder(Path gameRoot) {
        return gameRoot.resolve(WORLD_SIDE_SESSIONS);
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
        long timeoutMinutes,
        String action
    ) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);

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
        Path stores = parent.resolve("_gamefolders");
        Path before = parent.resolve("_environments");  // its name in test builds before 2026-12-31 (the engine's PrivateData.gameFolders)
        if (Files.isDirectory(before) && !Files.exists(stores)) {
            try {
                Files.move(before, stores);
                Log.info("Renamed {} to {}", before, stores.getFileName());
            } catch (IOException e) {
                Log.warn("Could not rename {} to {} (it is used as it is): {}", before, stores.getFileName(), e.getMessage());
                stores = Files.isDirectory(stores) ? stores : before;
            }
        }
        return stores.resolve(environmentName);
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
                "Low disk space: the backup may need about " + formatBytes(requiredBytes) + " on the disk for the "
                    + joinDescriptions(descriptionsByFilesystem.get(entry.getKey())) + ", which has " + formatBytes(freeBytes) + " free."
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

    /** Background task for a restore: of a world, its game folder, or a range of chunks. */
    static class RestoreTask extends Thread {
        private final ServerPlatform server;
        private final Integer snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final AbstractBackupTask helper;
        private volatile boolean running = false;
        private volatile String restoreError;
        private long startTime;
        private Path restoreSessionRoot;
        private Path restoredWorldRoot;
        private Path restoredEnvironmentRoot;
        private Path progressFilePath;
        private ProgressTracker tracker;
        /** The restore is prepared and the world closes for the swap. */
        private boolean prepared;
        /** The restore state says that the world closing cancelled it (recordCancelledByClose). */
        private boolean closeRecorded;
        /** Set for a chunk restore: the rest of the prepared world is the world as it is now. */
        ChunkRestoreRequest chunks;
        /** What the restore writes (the engine's snapshot-counts), once seedRestoreProgressTotals has run. */
        private long restoreBytes;
        /** World and game folder restores: players without a Dragon Backup level are kept out meanwhile. */
        private RestoreLockout lockout;
        /** Where a world (or chunk) restore is prepared: on the world's drive when it can be (worldRestoreSessionBase). */
        private Path sessionBase;

        RestoreTask(ServerPlatform server, Integer snapshotVersion, Integer environmentSnapshotVersion) {
            super("DragonBackup-RestoreTask");
            this.server = server;
            this.snapshotVersion = snapshotVersion;
            this.environmentSnapshotVersion = environmentSnapshotVersion;
            this.helper = new AbstractBackupTask(server);
            this.helper.problemKind = RecentProblems.RESTORE;
            this.setDaemon(false);
        }

        /** Running from here on, so a cancel or another start right after this one sees it. */
        @Override
        public synchronized void start() {
            running = true;
            try {
                super.start();
            } catch (RuntimeException | Error e) {
                running = false;
                throw e;
            }
        }

        @Override
        public void run() {
            running = true;
            startTime = System.currentTimeMillis();
            helper.startTime = startTime;
            helper.restoreForceHint = restoreForceHint();

            boolean screen = DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient();
            if (screen) {
                // Its screen covers the world from now on (SingleplayerRestoreFlow), with a Cancel button.
                String player = helper.request != null && helper.request.name != null ? helper.request.name : "the player";
                SingleplayerRestoreFlow.preparing(() -> helper.canceller.cancel(player), helper.canceller::committed);
            }
            try {
                DragonBackupConfig cfg = DragonBackupConfig.load();
                String storeMissing = StoreLocation.unavailable();
                if (storeMissing != null) {
                    helper.notifyOps("§cRestore aborted: " + storeMissing);
                    return;
                }
                String linked = chunks == null ? linkedWorldRefusal(server, snapshotVersion != null, environmentSnapshotVersion != null) : null;
                if (linked != null) {
                    helper.notifyOps("§cRestore aborted: " + linked);  // the link appeared, or the setting changed, since it was asked for
                    return;
                }
                if (chunks == null) {
                    // A chunk restore keeps what happens outside its chunks; this one replaces everything.
                    lockout = RestoreLockout.start(server, helper::notifyOps);
                }
                helper.announceTempCopyQueueSummary(advanceTempCopyQueue(helper, cfg));

                Path liveWorldRoot = helper.liveWorldRoot != null ? helper.liveWorldRoot : helper.resolveWorldRoot();
                if (!helper.isWorldRoot(liveWorldRoot)) {
                    helper.notifyOps("Restore aborted: the world's folder was not found.");
                    return;
                }
                progressFilePath = resolveProgressFilePath(liveWorldRoot);
                Files.deleteIfExists(progressFilePath);
                Path liveEnvironmentRoot = helper.resolveGameRoot();
                seedRestoreProgressTotals(liveWorldRoot, liveEnvironmentRoot);
                if (environmentSnapshotVersion == null) {
                    sessionBase = helper.worldRestoreSessionBase(liveWorldRoot, restoreBytes);
                }
                if (!checkRestoreSpace(liveWorldRoot, liveEnvironmentRoot)) {
                    return;
                }
                List<String> plan = ProgressTracker.backupPlan(true, true);
                if (chunks == null) {
                    plan.add(ProgressEstimate.RESTORE);  // a chunk restore's own part runs while the world is closed
                }
                tracker = ProgressTracker.begin(server, true, progressFilePath, plan);

                if (chunks != null) {
                    runChunkRestoreInPlace(liveWorldRoot);
                    return;
                }

                if (environmentSnapshotVersion != null && cfg.backupAllWorldsBeforeGameFolderRestore) {
                    List<WorldBackupTarget> additionalTargets = collectAdditionalWorldBackupTargets(server, liveWorldRoot);
                    for (WorldBackupTarget target : additionalTargets) {
                        StandaloneBackupResult result = runTrackedStandaloneWorldBackup(target);
                        if (!result.success) {
                            helper.notifyOps(
                                "Restore aborted: the backup of "
                                    + target.worldName
                                    + " before it failed"
                                    + (result.reason != null ? ": " + result.reason : ".")
                            );
                            return;
                        }
                    }
                }

                tracker.copying(true);
                helper.pauseSavingAndWait("restore");

                if (!helper.createTempWorldCopy()) {
                    helper.enableWorldSaving();
                    helper.notifyOps("Restore aborted: the world could not be copied for the backup before it.");
                    return;
                }
                tracker.copying(false);
                if (snapshotVersion == null) {
                    helper.enableWorldSaving();  // the world stays as it is: what happens in it until the close is kept
                }

                Process preRestoreBackup = helper.spawnBackupProcess(
                    buildCurrentWorldPreRestoreBackupName(),
                    true,
                    environmentSnapshotVersion != null || DragonBackupConfig.load().backupGameFolder,
                    progressFilePath.toAbsolutePath().toString()
                );
                if (preRestoreBackup == null) {
                    helper.enableWorldSaving();
                    helper.notifyOps("Restore aborted: the backup before it could not start.");
                    return;
                }

                helper.activeBackupProcess = preRestoreBackup;
                int backupExitCode = waitForRestoreProcess(preRestoreBackup);
                helper.activeBackupProcess = null;
                if (backupExitCode != 0) {
                    helper.enableWorldSaving();
                    notifyPreRestoreBackupFailure(backupExitCode);
                    return;
                }

                helper.recordSuccessfulBackup();
                if (snapshotVersion != null) {
                    announceRestorePhase("The backup before the restore is complete. Restoring snapshot #" + snapshotVersion + "...");
                } else {
                    announceRestorePhase("The backup before the restore is complete. Restoring game folder snapshot #" + environmentSnapshotVersion + "...");
                }

                boolean restoreEnvironment = environmentSnapshotVersion != null;
                Path worldRelativePath = null;
                if (restoreEnvironment) {
                    try {
                        worldRelativePath = liveEnvironmentRoot.relativize(liveWorldRoot);
                    } catch (Exception e) {
                        helper.enableWorldSaving();
                        helper.notifyOps("Restore aborted: the world's folder is not inside the game folder; restore the two one at a time.");
                        return;
                    }
                    restoreSessionRoot = restoreFolder(liveEnvironmentRoot).resolve("dragonbackup_env_restore_" + startTime);
                    restoredEnvironmentRoot = restoreSessionRoot.resolve(liveEnvironmentRoot.getFileName().toString());
                    restoredWorldRoot = restoredEnvironmentRoot.resolve(worldRelativePath);
                } else {
                    restoreSessionRoot = sessionBase.resolve("dragonbackup_restore_" + startTime);
                    restoredWorldRoot = restoreSessionRoot.resolve(liveWorldRoot.getFileName().toString());
                }
                Files.createDirectories(restoreSessionRoot);

                if (restoreEnvironment) {
                    if (!runEnvironmentRestoreProcess(liveWorldRoot, liveEnvironmentRoot, restoredEnvironmentRoot)) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }

                    // A world in the game folder snapshot (made while a rule let it in) must
                    // not mix with the restored one: the world restore starts from nothing.
                    if (snapshotVersion != null && Files.exists(restoredWorldRoot)) {
                        Log.warn("Game folder snapshot #{} holds a copy of the world {}; the world restore replaces it",
                            environmentSnapshotVersion, worldRelativePath);
                        deleteRecursively(restoredWorldRoot);
                    }
                    if (snapshotVersion != null && !runRestoreProcess(liveWorldRoot, restoredWorldRoot, snapshotVersion.intValue(), keptFilesRecord())) {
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

                    if (!helper.canceller.commit()) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    Path rollbackEnvironmentRoot = restoreSessionRoot.resolveSibling(
                        liveEnvironmentRoot.getFileName().toString() + "__dragonbackup_old_" + startTime);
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
                    if (!runRestoreProcess(liveWorldRoot, restoredWorldRoot, snapshotVersion.intValue(), keptFilesRecord())) {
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

                    if (!helper.canceller.commit()) {
                        helper.enableWorldSaving();
                        cleanupRestoreArtifacts();
                        return;
                    }
                    Path rollbackWorldRoot = restoreSessionRoot.resolve("rollback").resolve(liveWorldRoot.getFileName().toString() + "__dragonbackup_old_" + startTime);
                    recordPreparedRestoreState(liveWorldRoot, restoredWorldRoot, rollbackWorldRoot);
                }
                prepared = true;
                if (tracker != null) {
                    tracker.end(true);
                }
                notifyRestorePrepared();
                requestServerShutdown();
            } catch (Exception e) {
                Log.error("Restore task failed with exception", e);
                helper.enableWorldSaving();
                helper.notifyOps("Restore failed: " + e.getMessage());
                cleanupRestoreArtifacts();
            } finally {
                if (tracker != null && !prepared) {
                    tracker.end(false);
                }
                if (helper.canceller.cancelled() && !prepared) {
                    if (restoreSessionRoot != null) {
                        try {
                            deleteRecursively(restoreSessionRoot);
                        } catch (IOException e) {
                            Log.warn("Could not delete the cancelled restore's files at {} yet (queued): {}", restoreSessionRoot, e.getMessage());
                        }
                    }
                    helper.finishCancelled((chunks != null ? "Chunk restore" : "Restore") + " cancelled by " + helper.canceller.by()
                        + "; the world was not changed.");
                    recordCancelledByClose(this);
                }
                if (screen && !prepared) {
                    SingleplayerRestoreFlow.ended();  // back to the world, with what happened in chat
                }
                if (prepared || !helper.canceller.cancelled()) {
                    helper.problemsOver();
                }
                if (lockout != null && !prepared) {
                    lockout.stop();  // prepared: it lasts until the server closes for the swap
                }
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
         * A chunk restore: backs up only the range (saving pauses just
         * while its chunks are copied), then puts the snapshot's chunks into the live world's
         * region files once the world has closed (the engine's complete-restore-swap,
         * "prepared_chunks"). Only the range's region files are rewritten, and everything
         * outside the range keeps what was saved up to the shutdown.
         */
        private void runChunkRestoreInPlace(Path liveWorldRoot) throws Exception {
            helper.chunkRange = chunks;
            tracker.copying(true);
            helper.pauseSavingAndWait("restore");
            boolean copied = helper.createTempWorldCopy();
            helper.enableWorldSaving();
            tracker.copying(false);
            if (!copied) {
                helper.notifyOps("Restore aborted: the chunks could not be copied for the backup before it.");
                return;
            }
            Process preRestoreBackup = helper.spawnBackupProcess(buildCurrentWorldPreRestoreBackupName(), true, false,
                progressFilePath.toAbsolutePath().toString());
            if (preRestoreBackup == null) {
                helper.notifyOps("Restore aborted: the backup before it could not start.");
                return;
            }
            helper.activeBackupProcess = preRestoreBackup;
            int backupExitCode = waitForRestoreProcess(preRestoreBackup);
            helper.activeBackupProcess = null;
            if (backupExitCode != 0) {
                notifyPreRestoreBackupFailure(backupExitCode);
                return;
            }
            Integer preRestoreVersion = preRestoreSnapshotVersion();
            if (!helper.canceller.commit()) {
                return;
            }
            restoreSessionRoot = sessionBase.resolve("dragonbackup_restore_" + startTime);
            Files.createDirectories(restoreSessionRoot);
            recordPreparedChunkRestoreState(liveWorldRoot);
            boolean reopen = DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient()
                && DragonBackupConfig.load().reopenWorldAfterRestore;
            prepared = true;
            tracker.end(true);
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
                    "Restore aborted: the backup before it failed its check"
                        + (reason != null ? ": " + reason : ".")
                );
                return;
            }

            if (reason != null && reason.contains("backups keep at least") && !forced()) {
                reason = reason + " " + restoreForceHint();
            }
            helper.notifyOps(
                "Restore aborted: the backup before it failed"
                    + (reason != null ? ": " + reason : " (exit code " + exitCode + ").")
            );
        }

        private StandaloneBackupResult runTrackedStandaloneWorldBackup(WorldBackupTarget target) {
            AbstractBackupTask trackedHelper = new AbstractBackupTask(server);
            trackedHelper.problemKind = helper.problemKind;
            trackedHelper.problemRun = helper.problemRun;
            trackedHelper.request = helper.request;
            trackedHelper.canceller = helper.canceller;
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
                    return StandaloneBackupResult.failed(target.worldName, trackedHelper.tempCopyFailure, false);
                }

                Process backupProcess = trackedHelper.spawnBackupProcess(
                    buildAdditionalWorldPreRestoreBackupName(),
                    true,
                    false,
                    progressFilePath.toAbsolutePath().toString()
                );
                if (backupProcess == null) {
                    return StandaloneBackupResult.failed(target.worldName, "the backup engine could not start", false);
                }

                trackedHelper.activeBackupProcess = backupProcess;
                int exitCode = waitForRestoreProcess(backupProcess);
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
                if (trackedHelper.canceller.cancelled()) {
                    trackedHelper.deleteTempCopy();
                }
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

        /** Snapshot written by the pre-restore backup (from its notification file). */
        private Integer preRestoreSnapshotVersion() {
            JsonObject notify = helper.readNotificationFile();
            if (notify == null || !notify.has("latest_snapshot_version") || notify.get("latest_snapshot_version").isJsonNull()) {
                return null;
            }
            return Integer.valueOf(notify.get("latest_snapshot_version").getAsInt());
        }

        /**
         * Where the engine records the files it left in the world as they are, for the swap to
         * move into the restored one: a restore writes only what differs.
         */
        private Path keptFilesRecord() {
            return restoreSessionRoot.resolve("kept-files.json");
        }

        /** As keptFilesRecord, for the game folder. */
        private Path keptGameFolderFilesRecord() {
            return restoreSessionRoot.resolve("kept-game-folder-files.json");
        }

        /** keptFiles: see keptFilesRecord. */
        private boolean runRestoreProcess(Path liveWorldRoot, Path outputPath, int version, Path keptFiles) {
            try {
                DragonBackupConfig cfg = DragonBackupConfig.load();
                List<String> enginePrefix = helper.restoreEngineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("Restore failed: the backup engine is missing.");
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
                // What the swap replaces with the current copy is not written at all.
                Collections.addAll(command, "--swap-into", liveWorldRoot.toAbsolutePath().toString(), "--snapshot-kind", "world",
                    "--backup-policy-file", DragonBackupConfig.getWorldPolicyFile().toAbsolutePath().toString(),
                    "--restore-policy-file", DragonBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());
                Collections.addAll(command, "--outside-links", cfg.outsideLinksMode());
                Collections.addAll(command, "--keep-unchanged", keptFiles.toAbsolutePath().toString());
                if (forced()) {
                    command.add("--keep-free=0");
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);

                Log.info("Spawning restore process: {}", String.join(" ", command));
                Process restoreProcess = pb.start();
                int exitCode = waitForRestoreProcess(restoreProcess);
                if (exitCode != 0) {
                    helper.notifyOps("Restore of snapshot #" + version + " failed: " + restoreFailure(exitCode));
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
                List<String> enginePrefix = helper.restoreEngineCommand(cfg);
                if (enginePrefix == null || enginePrefix.isEmpty()) {
                    helper.notifyOps("Restore failed: the backup engine is missing.");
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
                // What the swap replaces with the current copy (every world among it) is not written at all.
                // Confirmed in game already (/dragonbackup restore confirm, after the warning).
                command.add("--confirm");
                Collections.addAll(command, "--swap-into", liveEnvironmentRoot.toAbsolutePath().toString(), "--snapshot-kind",
                    "environment", "--backup-policy-file", DragonBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString(),
                    "--restore-policy-file", DragonBackupConfig.getEnvironmentRestorePolicyFile().toAbsolutePath().toString());
                for (com.google.gson.JsonElement relative : environmentPreserveExcludes(liveWorldRoot, liveEnvironmentRoot)) {
                    Collections.addAll(command, "--exclude-path", relative.getAsString());
                }
                Collections.addAll(command, "--outside-links", cfg.outsideLinksMode());
                Collections.addAll(command, "--keep-unchanged", keptGameFolderFilesRecord().toAbsolutePath().toString());
                if (forced()) {
                    command.add("--keep-free=0");
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);

                Log.info("Spawning game folder restore process: {}", String.join(" ", command));
                Process restoreProcess = pb.start();
                int exitCode = waitForRestoreProcess(restoreProcess);
                if (exitCode != 0) {
                    helper.notifyOps("Restore of game folder snapshot #" + environmentSnapshotVersion + " failed: "
                        + restoreFailure(exitCode));
                    return false;
                }

                if (!verifyPreparedRestoreOutput(outputPath, true)) {
                    return false;
                }

                return true;
            } catch (Exception e) {
                Log.error("Failed to run game folder restore process", e);
                helper.notifyOps("Game folder restore failed: " + e.getMessage());
                return false;
            }
        }

        /** The engine's error line from the last restore process ("Error: ..."), or the exit code. */
        private String restoreFailure(int exitCode) {
            String error = restoreError;
            int hint = error != null ? error.indexOf("(--keep-free 0 restores anyway") : -1;
            if (hint >= 0) {
                return error.substring(0, hint) + restoreForceHint();
            }
            return error != null ? error : "exit code " + exitCode;
        }

        private boolean forced() {
            return helper.request != null && helper.request.force;
        }

        /** How to restore anyway, after a restore (or its pre-restore backup) refused for space. */
        private String restoreForceHint() {
            return "Adding force to /dragonbackup restore" + (chunks != null ? " chunks" : "") + " restores anyway (and backs up"
                + " first anyway), if you accept that the disk may fill up.";
        }

        /**
         * Before anything else (unless forced): room for what the restore writes where it
         * writes it, with the reserve backups keep (1 GB, or a tenth of what is restored if
         * more) still free. A chunk restore rewrites a few region files in place: the reserve
         * alone. Its pre-restore backup checks its own space, and the engine checks again
         * before and while it writes.
         */
        private boolean checkRestoreSpace(Path liveWorldRoot, Path liveEnvironmentRoot) {
            if (forced()) {
                return true;
            }
            Path place = chunks != null ? liveWorldRoot : environmentSnapshotVersion != null
                ? restoreFolder(liveEnvironmentRoot)
                : sessionBase;
            long reserve = AbstractBackupTask.reserveFor(restoreBytes);
            // Where the restore is written, then where its pre-restore backup copies the world and
            // stores it (on another drive when the restore is prepared beside the world).
            List<Path> places = new ArrayList<Path>();
            places.add(place);
            if (chunks == null) {
                places.add(new File(DragonBackupConfig.getTempCopyBase()).toPath());
                places.add(new File(DragonBackupConfig.getBackupStore()).toPath());
            }
            for (int i = 0; i < places.size(); i++) {
                Path existing = existingPathForUsage(places.get(i));
                long free = existing.toFile().getUsableSpace();  // 0: unknown
                long written = i == 0 ? restoreBytes : 0L;
                if (free > 0L && free - written < reserve) {
                    return refuseForSpace(existing, free, written, reserve);
                }
            }
            return true;
        }

        private boolean refuseForSpace(Path existing, long free, long written, long reserve) {
            String message = "Restore not started: only " + formatBytes(free) + " is free on the disk holding " + existing
                + (written > 0L ? ", the restore writes " + formatBytes(written) + " there," : ",")
                + " and restores keep at least " + formatBytes(reserve) + " free there (1 GB, or a tenth of what is restored if"
                + " more) so the game and other programs can still save. Free some space there. " + restoreForceHint();
            Log.error(message);
            helper.notifyOps("§c" + message);
            return false;
        }

        private int waitForRestoreProcess(Process process) {
            helper.canceller.track(process);
            restoreError = null;
            try {
                Thread reader = new Thread(() -> {
                    try (Scanner scanner = new Scanner(process.getInputStream())) {
                        while (scanner.hasNextLine()) {
                            String line = scanner.nextLine();
                            if (line.startsWith("Error: ")) {
                                restoreError = line.substring("Error: ".length());
                                Log.warn("[backup] {}", line);
                            } else if (DragonBackupConfig.isVerbose()) {
                                Log.info("[backup] {}", line);
                            }
                        }
                    }
                }, "DragonBackup-RestoreOutputReader");
                reader.start();

                // The progress tracker reads the progress file and shows it.
                int exitCode = process.waitFor();
                reader.join(2000);
                return exitCode;
            } catch (InterruptedException e) {
                Log.error("Restore process interrupted", e);
                process.destroyForcibly();
                return -1;
            }
        }

        private void seedRestoreProgressTotals(Path liveWorldRoot, Path liveEnvironmentRoot) throws IOException, InterruptedException {
            DragonBackupConfig cfg = DragonBackupConfig.load();
            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath();

            long[] total = new long[4];
            if (environmentSnapshotVersion != null) {
                Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot));
                long[] environmentCounts = querySnapshotCounts(cfg, environmentStoreDir, environmentSnapshotVersion.intValue());
                for (int i = 0; i < total.length; i++) {
                    total[i] += environmentCounts[i];
                }
            }
            if (snapshotVersion != null && chunks == null) {
                long[] worldCounts = querySnapshotCounts(cfg, worldStoreDir, snapshotVersion.intValue());
                for (int i = 0; i < total.length; i++) {
                    total[i] += worldCounts[i];
                }
            }

            restoreBytes = total[3];
            // The restore's totals, before the pre-restore backup runs, so that the estimate
            // counts the whole operation from the start.
            JsonObject progress = readProgressFile(progressFilePath);
            if (progress == null) {
                progress = new JsonObject();
            }
            progress.addProperty("restore_region_total", total[0]);
            progress.addProperty("restore_region_completed", 0);
            progress.addProperty("restore_non_region_total", total[1]);
            progress.addProperty("restore_non_region_completed", 0);
            progress.addProperty("restore_work_total", total[2]);
            progress.addProperty("restore_work_completed", 0);
            progress.addProperty("updated_at", Instant.now().toString());
            writeProgressFile(progressFilePath, progress);
        }

        /** {region files, other files, work, bytes} a restore of the snapshot involves (the engine's snapshot-counts). */
        private long[] querySnapshotCounts(DragonBackupConfig cfg, Path storeDir, int version) throws IOException, InterruptedException {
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

            String output = runStructuredMaintenanceCommand(command, 2L, "read the counts of snapshot " + version);
            int start = output.startsWith("{") ? 0 : output.indexOf("\n{") + 1;  // past any line before the JSON
            output = output.substring(Math.max(0, start));

            JsonObject counts;
            try {
                counts = (JsonObject) JsonParser.class.getMethod("parseString", String.class).invoke(null, output);
            } catch (Exception ignored) {
                counts = new JsonParser().parse(output).getAsJsonObject();
            }
            return new long[] {
                helper.jsonLong(counts, "region_file_count"),
                helper.jsonLong(counts, "other_file_count"),
                helper.jsonLong(counts, "work"),
                helper.jsonLong(counts, "total_bytes")
            };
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
                PROGRESS_FILE_PREFIX + startTime + ".json"
            ).toPath();
        }

        private boolean verifyPreparedRestoreOutput(Path outputPath, boolean environmentRestore) {
            try {
                if (outputPath == null || !Files.isDirectory(outputPath)) {
                    helper.notifyOps(environmentRestore
                        ? "Game folder restore failed: the restored files were not created."
                        : "Restore failed: the restored world files were not created.");
                    return false;
                }

                // A game folder restore may write nothing: all of it may be what the swap keeps
                // as it is (left out of the restore). A world's level.dat is always written.
                try (java.util.stream.Stream<Path> children = Files.list(outputPath)) {
                    if (!environmentRestore && !children.findAny().isPresent()) {
                        helper.notifyOps("Restore failed: the restored world folder is empty.");
                        return false;
                    }
                }

                return true;
            } catch (IOException e) {
                helper.notifyOps((environmentRestore
                    ? "Game folder restore failed while checking the restored files: "
                    : "Restore failed while checking the restored files: ") + e.getMessage());
                return false;
            }
        }

        /**
         * A world restored with the game folder from a snapshot of several folders (Bukkit's
         * <level>, <level>_nether, ...) comes out as a folder holding them: puts each where
         * it belongs in the restored game folder, replacing any old copy the game folder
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
                            Log.warn("Game folder snapshot #{} holds a copy of the world folder {}; the world restore replaces it",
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
                Path prepared = restoredEnvironmentRoot != null ? restoredEnvironmentRoot : restoredWorldRoot;
                helper.notifyOps("What was restored so far is in " + (prepared != null && Files.exists(prepared) ? prepared : restoreSessionRoot).toAbsolutePath()
                    + ", deleted by the second backup from now. It is not whole: do not put it in place yourself.");
            } catch (Exception e) {
                Log.warn("Failed to queue restore temp directory {} for later cleanup: {}", restoreSessionRoot, e.getMessage());
            }
        }

        private void notifyRestorePrepared() {
            final StringBuilder message = new StringBuilder();
            if (snapshotVersion == null) {
                message.append("Restore of game folder snapshot #").append(environmentSnapshotVersion);
            } else {
                message.append("Restore of world snapshot #").append(snapshotVersion);
                if (environmentSnapshotVersion != null) {
                    message.append(" and game folder snapshot #").append(environmentSnapshotVersion);
                }
            }
            message.append(" is ready.");
            boolean singleplayer = DragonBackupWorldSettings.isSingleplayerServer(server) && server.isClient();
            if (environmentSnapshotVersion != null) {
                message.append(singleplayer
                    ? "\nMinecraft closes now to finish it (if it stays open, close it yourself); start it again a minute later."
                    : "\nThe server stops now to finish it; start it again a minute later.");
            } else if (singleplayer) {
                message.append("\nThe world closes now to put it in place" + (DragonBackupConfig.load().reopenWorldAfterRestore ? ", then opens again." : "."));
            } else {
                message.append("\nThe server stops now to put it in place; start it again afterwards.");
            }
            message.append("\nWhat it replaces is kept for a while; chat says where at the next start.");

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
            if (Files.isRegularFile(keptFilesRecord())) {
                state.addProperty("kept_files", keptFilesRecord().toAbsolutePath().toString());
            }
            state.addProperty("world_backup_policy_file", DragonBackupConfig.getWorldPolicyFile().toAbsolutePath().toString());
            state.addProperty("world_restore_policy_file", DragonBackupConfig.getWorldRestorePolicyFile().toAbsolutePath().toString());
            if (restoreSessionRoot != null) {
                state.addProperty("restore_session_root", restoreSessionRoot.toAbsolutePath().toString());
            }
            if ("on".equals(DragonBackupConfig.load().linkedWorldsMode())) {
                state.addProperty("swap_through_link", true);  // the engine swaps a linked world folder only then
            }
            if (DragonBackupConfig.load().restoreThroughLinks) {
                state.addProperty("restore_through_links", true);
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
            if (DragonBackupConfig.load().restoreThroughLinks) {
                state.addProperty("restore_through_links", true);
            }

            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot)).toAbsolutePath().normalize();
            state.addProperty("store_path", worldStoreDir.toString());
            state.addProperty("environment_store_path", environmentStoreDir.toString());
            if (Files.isRegularFile(keptFilesRecord())) {
                state.addProperty("kept_files", keptFilesRecord().toAbsolutePath().toString());
            }
            if (Files.isRegularFile(keptGameFolderFilesRecord())) {
                state.addProperty("kept_environment_files", keptGameFolderFilesRecord().toAbsolutePath().toString());
            }
            state.add("environment_preserve_exclude_relpaths", environmentPreserveExcludes(liveWorldRoot, liveEnvironmentRoot));
            writeRestoreState(server, state);
        }

        /**
         * The game folder's paths (relative) a game folder restore keeps as they are: the
         * world, the stores, the temporary copies, and everything game folder backups leave
         * out, including the other folders of a split world (Bukkit's <level>_nether) and
         * worlds the server has not loaded.
         */
        private JsonArray environmentPreserveExcludes(Path liveWorldRoot, Path liveEnvironmentRoot) {
            JsonArray excludePaths = new JsonArray();
            excludePaths.add(new com.google.gson.JsonPrimitive(
                liveEnvironmentRoot.relativize(liveWorldRoot).toString().replace(File.separatorChar, '/')));
            String worldName = helper.resolveWorldName(liveWorldRoot);
            Path worldStoreDir = new File(DragonBackupConfig.getBackupStore(), worldName).toPath().toAbsolutePath().normalize();
            Path environmentStoreDir = defaultEnvironmentStorePath(worldStoreDir, helper.resolveEnvironmentName(liveEnvironmentRoot)).toAbsolutePath().normalize();
            Path tempBaseDir = new File(DragonBackupConfig.getTempCopyBase()).toPath().toAbsolutePath().normalize();
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, worldStoreDir);
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, environmentStoreDir);
            addRelativeExcludePath(excludePaths, liveEnvironmentRoot, tempBaseDir);
            for (Path excluded : helper.environmentExcludePaths(liveWorldRoot)) {
                addRelativeExcludePath(excludePaths, liveEnvironmentRoot, excluded);
            }
            return excludePaths;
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
                    helper.notifyOps("Restore failed: the backup engine is missing.");
                    return false;
                }

                final boolean stay = staysForTheSwap(server);
                final Process swapper = startDetachedWorldRestoreHelper(runFromCopy(enginePrefix, restoreSessionRoot),
                    getRestoreStatePath(server), restoreSessionRoot.resolve("gamefolder-restore-helper.log").toFile(), stay);
                if (swapper == null) {
                    helper.notifyOps("Restore failed: the program that finishes it once the game has closed could not start.");
                    return false;
                }
                if (stay) {
                    try {
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> letHelperSwap(swapper), "DragonBackup-EnvironmentRestoreShutdownHook"));
                    } catch (IllegalStateException e) {
                        Log.info("The server is exiting already; the restore is swapped in after that");
                    }
                }
                return true;
            } catch (Exception e) {
                Log.error("Failed to start deferred game folder restore helper", e);
                helper.notifyOps("Restore failed: the program that finishes it once the game has closed could not start.");
                return false;
            }
        }

        private void requestServerShutdown() {
            helper.runServerTaskSafely(() -> {
                if (environmentSnapshotVersion != null) {
                    if (DragonBackupWorldSettings.isSingleplayerServer(server) && invokeClientShutdown()) {
                        Log.info("Requested full client shutdown for deferred game folder restore");
                        return;
                    }
                    if (requestServerStop()) {
                        Log.info("Requested process shutdown for deferred game folder restore");
                        if (DragonBackupWorldSettings.isSingleplayerServer(server)) {
                            helper.notifyOps("The restore finishes once Minecraft has closed. If it stays open, close it yourself.");
                        }
                        return;
                    }
                    Log.error("Could not find a compatible shutdown method for deferred game folder restore");
                    helper.notifyOps("Restore failed: the game could not be closed to finish it.");
                    helper.enableWorldSaving();
                    return;
                }
                if (DragonBackupWorldSettings.isSingleplayerServer(server) && restoreSessionRoot != null && server.isClient()) {
                    // World-only restore: to the restore screen; the swap runs when the
                    // integrated server has finished shutting down, and the world reopens.
                    String worldFolder = liveWorldFolderName();
                    if (server.requestLeaveToTitle(worldFolder, DragonBackupConfig.load().reopenWorldAfterRestore)) {
                        Log.info("Requested leaving world {} for the restore screen and the swap", worldFolder);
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
                helper.notifyOps("The restore is ready, but Dragon Backup could not close the world.");
                helper.notifyOps("Close the world (or stop the server) yourself to finish it; what is done in the world until then is lost.");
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
                        swapAtExit(server, restoreSessionRoot);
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
        private final Canceller canceller = new Canceller();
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

        /** Running from here on, so a cancel or another start right after this one sees it. */
        @Override
        public synchronized void start() {
            running = true;
            try {
                super.start();
            } catch (RuntimeException | Error e) {
                running = false;
                throw e;
            }
        }

        @Override
        public void run() {
            running = true;
            AbstractBackupTask helper = new AbstractBackupTask(server);
            helper.request = request;
            helper.canceller = canceller;
            int successCount = 0;
            List<String> failures = new ArrayList<String>();
            String storeMissing = StoreLocation.unavailable();
            if (storeMissing != null) {
                helper.notifyOps("§cAll-world backup failed: " + storeMissing);
                running = false;
                currentAllWorldBackupTask = null;
                return;
            }
            helper.tracker = ProgressTracker.begin(server, false, helper.progressFile(helper.resolveWorldRoot()),
                ProgressTracker.backupPlan(false, DragonBackupConfig.load().validate));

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
                    if (canceller.cancelled()) {
                        break;
                    }
                    StandaloneBackupResult result;
                    List<Path> roots = new ArrayList<Path>();
                    roots.add(target.worldRoot);
                    if (target.currentWorld) {
                        roots.addAll(helper.additionalWorldRoots(target.worldRoot));
                    }
                    String linked = linkedWorldBackupRefusal(server, roots);
                    if (linked != null) {
                        result = StandaloneBackupResult.failed(target.worldName, linked, false);
                    } else if (target.currentWorld) {
                        helper.startTime = System.currentTimeMillis();
                        helper.liveWorldRoot = target.worldRoot;
                        helper.backupWorldName = target.worldName;
                        try {
                            helper.pauseSavingAndWait("all-world backup");
                            if (!helper.createTempWorldCopy()) {
                                result = StandaloneBackupResult.failed(target.worldName, helper.tempCopyFailure, false);
                            } else {
                                helper.enableWorldSaving();
                                Process backupProcess = helper.spawnBackupProcess(snapshotName, false, false);
                                if (backupProcess == null) {
                                    result = StandaloneBackupResult.failed(target.worldName, "the backup engine could not start", false);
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
                if (canceller.cancelled()) {
                    helper.finishCancelled("All-world backup cancelled by " + canceller.by() + " after " + successCount + " world"
                        + (successCount == 1 ? "" : "s") + ".");
                } else {
                    helper.problemsOver();
                }
                helper.tracker.end(false);  // several worlds' speeds are not one world's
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
                    helper.notifyOps("§cAll-world backup aborted: the game folder backup could not start.");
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
                    helper.notifyOps("§cAll-world backup aborted: the game folder backup failed its check" + (reason != null ? ": " + reason : "."));
                } else {
                    helper.notifyOps("§cAll-world backup aborted: the game folder backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
                }
                return false;
            } catch (Exception e) {
                helper.notifyOps("§cAll-world backup aborted: the game folder backup failed: " + e.getMessage());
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
        private final Canceller canceller = new Canceller();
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

        /** Running from here on, so a cancel or another start right after this one sees it. */
        @Override
        public synchronized void start() {
            running = true;
            try {
                super.start();
            } catch (RuntimeException | Error e) {
                running = false;
                throw e;
            }
        }

        @Override
        public void run() {
            running = true;
            AbstractBackupTask helper = new AbstractBackupTask(server);
            helper.problemKind = RecentProblems.ENVIRONMENT_BACKUP;
            helper.request = request;
            helper.canceller = canceller;
            String storeMissing = StoreLocation.unavailable();
            if (storeMissing != null) {
                helper.notifyOps("§cGame folder backup failed: " + storeMissing);
                running = false;
                currentEnvironmentBackupTask = null;
                return;
            }
            helper.tracker = ProgressTracker.begin(server, false, helper.progressFile(helper.resolveWorldRoot()),
                ProgressTracker.backupPlan(false, DragonBackupConfig.load().validate));
            boolean succeeded = false;
            try {
                helper.startTime = System.currentTimeMillis();
                helper.notifyOps("§aStarting game folder backup...");
                helper.tellSpaceWarnings(true);
                Process backupProcess = helper.spawnEnvironmentBackupProcess(snapshotName, false);
                if (backupProcess == null) {
                    helper.notifyOps("§cGame folder backup failed: the backup engine could not start.");
                    return;
                }

                helper.activeBackupProcess = backupProcess;
                int exitCode = helper.waitForBackupProcess(backupProcess);
                helper.activeBackupProcess = null;
                if (exitCode == 0) {
                    succeeded = true;
                    JsonObject notify = helper.readNotificationFile();
                    helper.notifyOps("§a" + buildEnvironmentBackupSuccessMessage(notify, (System.currentTimeMillis() - startTimeMillis) / 1000L));
                    MirrorSyncs.start(null, notifyPath(notify, "environment_store_path"),
                        problem -> helper.warn(problem, DragonBackupWorldSettings.shouldNotifyOpsOnly(server), false),
                        (world, environment, versions, repaired, left) -> helper.storeDamaged(true, world, environment, versions, repaired, left));
                    return;
                }

                String reason = readBackupFailureReason(helper);
                if (exitCode == 2) {
                    helper.notifyOps("§cGame folder backup failed its check" + (reason != null ? ": " + reason : "."));
                } else {
                    helper.notifyOps("§cGame folder backup failed" + (reason != null ? ": " + reason : " (exit code " + exitCode + ")."));
                }
            } catch (Exception e) {
                Log.error("Game folder backup task failed", e);
                helper.notifyOps("§cGame folder backup failed: " + e.getMessage());
            } finally {
                if (canceller.cancelled() && !succeeded) {
                    helper.finishCancelled("Game folder backup cancelled by " + canceller.by() + ".");
                } else {
                    helper.problemsOver();
                }
                helper.tracker.end(false);  // the game folder's speeds are not the world's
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
    static void deleteRecursively(Path root) throws IOException {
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
        if (!Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            deleteFile(root);  // a file or a link itself
            return;
        }
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                if (TreeCopy.redirects(dir, attrs)) {
                    Files.deleteIfExists(dir);  // a junction itself, never what it leads to
                    return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                deleteFile(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                if (e != null) {
                    throw e;
                }
                Files.deleteIfExists(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Deletes a file or a link. Windows refuses a file marked read-only (as a copy of one in a
     * world is): that mark is taken off and the file deleted, never through a link, which
     * would change what it leads to. (The engine's FileOps.deleteWithRetries does the same.)
     */
    private static void deleteFile(Path file) throws IOException {
        try {
            Files.deleteIfExists(file);
        } catch (java.nio.file.AccessDeniedException e) {
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || !Files.getFileStore(file).supportsFileAttributeView(java.nio.file.attribute.DosFileAttributeView.class)
                || !Files.readAttributes(file, java.nio.file.attribute.DosFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS).isReadOnly()) {
                throw e;
            }
            Files.setAttribute(file, "dos:readonly", false, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            Files.deleteIfExists(file);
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
            } catch (java.nio.file.DirectoryNotEmptyException e) {
                // A folder going to another drive (a backup store set elsewhere) can only be
                // copied there: what Java throws for one that would have to be.
                if (Files.exists(to, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    throw e;
                }
                moveByCopying(from, to);
                return;
            } catch (IOException e) {
                last = e;
                pauseBeforeRetry(attempt, e);
            }
        }
        throw last;
    }

    /**
     * Moves a folder by copying: in full beside the target first, renamed into place once
     * complete and on the disk for good (a power cut must not take both), and only then is the
     * original deleted. A failed copy leaves the original as it was and no partial target.
     */
    static void moveByCopying(Path from, Path to) throws IOException {
        Path partial = to.resolveSibling(to.getFileName() + ".dragonbackup-moving");
        deleteRecursively(partial);
        try {
            TreeCopy.copyAll(from, partial);
            TreeCopy.forceAll(partial);  // on the disk for good before the original goes
            Files.move(partial, to, StandardCopyOption.ATOMIC_MOVE);
            TreeCopy.force(to.toAbsolutePath().getParent());
        } catch (IOException e) {
            try {
                deleteRecursively(partial);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        deleteRecursively(from);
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
        private static final String ENVIRONMENT_WARNING = "Warning: game folder: ";
        private static final String WORLD_WARNING = "Warning: world: ";
        /** How long a backup or restore waits for the world save before it gives up. */
        static final long SAVE_OFF_TIMEOUT_MINUTES = 10;

        private final ServerPlatform server;
        private final String defaultSnapshotName;
        final boolean scheduledBackup;
        private volatile boolean running = false;
        private volatile boolean completed = false;
        private volatile boolean savePaused = false;
        private volatile Process activeBackupProcess = null;
        /** Shared with the helpers of the operation this task is part of (a restore's backups). */
        Canceller canceller = new Canceller();
        private String tempCopyPath = null;
        /** While the world is copied: what it leaves out as unchanged since the last backup (null: nothing). */
        private EmbeddedEngine.CopySkips copySkips;
        /** The files the world's copy left out (EmbeddedEngine.copySkips), for --carried; null if none. */
        private String carriedPath;
        /** When the world's temporary copy began (System.currentTimeMillis), 0 if none: passed as --copied-at. */
        private long copyStartedAtMs = 0;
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
        /** Follows this operation's progress (its engine processes report into the tracker's file); may be null. */
        ProgressTracker tracker;

        /** What its errors and warnings are kept as (RecentProblems), and this operation's number there. */
        String problemKind = RecentProblems.BACKUP;
        long problemRun = RecentProblems.nextRun();

        /** The server's ticks around this backup (run only). */
        private LagMeter.Measurement lag;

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

        /** Running from here on, so a cancel or another start right after this one sees it. */
        @Override
        public synchronized void start() {
            running = true;
            try {
                super.start();
            } catch (RuntimeException | Error e) {
                running = false;
                throw e;
            }
        }

        @Override
        public void run() {
            running = true;
            startTime = System.currentTimeMillis();
            boolean succeeded = false;

            try {
                DragonBackupConfig cfg = DragonBackupConfig.load();
                String storeMissing = StoreLocation.unavailable();
                if (storeMissing != null) {
                    // Not a failure of the backup itself: the scheduled-failure warning would mislead.
                    notifyOps("Backup failed: " + storeMissing);
                    Log.error("Backup failed: {}", storeMissing);
                    return;
                }
                Path root = resolveWorldRoot();
                if (root != null) {
                    List<Path> roots = new ArrayList<Path>();
                    roots.add(root);
                    roots.addAll(additionalWorldRoots(root));
                    String linked = linkedWorldBackupRefusal(server, roots);
                    if (linked != null) {
                        notifyFailure(linked);
                        return;
                    }
                }
                tracker = ProgressTracker.begin(server, false, progressFile(resolveWorldRoot()), ProgressTracker.backupPlan(true, cfg.validate));
                tracker.copying(true);
                TempCopyQueueSummary tempCopyQueueSummary = advanceTempCopyQueue(this, cfg);
                announceTempCopyQueueSummary(tempCopyQueueSummary);
                if (!checkSpace()) {
                    return;
                }
                tellSpaceWarnings(false);
                announceStart();
                lag = LagMeter.begin(chunkRange != null ? "Chunk backup" : scheduledBackup ? "Scheduled backup" : "Backup");

                // Step 1: Save-off on the server thread (flush and pause writes)
                lag.phase("save");
                pauseSavingAndWait("backup");

                // Step 2: Create temp world copy while saves are paused
                lag.phase("copy");
                if (!createTempWorldCopy()) {
                    // Re-enable saving before aborting
                    enableWorldSaving();
                    notifyFailure(tempCopyFailure);
                    return;
                }

                // Step 3: Save-on (resume writes) - world is live again
                enableWorldSaving();
                tracker.copying(false);
                if (canceller.cancelled()) {
                    return;
                }

                // Step 4: Run the backup engine on the temp copy
                lag.phase("engine");
                Process backupProcess = spawnBackupProcess(defaultSnapshotName);
                if (backupProcess == null) {
                    notifyFailure("the backup engine could not start");
                    return;
                }
                activeBackupProcess = backupProcess;

                // Step 5: Wait for completion
                int exitCode = waitForBackupProcess(backupProcess);
                succeeded = exitCode == 0;

                // Step 6: Handle result. The task counts as over before players hear how it
                // went, so a command sent on that message (a restore, say) is not refused as
                // coming while a backup still runs.
                endMeasurements(succeeded);
                activeBackupProcess = null;
                running = false;
                handleBackupResult(exitCode);

            } catch (Exception e) {
                Log.error("Backup task failed with exception", e);
                // Ensure saving is re-enabled on error
                enableWorldSaving();
                notifyFailure(e.getMessage() != null ? e.getMessage() : e.toString());
            } finally {
                if (canceller.cancelled() && !succeeded) {
                    String message = (chunkRange != null ? "Chunk backup" : scheduledBackup ? "Scheduled backup" : "Backup")
                        + " cancelled by " + canceller.by() + ".";
                    finishCancelled(message);
                    if (canceller.closing()) {
                        enqueueStartupNotification(message);
                    }
                }
                if (succeeded || !canceller.cancelled()) {
                    problemsOver();
                }
                if (scheduledBackup && !succeeded) {
                    BackupScheduler.backupStillDue();
                }
                endMeasurements(succeeded);
                activeBackupProcess = null;
                running = false;
                completed = true;
            }
        }

        /** The space estimates for whoever asked for the backup: they walk the world, so never on the server thread. */
        void tellSpaceWarnings(boolean environment) {
            if (request == null || request.asked == null) {
                return;
            }
            for (String warning : environment ? getEnvironmentBackupSpaceWarnings(server) : getBackupSpaceWarnings(server)) {
                runServerTaskSafely(() -> request.asked.sendMessage("§e" + warning), "send a space warning");
            }
        }

        /** The progress estimate and the lag line, once (the result is decided). */
        private void endMeasurements(boolean succeeded) {
            if (tracker != null) {
                tracker.end(succeeded);
                tracker = null;
            }
            if (lag != null) {
                Path root = liveWorldRoot != null ? liveWorldRoot : resolveWorldRoot();
                int threads = DragonBackupConfig.load().backupThreads;
                lag.end(root == null ? null : new File(DragonBackupConfig.getBackupStore(),
                    backupWorldName != null ? backupWorldName : resolveWorldName(root)).toPath(),
                    threads > 0 ? threads : EmbeddedEngine.defaultThreads());
                lag = null;
            }
        }

        /**
         * After a cancel: saving resumed, the temp copy deleted, and the operators (or
         * everyone, as for other backup messages) told, even for a quiet scheduled backup.
         */
        void finishCancelled(String message) {
            if (savePaused) {
                enableWorldSaving();
            }
            deleteTempCopy();
            Log.info(message);
            runServerTaskSafely(() -> broadcastMessage("§e[DragonBackup] " + message, DragonBackupWorldSettings.shouldNotifyOpsOnly(server)),
                "broadcast cancel");
        }

        void deleteTempCopy() {
            String path = tempCopySessionPath != null ? tempCopySessionPath : tempCopyPath;
            if (path == null) {
                return;
            }
            try {
                deleteRecursively(Paths.get(path));
            } catch (IOException e) {
                Log.warn("Could not delete the temp copy {}: {}", path, e.getMessage());
            }
        }

        /** A new progress file for an operation on this world (in its notification folder). */
        Path progressFile(Path worldRoot) {
            String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(worldRoot);
            return new File(DragonBackupConfig.load().getNotifyDirectory(worldName),
                PROGRESS_FILE_PREFIX + System.currentTimeMillis() + ".json").toPath();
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
            if (stopping.get() == server) {
                SAVING_PAUSED.remove(this);
                return;  // worldClosing resumed it, on the server thread
            }
            CompletableFuture<Void> saveOn = new CompletableFuture<>();
            try {
                server.execute(() -> {
                    try {
                        resumeSavingNow();
                    } finally {
                        saveOn.complete(null);
                    }
                });
                saveOn.get(10, TimeUnit.SECONDS);
            } catch (IllegalStateException e) {
                Log.warn("World saving not resumed: {}", e.getMessage());  // the server has stopped
            } catch (Exception e) {
                if (stopping.get() != server) {
                    Log.error("Timeout waiting for save-on to complete", e);
                }
            } finally {
                SAVING_PAUSED.remove(this);
            }
        }

        /** Server thread. */
        private void resumeSavingNow() {
            try {
                server.resumeSaving();
                savePaused = false;
                Log.info("World saving resumed (save-on)");
            } catch (Exception e) {
                Log.error("Error during save-on", e);
            }
        }

        /** Server thread, before the world's last save (onServerStopping). A restore ready to swap goes ahead. */
        private void worldClosing() {
            if (canceller.committed()) {
                return;
            }
            canceller.cancelForClose(BackupProcess.closing(server));
            if (savePaused) {
                resumeSavingNow();
            }
        }

        /** Runs a copy command; logs its output on failure when {@code logFailure}. */
        private boolean runCopyCommand(List<String> command, boolean logFailure) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            Process copyProcess = canceller.track(pb.start());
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
            // However long it takes: a large world on a slow disk is no failure, and a cancel, the
            // space watch and the world closing all stop the process.
            int exitCode = copyProcess.waitFor();
            if (exitCode == 0) {
                return true;
            }
            if (logFailure) {
                Log.error("World copy failed (exit code {})", exitCode);
                synchronized (copyOutput) {
                    if (copyOutput.length() > 0) {
                        Log.error("World copy output: {}", copyOutput.toString().trim());
                    }
                }
            }
            return false;
        }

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
            List<String> enginePrefix = !arguments.isEmpty() && arguments.get(0).startsWith("restore")
                ? restoreEngineCommand(cfg) : engineCommand(cfg);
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
            Log.info("Running engine: {}", String.join(" ", command));
            Process process = canceller.track(pb.start());
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null; ) {
                    output.add(line);
                    Log.info("[engine] {}", line);
                }
            }
            return process.waitFor();
        }

        /** The server's further world folders, other than the main one (empty for most loaders). */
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
         * only briefly; a plain copy is the fallback (other filesystems, or a temp folder on
         * another drive). Windows copies in Java, leaving out the session.lock a running game
         * holds locked (TreeCopy).
         */
        private boolean copyTree(Path sourceDir, Path dest) throws IOException, InterruptedException {
            // A world folder that is itself a link: its contents, not the link (as the engine reads it).
            sourceDir = sourceDir.toRealPath();
            Thread watch = watchSpace(sourceDir, dest);
            try {
                return copyTreeOf(sourceDir, dest) && !canceller.stopping();
            } finally {
                if (watch != null) {
                    watch.interrupt();
                }
                canceller.clearHalt();
            }
        }

        private boolean copyTreeOf(Path sourceDir, Path dest) throws IOException, InterruptedException {
            // What the backup will leave out is not copied either, and the links it goes through
            // are copied as what they lead to (the same rules, read by the engine).
            Path store = new File(DragonBackupConfig.getBackupStore()).toPath();
            java.util.function.Predicate<String> leaveOut = EmbeddedEngine.worldCopyFilter(DragonBackupConfig.getModDirectory(),
                sourceDir, DragonBackupConfig.getWorldPolicyFile(), store);
            java.util.function.Predicate<String> follows = EmbeddedEngine.worldCopyFollows(DragonBackupConfig.getModDirectory(),
                sourceDir, DragonBackupConfig.getWorldPolicyFile(), store);
            final EmbeddedEngine.CopySkips skips = copySkips;
            final Path root = sourceDir;
            java.util.function.Predicate<String> unchanged = skips == null ? null : rel -> skips.test(root, rel);
            boolean copied = copyTree(sourceDir, dest, leaveOut, follows, TreeCopy.seenFrom(sourceDir), unchanged);
            if (copied) {
                // sshfs (Linux, and FUSE-T's on macOS with cp -c): cp sets a file's time, then the
                // data still being written sets it again; the backup would record the copy's time.
                int reset = TreeCopy.keepTimes(sourceDir, dest, 32);
                if (reset > 0) {
                    Log.info("Set {} file times again after the world copy (the folder's filesystem changed them)", reset);
                }
            }
            return copied;
        }

        private boolean copyTree(Path sourceDir, Path dest, java.util.function.Predicate<String> leaveOut,
                                 java.util.function.Predicate<String> follows, Set<Path> seen,
                                 java.util.function.Predicate<String> unchanged) throws IOException, InterruptedException {
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                try {
                    return TreeCopy.copy(sourceDir, dest, canceller, leaveOut, follows, unchanged);
                } catch (IOException e) {
                    Log.error("World copy failed: {}", e.getMessage());
                    return false;
                }
            }
            Map<String, List<Path>> plan = leaveOut == null && unchanged == null ? null : TreeCopy.plan(sourceDir, leaveOut, unchanged);
            List<List<String>> attempts = new ArrayList<>();
            if (os.contains("mac")) {
                attempts.add(Arrays.asList("cp", "-c", "-a"));
            } else {
                attempts.add(Arrays.asList("cp", "-a", "--reflink=auto"));
            }
            attempts.add(Arrays.asList("cp", "-a"));
            for (int i = 0; i < attempts.size(); i++) {
                boolean last = i == attempts.size() - 1;
                if (runCopyPlan(attempts.get(i), sourceDir, dest, plan, last)) {
                    return copyThroughLinks(sourceDir, dest, leaveOut, follows, seen);
                }
                if (canceller.stopping()) {
                    return false;
                }
                if (!last) {
                    if (plan != null) {
                        for (List<Path> entries : plan.values()) {
                            entries.removeIf(p -> !Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS));  // gone since: cp fails on it
                        }
                    }
                    Log.info("Fast world copy unavailable here, using a plain copy");
                }
            }
            return false;
        }

        /**
         * cp copies links as links: puts what the links a backup goes through (">" rules) lead
         * to in their place, each folder copied as a world is (and the links in it likewise).
         */
        private boolean copyThroughLinks(Path sourceDir, Path dest, java.util.function.Predicate<String> leaveOut,
                                         java.util.function.Predicate<String> follows, Set<Path> seen)
                throws IOException, InterruptedException {
            if (follows == null) {
                return true;
            }
            for (String rel : TreeCopy.followedLinks(sourceDir, follows, leaveOut)) {
                Path link = sourceDir.resolve(rel);
                if (!TreeCopy.followable(link, seen)) {
                    continue;  // a loop, or leads nowhere: the link stays, as the backup keeps it
                }
                Path into = dest.resolve(rel);
                Files.deleteIfExists(into);
                if (Files.isDirectory(link)) {
                    Files.createDirectories(into);
                    final String prefix = rel + "/";
                    java.util.function.Predicate<String> inLeaveOut = leaveOut == null ? null : r -> leaveOut.test(prefix + r);
                    if (!copyTree(link.toRealPath(), into, inLeaveOut, r -> follows.test(prefix + r), seen, null)) {
                        return false;
                    }
                } else {
                    Files.copy(link, into, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
            return true;
        }

        /**
         * Copies with cp: the whole folder at once, or with a plan (TreeCopy.plan) each folder's
         * entries to copy whole, a few hundred to a command.
         */
        private boolean runCopyPlan(List<String> cp, Path sourceDir, Path dest, Map<String, List<Path>> plan, boolean logFailure)
                throws IOException, InterruptedException {
            if (plan == null) {
                List<String> command = new ArrayList<String>(cp);
                command.add(sourceDir.toAbsolutePath() + "/.");
                command.add(dest.toAbsolutePath().toString());
                return runCopyCommand(command, logFailure);
            }
            for (Map.Entry<String, List<Path>> folder : plan.entrySet()) {
                Path into = dest.resolve(folder.getKey());
                Files.createDirectories(into);
                List<Path> entries = folder.getValue();
                for (int from = 0; from < entries.size(); from += 256) {
                    List<String> command = new ArrayList<String>(cp);
                    for (Path entry : entries.subList(from, Math.min(entries.size(), from + 256))) {
                        command.add(entry.toAbsolutePath().toString());
                    }
                    command.add(into.toAbsolutePath().toString());
                    if (!runCopyCommand(command, logFailure)) {
                        return false;
                    }
                }
            }
            return true;
        }

        private boolean createTempWorldCopy() {
            return tempCopyDone(copyWorldToTemp());
        }

        /** Why the last temp copy failed (shown to operators), set when it fails. */
        String tempCopyFailure = "the world could not be copied";

        /** For a restore's pre-restore backup: how to restore anyway, in place of how to back up anyway. */
        String restoreForceHint;
        /** Why the space watch stopped the temp copy (null: it did not). */
        private volatile String spaceStop;
        /** The space this backup keeps free, once checkSpace has worked it out (0: not yet). */
        private long spaceReserve;

        /**
         * Backups keep 1 GB or a tenth of the world free (whichever is more) on the disks they
         * write to, as the engine does for its store, so that the game can still save.
         */
        static long reserveFor(long worldBytes) {
            return Math.max(1_000_000_000L, worldBytes / 10);
        }

        static String lowSpaceMessage(Path place, long free, long reserve) {
            return "Only " + formatBytes(free) + " is free on the disk holding " + place + ", and backups keep at least "
                + formatBytes(reserve) + " free there (1 GB, or a tenth of the world if more) so the game and other programs"
                + " can still save. Free some space there, or keep backups (backupStore) and temp copies (tempCopyBase) on a"
                + " drive with more room.";
        }

        /** A manual backup's reason for stopping short of the reserve, with how to back up anyway. */
        String withForceHint(String reason) {
            if (restoreForceHint != null && reason != null && reason.contains("backups keep at least")) {
                return reason + " " + restoreForceHint;
            }
            return scheduledBackup || reason == null || !reason.contains("backups keep at least") ? reason
                : reason + " " + (chunkRange != null ? "Adding force to /dragonbackup start chunks" : "/dragonbackup start force")
                    + " backs up anyway, if you accept that the disk may fill up.";
        }

        /** The size of the files under root (what a full copy of it takes), 0 if unreadable. */
        static long treeSize(Path root) {
            final long[] total = {0L};
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        total[0] += attrs.size();
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException e) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
                // what was counted stands
            }
            return total[0];
        }

        /**
         * While a temp copy of source is made into dest (unless forced): stops it once less
         * than the reserve is left on dest's disk. A clone (APFS, btrfs) takes next to no
         * space, so only a real copy is stopped, part way.
         */
        private Thread watchSpace(Path source, Path dest) {
            spaceStop = null;
            if (request != null && request.force) {
                return null;
            }
            final long reserve = spaceReserve > 0L ? spaceReserve : reserveFor(treeSize(source));
            final File place = existingPathForUsage(dest).toFile();
            Thread watch = new Thread(() -> {
                try {
                    while (true) {
                        long free = place.getUsableSpace();
                        if (free > 0L && free < reserve) {
                            spaceStop = "The temp copy was stopped: " + lowSpaceMessage(place.toPath(), free, reserve);
                            canceller.halt();
                            return;
                        }
                        Thread.sleep(100L);
                    }
                } catch (InterruptedException ignored) {
                    // the copy is over
                }
            }, "DragonBackup-SpaceWatch");
            watch.setDaemon(true);
            watch.start();
            return watch;
        }

        /**
         * Before a backup (unless forced): the reserve free where the temp copy and the store
         * go. If not, says so in red and returns false (a scheduled backup is skipped, and
         * counts as failed). A scheduled backup also warns when a full copy of the world would
         * leave less than the reserve (a clone takes next to no space, so it may still fit).
         */
        private boolean checkSpace() {
            if (request != null && request.force) {
                return true;
            }
            Path world = resolveWorldRoot();
            long worldBytes = 0L;
            if (chunkRange == null && world != null) {
                worldBytes = treeSize(world);
                for (Path more : additionalWorldRoots(world)) {
                    worldBytes += treeSize(more);
                }
            }
            long reserve = reserveFor(worldBytes);
            spaceReserve = reserve;
            long lowest = Long.MAX_VALUE;
            Path lowestPlace = null;
            for (String place : new String[] {DragonBackupConfig.getTempCopyBase(), DragonBackupConfig.getBackupStore()}) {
                Path path = existingPathForUsage(new File(place).toPath());
                long free = path.toFile().getUsableSpace();  // 0: unknown
                if (free > 0L && free < lowest) {
                    lowest = free;
                    lowestPlace = path;
                }
            }
            if (lowestPlace == null) {
                return true;
            }
            if (lowest < reserve) {
                String message = (scheduledBackup ? "Scheduled backup skipped: " : "Backup not started: ")
                    + withForceHint(lowSpaceMessage(lowestPlace, lowest, reserve));
                Log.error(message);
                notifyOps("§c" + message);
                recordScheduledBackupFailureIfNeeded();
                return false;
            }
            if (scheduledBackup && lowest < reserve + worldBytes) {
                final String warning = "Low disk space: " + formatBytes(lowest) + " free on the disk holding " + lowestPlace
                    + "; backups stop before less than " + formatBytes(reserve) + " is left there, and delete a temp copy cut"
                    + " short at once (it is a copy of the world as it is) so the game has room to save.";
                Log.warn(warning);
                warn(warning, DragonBackupWorldSettings.shouldNotifyOpsOnly(server), false);
            }
            return true;
        }

        /**
         * After a temp copy: a failed one is deleted at once (a copy cut short by a full disk
         * would otherwise keep the space the game needs to save), and its reason says so when
         * the disk holding it is (nearly) full.
         */
        boolean tempCopyDone(boolean ok) {
            if (ok) {
                return true;
            }
            Path base = new File(DragonBackupConfig.getTempCopyBase()).toPath();
            long free;
            try {
                free = existingPathForUsage(base).toFile().getUsableSpace();
            } catch (Exception e) {
                free = -1L;  // unknown: not called full
            }
            tempCopyFailure = spaceStop != null ? withForceHint(spaceStop + " The partial copy was deleted.")
                : free >= 0L && free < LOW_SPACE
                ? "the world could not be copied: the disk holding " + base + " is full (" + formatBytes(free)
                    + " free); the partial copy was deleted. Free some space there, or set tempCopyBase to a drive with more room"
                : "the world could not be copied";
            deleteTempCopy();
            return false;
        }

        private boolean copyWorldToTemp() {
            try {
                String timestamp = String.valueOf(Instant.now().getEpochSecond());
                Path worldRoot = resolveWorldRoot();
                liveWorldRoot = worldRoot;
                backupWorldName = resolveWorldName(worldRoot);

                waitForSaveFlushToSettle();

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
                copyStartedAtMs = System.currentTimeMillis();
                awaitLevelDat(worldRoot);
                // Files unchanged since the store's last backup stay out of the copy; the backup
                // takes them from that snapshot (the engine's CopyIndex). Not when it reads
                // every file anyway.
                carriedPath = null;
                File carriedFile = new File(tempSessionDir, "carried.json");
                copySkips = DragonBackupConfig.load().readAllFiles || request != null && request.engineArguments().contains("--read-all")
                        ? null : EmbeddedEngine.copySkips(DragonBackupConfig.getModDirectory(),
                            new File(DragonBackupConfig.getBackupStore(), backupWorldName).toPath(), carriedFile.toPath(),
                            !extraWorldRoots.isEmpty(), DragonBackupConfig.getWorldPolicyFile());
                try {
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
                    if (copySkips != null) {
                        copySkips.close();
                        if (copySkips.count() > 0) {
                            carriedPath = carriedFile.getAbsolutePath();
                            Log.info("Left {} file(s) ({}) unchanged since the last backup out of the world copy", copySkips.count(),
                                formatBytes(copySkips.bytes()));
                        }
                    }
                } finally {
                    copySkips = null;
                }
                Log.info("World copy took {} ms", (System.nanoTime() - copyStart) / 1_000_000);

                Log.info("Temp world copy created at: {}", tempCopyPath);
                return true;

            } catch (Exception e) {
                Log.error("Failed to create temp world copy", e);
                return false;
            }
        }

        private Process spawnBackupProcess(String snapshotName) {
            return spawnBackupProcess(snapshotName, false, DragonBackupConfig.load().backupGameFolder, null);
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
                // Below the game: nice 5 where there is one, a below-normal thread priority on Windows.
                command.addAll(EmbeddedEngine.lowered(enginePrefix, 5, "below-normal"));
                command.add("mod-backup-game-folder");
                command.add("--game-folder-path");
                command.add(gameRoot.toAbsolutePath().toString());
                command.add("--store-path");
                command.add(environmentStoreDir.toAbsolutePath().toString());
                command.add("--game-folder-name");
                command.add(environmentName);
                command.add("--game-folder-policy-file");
                command.add(DragonBackupConfig.getEnvironmentPolicyFile().toAbsolutePath().toString());
                // The server's own world folders (whatever level-name says), and DragonBackup's
                // store and temporary copies wherever they are configured.
                for (Path excluded : environmentExcludePaths(worldRoot)) {
                    command.add("--exclude-path");
                    command.add(excluded.toString());
                }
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
                if (cfg.readAllFiles) {
                    command.add("--read-all");
                }
                if (cfg.keepCutOffBackups) {
                    command.add("--keep-cut-off");
                }
                command.add("--diff-threshold");
                command.add(String.valueOf(DragonBackupConfig.load().diffThreshold));
                command.add("--notify-failure-path");
                command.add(notifyPath);
                if (tracker != null) {
                    command.add("--progress-file");
                    command.add(tracker.file().toAbsolutePath().toString());
                }
                if (DragonBackupConfig.isVerbose()) {
                    command.add("--verbose");
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);

                Log.info("Spawning game folder backup process: {}", String.join(" ", command));
                return canceller.track(pb.start());
            } catch (Exception e) {
                Log.error("Failed to spawn game folder backup process", e);
                return null;
            }
        }

        /** Directories game folder backups leave out, and restores in place, whatever the rules: world folders, the backup store, temporary copies, restores' own files. */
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
            paths.add(restoreFolder(resolveGameRoot()));
            return new ArrayList<Path>(paths);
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
                // Below the game: nice 5 where there is one, a below-normal thread priority on Windows.
                command.addAll(EmbeddedEngine.lowered(enginePrefix, 5, "below-normal"));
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
                if (copyStartedAtMs > 0) {
                    command.add("--copied-at");
                    command.add(Long.toString(copyStartedAtMs));
                }
                if (carriedPath != null && chunkRange == null) {
                    command.add("--carried");
                    command.add(carriedPath);
                }
                if (cfg.readAllFiles) {
                    command.add("--read-all");
                }
                if (cfg.keepCutOffBackups) {
                    command.add("--keep-cut-off");
                }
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
                    command.add("--game-folder-path");
                    command.add(gameRoot.toAbsolutePath().toString());
                    command.add("--game-folder-name");
                    command.add(environmentName);
                    command.add("--game-folder-policy-file");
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
                if (progressPath == null && tracker != null) {
                    progressPath = tracker.file().toAbsolutePath().toString();
                }
                if (progressPath != null && !progressPath.isEmpty()) {
                    command.add("--progress-file");
                    command.add(progressPath);
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);

                Log.info("Spawning backup process: {}", String.join(" ", command));
                return canceller.track(pb.start());

            } catch (Exception e) {
                Log.error("the backup engine could not start", e);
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
                    return sanitizeName(fileName.toString(), "gamefolder");
                }
            } catch (Exception ignored) {
            }
            return "gamefolder";
        }

        private String sanitizeName(String raw, String fallback) {
            if (raw == null || raw.trim().isEmpty()) {
                return fallback;
            }
            String safe = raw.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            return safe.isEmpty() ? fallback : safe;
        }

        /** The command prefix that runs the embedded engine's CLI for a backup (config backupThreads, engineMemoryMB). */
        private List<String> engineCommand(DragonBackupConfig cfg) throws IOException {
            return EmbeddedEngine.command(DragonBackupConfig.getModDirectory(), cfg.backupThreads, cfg.engineMemoryMB);
        }

        /** engineCommand for a restore, which by default uses more threads (EmbeddedEngine.restoreThreads). */
        private List<String> restoreEngineCommand(DragonBackupConfig cfg) throws IOException {
            return EmbeddedEngine.restoreCommand(DragonBackupConfig.getModDirectory(), cfg.restoreThreads, cfg.engineMemoryMB);
        }

        /** The engine reported running out of memory (see outOfMemoryMessage). */
        private volatile boolean ranOutOfMemory;

        private int waitForBackupProcess(Process process) {
            try {
                // Stream output to log — required to avoid blocking the process
                List<String> engineWarnings = Collections.synchronizedList(new ArrayList<String>());
                Thread reader = new Thread(() -> {
                    try (Scanner scanner = new Scanner(process.getInputStream())) {
                        while (scanner.hasNextLine()) {
                            String line = scanner.nextLine();
                            if (line.startsWith(ENVIRONMENT_WARNING)) {
                                engineWarnings.add("Game folder: " + line.substring(ENVIRONMENT_WARNING.length()));
                            } else if (line.startsWith(WORLD_WARNING)) {
                                engineWarnings.add("World: " + line.substring(WORLD_WARNING.length()));
                            }
                            if (line.contains("OutOfMemoryError")) {
                                ranOutOfMemory = true;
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
                notifyEngineWarnings(engineWarnings);
                return exitCode;

            } catch (InterruptedException e) {
                Log.error("Backup process interrupted", e);
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                return -1;
            }
        }

        /**
         * Shows operators what the engine found: in the game folder, an old world or a large
         * archive left in the server folder is backed up too, unless an ignore rule leaves it
         * out (each reported once, when it first appears); in either, a new symbolic link whose
         * target is not in the backup, or a path that could not be read.
         */
        private void notifyEngineWarnings(List<String> warnings) {
            List<String> copy;
            synchronized (warnings) {
                copy = new ArrayList<String>(warnings);
            }
            if (copy.isEmpty()) {
                return;
            }
            for (String warning : copy) {
                warn(warning, true, true);
            }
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
                    // Backup error: why, as the engine recorded it (a full disk, say)
                    String reason = ranOutOfMemory ? null : readBackupFailureReason(this);
                    notifyFailure(ranOutOfMemory ? outOfMemoryMessage(DragonBackupConfig.load().engineMemoryMB)
                        : reason != null ? reason : "the backup engine stopped with exit code " + exitCode + " (the game's log may say why)");
            }
        }

        private void notifySuccess(long durationSeconds) {
            JsonObject notify = readNotificationFile();
            String message = buildSuccessMessage(notify, durationSeconds);

            if (!isQuiet()) {
                runServerTaskSafely(() -> {
                    broadcastMultilineMessage("§a[DragonBackup] ✓ ", message, DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
                }, "broadcast backup success");
            }

            Log.info("Backup succeeded in {} seconds: {}", durationSeconds, message.replace('\n', ' '));
            // Mirrors (mirrorFolders) and the check of the stores, in the background: a mirror that cannot be updated
            // is a problem, shown even when quiet.
            MirrorSyncs.start(notifyPath(notify, "store_path"), notifyPath(notify, "environment_store_path"),
                problem -> warn(problem, DragonBackupWorldSettings.shouldNotifyOpsOnly(server), false),
                (world, environment, versions, repaired, left) -> storeDamaged(false, world, environment, versions, repaired, left));
        }

        /**
         * The check after this backup found damage in the store (a background thread): an error
         * for operators, and a new backup starts at once, as the world still has most of what is
         * damaged right after a backup. Not if one started for the same less than an hour ago
         * (a disk that fails faster than backups repair it), nor while the world closes or
         * something else runs: the next backup repairs it then. None is needed for what a mirror
         * has repaired already.
         */
        private void storeDamaged(boolean environmentOnly, boolean world, boolean environment, long versions, long repaired, long left) {
            String whose = world && environment ? "this world and the game folder" : environment ? "the game folder" : "this world";
            if (versions == 0L) {
                notifyOps("§a" + repaired + " damaged version(s) in the stored backups of " + whose + " repaired from a mirror"
                    + (left > 0L ? "; " + left + " left." : "."));
                return;
            }
            String check = " The disk may be failing, so check it.";
            String found = "Damage found in the stored backups of " + whose + ": " + versions
                + " stored chunk or file version(s) no longer match what was saved. "
                + (left == 0L ? "All were repaired from a mirror." : repaired > 0L ? repaired + " were repaired from a mirror. " : "");
            if (left == 0L) {
                notifyOps("§c" + found + check);
                return;
            }
            String later = "§c" + found + "The next backup repairs what it can." + check;
            long until = System.currentTimeMillis() + 60_000L;
            while (isOperationRunning() && stopping.get() != server && System.currentTimeMillis() < until) {
                try {
                    Thread.sleep(200L);  // this backup itself is still tidying up
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (stopping.get() == server) {
                notifyOps(later);
                return;
            }
            try {
                server.execute(() -> {
                    long now = System.currentTimeMillis();
                    if (isOperationRunning() || stopping.get() == server || now - lastRepairStartedMs < REPAIR_AGAIN_AFTER_MS) {
                        notifyOps(later);
                        return;
                    }
                    lastRepairStartedMs = now;
                    notifyOps("§c" + found + "A new backup starts now and repairs what it can." + check);
                    if (environmentOnly) {
                        startEnvironmentBackup(server, REPAIR_BACKUP_NAME, BackupRequest.repair());
                    } else {
                        startBackup(server, REPAIR_BACKUP_NAME, BackupRequest.repair());
                    }
                });
            } catch (RuntimeException e) {
                notifyOps(later);  // the server closed meanwhile
            }
        }

        /**
         * A scheduled backup while the config's quietScheduledBackups is on: it tells no one
         * that it starts or finishes. Problems (failures, warnings) are shown as always.
         */
        private boolean isQuiet() {
            return scheduledBackup && DragonBackupConfig.load().quietScheduledBackups;
        }

        private void recordSuccessfulBackup() {
            long completedAt = System.currentTimeMillis();
            long worldTick = server.worldTime();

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

            String message = "Backup failed its check";
            if (reason != null) {
                message += ": " + reason;
            }
            notifyOps(message);

            if (copyPath != null) {
                final String path = copyPath;
                Log.error("Backup copy preserved for troubleshooting at: {}", path);
                notifyOps("The copy it was made from is kept at " + path + ".");
            }

            recordScheduledBackupFailureIfNeeded();
        }

        private void notifyFailure(String reason) {
            if (canceller.closing()) {
                return;  // told as cancelled (run)
            }
            reason = withForceHint(reason);
            notifyOps("Backup failed: " + reason);
            Log.error("Backup failed: {}", reason);
            recordScheduledBackupFailureIfNeeded();
        }

        private void recordScheduledBackupFailureIfNeeded() {
            if (!scheduledBackup || canceller.cancelled()) {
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
            if (canceller.cancelled()) {
                Log.info("Not shown, as the operation was cancelled: {}", message);
                return;
            }
            String chatMessage = formatNotificationMessage(message);
            boolean error = chatMessage.startsWith("§c") && !message.equals(SCHEDULED_BACKUP_FAILURE_WARNING);
            tell(chatMessage, DragonBackupWorldSettings.shouldNotifyOpsOnly(server),
                error ? RecentProblems.add(server, problemKind, problemRun, true, false, message.replaceAll("§.", "")) : 0L);
        }

        /** A warning for operators, in chat and in the list of recent problems; once: the engine does not repeat it. */
        void warn(String warning, boolean opsOnly, boolean once) {
            tell("§e[DragonBackup] " + warning, opsOnly, RecentProblems.add(server, problemKind, problemRun, false, once, warning));
        }

        /** Sends a chat message to who should see it; problem: its number in the list of recent problems, or 0. */
        private void tell(String chatMessage, boolean opsOnly, long problem) {
            runServerTaskSafely(() -> {
                List<io.github.dcc5480.dragonbackup.platform.CommandSender> told = DragonBackupPermissions.broadcast(server, chatMessage, opsOnly);
                if (problem != 0L) {
                    RecentProblems.seen(server, problem, told);
                }
            }, "broadcast backup warning");
        }

        /** The operation ended, not cancelled: earlier ones' problems no longer matter. */
        void problemsOver() {
            RecentProblems.finished(server, problemKind, problemRun);
        }

        private void announceTempCopyQueueSummary(TempCopyQueueSummary summary) {
            if (summary == null || !summary.hasChanges() || isQuiet()) {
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
            if (isQuiet()) {
                return;
            }
            boolean first = chunkRange == null && isFirstBackup();
            runServerTaskSafely(() -> {
                broadcastMessage(first
                    ? "§a[DragonBackup] Starting the first backup... it stores everything, so it takes longer than later ones."
                    : "§a[DragonBackup] Starting backup...", DragonBackupWorldSettings.shouldNotifyOpsOnly(server));
            }, "broadcast backup start");
        }

        /** True when the world or its game folder has no store yet. */
        private boolean isFirstBackup() {
            try {
                return !Files.isRegularFile(snapshotStore(this, false).resolve("store.db"))
                    || DragonBackupConfig.load().backupGameFolder && !Files.isRegularFile(snapshotStore(this, true).resolve("store.db"));
            } catch (IOException | RuntimeException e) {
                return false;
            }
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

        /**
         * The game replaces level.dat by moving it to level.dat_old and the new one in: a copy
         * made in between would hold only the older one. Waits (at most 10 s) for it to be back.
         */
        private void awaitLevelDat(Path worldRoot) {
            long deadline = System.currentTimeMillis() + 10_000L;
            while (!Files.exists(worldRoot.resolve("level.dat")) && Files.exists(worldRoot.resolve("level.dat_old"))
                && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private boolean isWorldRoot(Path candidate) {
            if (candidate == null || !Files.isDirectory(candidate)) {
                return false;
            }
            // level.dat is briefly absent while the game replaces it (level.dat_old stays), and
            // 26.x keeps the region folders under dimensions/.
            if (Files.exists(candidate.resolve("level.dat")) || Files.exists(candidate.resolve("level.dat_old"))) {
                return true;
            }
            return Files.isDirectory(candidate.resolve("region"))
                || Files.isDirectory(candidate.resolve("dimensions"))
                || Files.isDirectory(candidate.resolve("DIM-1"))
                || Files.isDirectory(candidate.resolve("DIM1"));
        }

        private Path resolveGameRoot() {
            return server.gameRoot().toAbsolutePath().normalize();
        }

        /**
         * Where a world restore is prepared (and what it replaces is kept): under the temp-copy
         * base when that is on the world's drive, as by default. Otherwise beside the world
         * ({@value #WORLD_SIDE_SESSIONS} in the folder holding it) when its drive has room for
         * {@code bytes} and the reserve, so the swap renames the worlds instead of copying
         * them across drives while the world is closed; else the temp-copy base after all.
         */
        private Path worldRestoreSessionBase(Path liveWorldRoot, long bytes) {
            Path base = resolveRestoreSessionBase();
            try {
                Path world = liveWorldRoot.toRealPath();
                Path parent = world.getParent();
                if (parent == null || Files.getFileStore(existingPathForUsage(base)).equals(Files.getFileStore(world))) {
                    return base;
                }
                long free = parent.toFile().getUsableSpace();
                if (free > 0L && free - bytes >= reserveFor(bytes)) {
                    Path beside = parent.resolve(WORLD_SIDE_SESSIONS);
                    Files.createDirectories(beside);
                    return beside;
                }
                Log.info("Preparing the restore on the temp-copy drive: the world's drive has too little room ({} free)", formatBytes(free));
            } catch (IOException e) {
                Log.warn("Could not compare the drives of {} and {}: {}", liveWorldRoot, base, e.getMessage());
            }
            return base;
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

        /** The save's writes the storage threads still do (UnforcedSave), set on the server thread. */
        private volatile CompletableFuture<?> saveWrites = CompletableFuture.completedFuture(null);
        private volatile int deferredSaveWaits;

        /**
         * Flushes the world and pauses saving on the server thread, and waits for that, then
         * for the writes it left to the storage threads (without the disk flush). A
         * full save of a large world can take minutes; if it never finishes, the save-on a
         * caller queues on failure still runs after it, so saving is never left paused.
         */
        void pauseSavingAndWait(String purpose) throws Exception {
            saveWrites = CompletableFuture.completedFuture(null);
            deferredSaveWaits = 0;
            CompletableFuture<Void> saveOff = new CompletableFuture<Void>();
            SAVING_PAUSED.add(this);  // before the check: a server stopping from here on finds it there
            if (stopping.get() == server) {
                SAVING_PAUSED.remove(this);
                canceller.cancelForClose(BackupProcess.closing(server));
                throw new IOException("the world is closing");
            }
            server.execute(() -> {
                try {
                    if (stopping.get() == server) {
                        throw new IOException("the world is closing");
                    }
                    savePaused = true;  // before the save: one that fails half way is resumed too
                    pauseWorldSaving();
                    Log.info("World saving paused (save-off) for {}", purpose);
                    saveOff.complete(null);
                } catch (Throwable e) {
                    Log.error("Error during save-off for " + purpose, e);
                    saveOff.completeExceptionally(e);
                }
            });
            try {
                awaitUnlessClosing(saveOff);
                long writeStart = System.nanoTime();
                awaitUnlessClosing(saveWrites);
                if (deferredSaveWaits > 0) {
                    Log.info("Waited {} ms off the server thread for the save's writes ({} storage waits, without the disk flush)",
                        (System.nanoTime() - writeStart) / 1000000L, deferredSaveWaits);
                }
            } catch (java.util.concurrent.TimeoutException e) {
                throw new IOException("the world save did not finish within " + SAVE_OFF_TIMEOUT_MINUTES + " minutes");
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                throw new IOException("the world could not be saved: " + cause, cause);
            }
        }

        /** Waits for the server thread or its storage threads, but not once the world closes: queued tasks never run then. */
        private void awaitUnlessClosing(java.util.concurrent.Future<?> done) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(SAVE_OFF_TIMEOUT_MINUTES);
            while (true) {
                try {
                    done.get(250L, TimeUnit.MILLISECONDS);
                    return;
                } catch (java.util.concurrent.TimeoutException e) {
                    if (stopping.get() == server) {
                        throw new IOException("the world is closing");
                    }
                    if (System.nanoTime() - deadline >= 0L) {
                        throw e;
                    }
                }
            }
        }

        private void pauseWorldSaving() throws Exception {
            long start = System.nanoTime();
            UnforcedSave.begin();
            try {
                server.flushAndPauseSaving();
            } finally {
                deferredSaveWaits = UnforcedSave.deferred();
                saveWrites = UnforcedSave.end();
            }
            Log.info("World save took {} ms on the server thread", (System.nanoTime() - start) / 1000000L);
        }


        public boolean isRunning() {
            return running;
        }

        public boolean isCompleted() {
            return completed;
        }
    }
}
