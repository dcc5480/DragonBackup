package com.example.mcbackup;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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

    public static synchronized void startBackup(MinecraftServer server) {
        if (currentTask != null && currentTask.isAlive()) return;
        currentTask = new BackupTask(server);
        currentTask.disableSaving();
        currentTask.start();
    }

    public static boolean isRunning() {
        return currentTask != null && currentTask.isAlive();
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

    static class BackupTask extends Thread {

        private final MinecraftServer server;
        private final long startTime;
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
                Process proc = spawnPython(cfg);
                if (proc == null) {
                    notifyOps("\u00a7cBackup failed: could not launch Python process.");
                    return;
                }

                // ── Step 5: Wait up to 30 minutes, handle exit code
                int exit = wait(proc, cfg);
                handleResult(exit, cfg);

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Backup thread crashed", e);
                enableSaving();
                notifyOps("\u00a7cBackup error: " + e.getMessage());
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
            McBackupMod.LOGGER.info("World saving paused (save-off).");
        }

        private void enableSaving() {
            for (WorldServer world : server.worldServers) {
                if (world != null) {
                    setWorldSavingDisabled(world, false);
                }
            }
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

        private Process spawnPython(ForgeBackupConfig cfg) {
            String notifyPath = new File(
                cfg.getTempCopyBaseDir(),
                "mcbackup_notify_" + startTime + ".json"
            ).getAbsolutePath();
            String worldName = backupWorldName != null ? backupWorldName : resolveWorldName(liveWorldDir != null ? liveWorldDir : getWorldDirectory());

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
            String raw = worldDir.getName();
            if (raw == null || raw.trim().isEmpty()) {
                return "default";
            }
            String safe = raw.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            return safe.isEmpty() ? "default" : safe;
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
                    notifyOps("\u00a7aBackup complete (" + secs + "s).");
                    break;
                case 2:
                    // Exit code 2: validation failed — Python wrote notify JSON
                    String notifyPath = new File(
                        cfg.getTempCopyBaseDir(), "mcbackup_notify_" + startTime + ".json"
                    ).getAbsolutePath();
                    String reason = null;
                    try (FileReader r = new FileReader(notifyPath)) {
                        // Gson 2.2.4 (bundled in MC 1.7.10) uses deprecated constructor API
                        JsonObject obj = new JsonParser().parse(r).getAsJsonObject();
                        if (obj.has("reason")) reason = obj.get("reason").getAsString();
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

            for (Object obj : server.getConfigurationManager().playerEntityList) {
                if (obj instanceof EntityPlayerMP) {
                    EntityPlayerMP player = (EntityPlayerMP) obj;
                    if (player.canCommandSenderUseCommand(2, "mcbackup")) {
                        player.addChatMessage(new ChatComponentText(chatMsg));
                    }
                }
            }
        }
    }
}
