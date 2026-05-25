package com.example.mcbackup;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.world.WorldServer;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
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

    private static volatile BackupTask currentTask = null;
    private static volatile RestoreTask currentRestoreTask = null;
    private static final String RESTORE_STATE_FILE = "mcbackup_restore_state.json";
    private static volatile long lastSuccessfulBackupCompletedAtMs = -1L;
    private static volatile long lastSuccessfulBackupWorldTick = -1L;
    private static final double SPACE_WARNING_FRACTION = 0.25;
    private static final long SPACE_WARNING_HEADROOM = 5L * 1024L * 1024L * 1024L;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            BackupTask task = currentTask;
            if (task != null) {
                task.abortForShutdown();
            }
        }, "McBackup-Forge-Shutdown"));
    }

    public static synchronized void startBackup(MinecraftServer server) {
        if (currentRestoreTask != null && currentRestoreTask.isRunning()) return;
        if (currentTask != null && currentTask.isAlive()) return;
        currentTask = new BackupTask(server);
        currentTask.disableSaving();
        currentTask.start();
    }

    public static synchronized boolean startRestore(MinecraftServer server, int snapshotVersion, Integer environmentSnapshotVersion) {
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
        return currentTask != null && currentTask.isAlive();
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

    public static void onServerStopped(MinecraftServer server) {
        try {
            applyDeferredRestoreSwap(server);
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to apply deferred restore swap", e);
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
        if (task == null || !task.isAlive()) {
            return -1L;
        }

        long startedAt = task.getStartTimeMillis();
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

    public static String getEnvironmentIssue() {
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        if (!cfg.autoSetupVenv) {
            return null;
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
        task.resolvePythonExecutable(cfg);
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

        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        BackupTask task = new BackupTask(server);
        File worldDir = task.getWorldDirectory();
        if (worldDir == null || !worldDir.isDirectory()) {
            throw new IOException("Failed to resolve live world root");
        }

        String worldName = task.resolveWorldName(worldDir);
        File storeDir = new File(cfg.getBackupStoreDir(), worldName);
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
        command.add(cfg.getTempCopyBaseDir().getAbsolutePath());

        return runMaintenanceCommand(command, task.resolvePythonPath(cfg), 5L, "prune orphaned artifacts");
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
                entries.add(new SnapshotListEntry(version, createdAt));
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

        private SnapshotListEntry(int version, String createdAt) {
            this.version = version;
            this.createdAt = createdAt;
        }
    }

    private static void finalizeDeferredRestoreCleanup(MinecraftServer server) throws IOException {
        JsonObject state = readRestoreState(server);
        if (state == null) {
            return;
        }

        String status = jsonString(state, "status");
        if (!"swapped".equals(status)) {
            return;
        }

        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");
        Path restoreSessionRoot = pathFromJson(state, "restore_session_root");

        if (liveWorldRoot == null || !Files.exists(liveWorldRoot)) {
            McBackupMod.LOGGER.warn("Deferred restore cleanup skipped because live world path is missing: {}", liveWorldRoot);
            return;
        }

        if (rollbackWorldRoot != null && Files.exists(rollbackWorldRoot)) {
            deleteRecursively(rollbackWorldRoot);
        }
        if (restoreSessionRoot != null && Files.exists(restoreSessionRoot)) {
            deleteRecursively(restoreSessionRoot);
        }

        deleteRestoreState(server);
        McBackupMod.LOGGER.info("Deferred restore cleanup completed for {}", liveWorldRoot);
    }

    private static void applyDeferredRestoreSwap(MinecraftServer server) throws IOException {
        JsonObject state = readRestoreState(server);
        if (state == null) {
            return;
        }

        String status = jsonString(state, "status");
        if (!"prepared".equals(status)) {
            return;
        }

        Path liveWorldRoot = pathFromJson(state, "live_world_path");
        Path restoredWorldRoot = pathFromJson(state, "restored_world_path");
        Path rollbackWorldRoot = pathFromJson(state, "rollback_world_path");
        if (liveWorldRoot == null || restoredWorldRoot == null || rollbackWorldRoot == null) {
            throw new IOException("Deferred restore state is missing required paths");
        }

        if (!Files.exists(restoredWorldRoot)) {
            throw new IOException("Prepared restored world is missing: " + restoredWorldRoot);
        }
        if (!Files.exists(liveWorldRoot)) {
            throw new IOException("Live world path is missing before deferred swap: " + liveWorldRoot);
        }

        if (Files.exists(rollbackWorldRoot)) {
            deleteRecursively(rollbackWorldRoot);
        }

        Files.move(liveWorldRoot, rollbackWorldRoot, StandardCopyOption.REPLACE_EXISTING);
        Files.move(restoredWorldRoot, liveWorldRoot, StandardCopyOption.REPLACE_EXISTING);
        state.addProperty("status", "swapped");
        state.addProperty("swapped_at", Instant.now().toString());
        writeRestoreState(server, state);
        McBackupMod.LOGGER.info("Deferred restore swap completed: {} -> {}", rollbackWorldRoot, liveWorldRoot);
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

    private static Path getRestoreStatePath(MinecraftServer server) {
        BackupTask helper = new BackupTask(server);
        return helper.getGameRootDirectory().toPath().resolve(RESTORE_STATE_FILE);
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

    // ─── Background task ──────────────────────────────────────────

    static class RestoreTask extends Thread {
        private final MinecraftServer server;
        private final int snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final BackupTask helper;
        private volatile boolean running = false;
        private final long startTime;
        private Path restoreSessionRoot;
        private Path restoredWorldRoot;

        RestoreTask(MinecraftServer server, int snapshotVersion, Integer environmentSnapshotVersion) {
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
                helper.disableSaving();

                if (!helper.createTempCopy(ForgeBackupConfig.load())) {
                    helper.enableSaving();
                    helper.notifyOps("\u00a7cRestore aborted: failed to create pre-restore world copy.");
                    return;
                }

                ForgeBackupConfig cfg = ForgeBackupConfig.load();
                Process preRestoreBackup = helper.spawnPython(cfg, buildPreRestoreBackupName());
                if (preRestoreBackup == null) {
                    helper.enableSaving();
                    helper.notifyOps("\u00a7cRestore aborted: failed to start pre-restore backup.");
                    return;
                }

                helper.activeBackupProcess = preRestoreBackup;
                int backupExit = helper.wait(preRestoreBackup, cfg);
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
                helper.notifyOps("\u00a7aPre-restore backup complete. Restoring snapshot #" + snapshotVersion + " now...");

                File liveWorldDir = helper.liveWorldDir != null ? helper.liveWorldDir : helper.getWorldDirectory();
                if (liveWorldDir == null || !liveWorldDir.isDirectory()) {
                    helper.enableSaving();
                    helper.notifyOps("\u00a7cRestore aborted: could not resolve live world root.");
                    return;
                }

                restoreSessionRoot = liveWorldDir.toPath().getParent().resolve("mcbackup_restore_" + startTime);
                restoredWorldRoot = restoreSessionRoot.resolve(liveWorldDir.getName());
                Files.createDirectories(restoreSessionRoot);

                if (!runRestoreProcess(cfg, liveWorldDir.toPath(), restoredWorldRoot)) {
                    helper.enableSaving();
                    cleanupRestoreArtifacts();
                    return;
                }

                Path rollbackWorldRoot = liveWorldDir.toPath().getParent().resolve(liveWorldDir.getName() + "__mcbackup_old_" + startTime);
                recordPreparedRestoreState(liveWorldDir.toPath(), restoredWorldRoot, rollbackWorldRoot);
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

        private String buildPreRestoreBackupName() {
            return "Pre-restore backup before snapshot #" + snapshotVersion;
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

        private boolean runRestoreProcess(ForgeBackupConfig cfg, Path liveWorldRoot, Path outputPath) {
            try {
                String pythonExecutable = helper.resolvePythonExecutable(cfg);
                if (pythonExecutable == null || pythonExecutable.isEmpty()) {
                    helper.notifyOps("\u00a7cRestore failed: no usable Python executable found.");
                    return false;
                }

                String worldName = helper.resolveWorldName(liveWorldRoot.toFile());
                Path storeDir = new File(cfg.getBackupStoreDir(), worldName).toPath();

                List<String> command = new ArrayList<String>();
                command.add(pythonExecutable);
                command.add("-m");
                command.add("mcbackup");
                command.add("--store");
                command.add(storeDir.toAbsolutePath().toString());
                command.add("restore");
                command.add(String.valueOf(snapshotVersion));
                command.add(outputPath.toAbsolutePath().toString());
                if (cfg.verbose) {
                    command.add("--verbose");
                }

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);
                String pythonPath = helper.resolvePythonPath(cfg);
                if (pythonPath != null && !pythonPath.isEmpty()) {
                    pb.environment().put("PYTHONPATH", pythonPath);
                }

                McBackupMod.LOGGER.info("Spawning restore process: {}", String.join(" ", command));
                Process process = pb.start();
                int exitCode = helper.wait(process, cfg);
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

        private void cleanupRestoreArtifacts() {
            if (restoreSessionRoot == null) {
                return;
            }
            try {
                if (Files.exists(restoreSessionRoot)) {
                    deleteRecursively(restoreSessionRoot);
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.warn("Failed to clean up restore temp directory {}: {}", restoreSessionRoot, e.getMessage());
            }
        }

        private void notifyRestorePrepared() {
            helper.notifyOps("\u00a7aRestore of world snapshot #" + snapshotVersion + " is ready.");
            if (environmentSnapshotVersion != null) {
                helper.notifyOps("\u00a7eEnvironment snapshot #" + environmentSnapshotVersion + " is not restored yet.");
            }
            helper.notifyOps("\u00a7eA pre-restore backup has completed and the restored world has been prepared.");
            helper.notifyOps("\u00a7eThe server will now close automatically so McBackup can swap the restored world into place safely.");
            helper.notifyOps("\u00a7eOn the next successful world/server start, McBackup will delete the preserved old world copy.");
        }

        private void recordPreparedRestoreState(Path liveWorldRoot, Path restoredRoot, Path rollbackWorldRoot) throws IOException {
            JsonObject state = new JsonObject();
            state.addProperty("status", "prepared");
            state.addProperty("snapshot_version", snapshotVersion);
            if (environmentSnapshotVersion != null) {
                state.addProperty("environment_snapshot_version", environmentSnapshotVersion);
            }
            state.addProperty("prepared_at", Instant.now().toString());
            state.addProperty("live_world_path", liveWorldRoot.toAbsolutePath().toString());
            state.addProperty("restored_world_path", restoredRoot.toAbsolutePath().toString());
            state.addProperty("rollback_world_path", rollbackWorldRoot.toAbsolutePath().toString());
            if (restoreSessionRoot != null) {
                state.addProperty("restore_session_root", restoreSessionRoot.toAbsolutePath().toString());
            }
            writeRestoreState(server, state);
        }

        private void requestServerShutdown() {
            if (invokeShutdownMethod(server, "initiateShutdown", "stopServer", "shutdown", "stop")) {
                McBackupMod.LOGGER.info("Requested server shutdown for deferred restore swap");
                return;
            }

            helper.enableSaving();
            helper.notifyOps("\u00a7cRestore failed: could not request automatic shutdown.");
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
        private volatile boolean savePaused = false;
        private volatile Process activeBackupProcess;
        private String tempCopyPath;
        private String backupWorldName = "default";
        private File liveWorldDir;

        BackupTask(MinecraftServer server) {
            super("McBackup-BackupThread");
            this.server  = server;
            this.startTime = System.currentTimeMillis();
            this.setDaemon(false);
        }

        @Override
        public void run() {
            ForgeBackupConfig cfg = ForgeBackupConfig.load();

            try {
                // ── Step 2: Create temp world copy while saves are paused
                if (!createTempCopy(cfg)) {
                    enableSaving();
                    notifyOps("\u00a7cBackup aborted: could not create temp world copy.");
                    return;
                }

                // ── Step 3: Re-enable level saving — world is live again
                enableSaving();

                // ── Step 4: Spawn Python backup process against the temp copy
                Process proc = spawnPython(cfg, null);
                if (proc == null) {
                    notifyOps("\u00a7cBackup failed: could not launch Python process.");
                    return;
                }
                activeBackupProcess = proc;

                // ── Step 5: Wait up to 30 minutes, handle exit code
                int exit = wait(proc, cfg);
                handleResult(exit, cfg);

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Backup thread crashed", e);
                enableSaving();
                notifyOps("\u00a7cBackup error: " + e.getMessage());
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
            // 1.7.10 MCP exposes saveAllChunks publicly on WorldServer; server.saveAllWorlds is protected.
            for (WorldServer world : server.worldServers) {
                if (world != null) {
                    try {
                        world.saveAllChunks(true, null);
                    } catch (Exception e) {
                        McBackupMod.LOGGER.warn("Failed to flush world before save-off: {}", e.getMessage());
                    }
                }
            }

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

                File worldDir = getWorldDirectory();
                liveWorldDir = worldDir;
                backupWorldName = resolveWorldName(worldDir);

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
                return new ProcessBuilder("cp", "-rp", src, dest);
            }
        }

        // ── Step 4: spawn Python ──────────────────────────────────

        private Process spawnPython(ForgeBackupConfig cfg, String snapshotName) {
            String notifyPath = new File(
                cfg.getTempCopyBaseDir(),
                "mcbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();
            String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(liveWorldDir != null ? liveWorldDir : getWorldDirectory());
            File gameRoot = getGameRootDirectory();
            String environmentName = resolveEnvironmentName(gameRoot);

            String pythonExecutable;
            try {
                pythonExecutable = resolvePythonExecutable(cfg);
            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to prepare Python environment", e);
                return null;
            }

            List<String> cmd = new ArrayList<>();
            cmd.add(pythonExecutable);
            cmd.add("-m"); cmd.add("mcbackup");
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
            cmd.add("--environment-path"); cmd.add(gameRoot.getAbsolutePath());
            cmd.add("--environment-name"); cmd.add(environmentName);
            cmd.add("--environment-policy-file"); cmd.add(cfg.getEnvironmentPolicyFile().getAbsolutePath());
            cmd.add(cfg.validate ? "--validate" : "--no-validate");
            cmd.add("--diff-chain"); cmd.add(cfg.diffChain);
            cmd.add("--notify-failure-path"); cmd.add(notifyPath);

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
                McBackupMod.LOGGER.error("Failed to spawn Python process", e);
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

            boolean done = proc.waitFor(30, TimeUnit.MINUTES);
            if (!done) {
                McBackupMod.LOGGER.error("Backup timed out after 30 minutes.");
                proc.destroy();
                return -1;
            }
            return proc.exitValue();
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
                    break;
                default:
                    notifyOps("\u00a7cBackup failed (exit code " + exit + ").");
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

        private JsonObject readNotificationFile(ForgeBackupConfig cfg) {
            String notifyPath = new File(
                cfg.getTempCopyBaseDir(), "mcbackup_notify_" + startTime + ".json"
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
