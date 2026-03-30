package com.example.mcbackup;

import net.minecraft.server.MinecraftServer;
import net.minecraft.text.Text;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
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
    private static volatile AbstractBackupTask currentBackupTask = null;

    /**
     * Start a backup operation.
     * Runs asynchronously to avoid blocking the server.
     */
    public static void startBackup(MinecraftServer server) {
        if (currentBackupTask != null && currentBackupTask.isRunning()) {
            // Backup already in progress
            return;
        }

        currentBackupTask = new AbstractBackupTask(server);
        currentBackupTask.start();
    }

    /**
     * Check if a backup is currently running.
     */
    public static boolean isBackupRunning() {
        return currentBackupTask != null && currentBackupTask.isRunning();
    }

    /**
     * Background task for running the backup.
     */
    static class AbstractBackupTask extends Thread {
        private final MinecraftServer server;
        private volatile boolean running = false;
        private volatile boolean completed = false;
        private String tempCopyPath = null;
        private long startTime;

        public AbstractBackupTask(MinecraftServer server) {
            super("McBackup-BackupTask");
            this.server = server;
            this.setDaemon(false);
        }

        @Override
        public void run() {
            running = true;
            startTime = System.currentTimeMillis();

            try {
                // Step 1: Save-off (pause writes)
                server.getPlayerManager().savePlayerData();
                server.execute(() -> server.getCommandManager().execute(
                    server.getCommandSource(),
                    "save-off"
                ));

                // Brief delay to ensure save-off is applied
                Thread.sleep(1000);

                // Step 2: Create temp world copy
                if (!createTempWorldCopy()) {
                    notifyFailure("Failed to create temp world copy");
                    return;
                }

                // Step 3: Save-on (resume writes)
                server.execute(() -> server.getCommandManager().execute(
                    server.getCommandSource(),
                    "save-on"
                ));

                // Step 4: Spawn Python backup process
                Process backupProcess = spawnBackupProcess();
                if (backupProcess == null) {
                    notifyFailure("Failed to spawn backup process");
                    return;
                }

                // Step 5: Wait for completion
                int exitCode = waitForBackupProcess(backupProcess);

                // Step 6: Handle result
                handleBackupResult(exitCode);

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Backup task failed with exception", e);
                notifyFailure("Backup error: " + e.getMessage());
            } finally {
                running = false;
                completed = true;
            }
        }

        private boolean createTempWorldCopy() {
            try {
                String timestamp = String.valueOf(Instant.now().getEpochSecond());
                tempCopyPath = new File(
                    McBackupConfig.getTempCopyBase(),
                    "mcbackup_" + timestamp + "_" + System.nanoTime() % 10000
                ).getAbsolutePath();

                // Create parent directory if needed
                new File(tempCopyPath).getParentFile().mkdirs();

                // Get world directory
                File worldDir = server.getSavesDirectory().toFile();

                // Copy world using system command (tar on Unix, xcopy on Windows)
                ProcessBuilder pb = new ProcessBuilder();
                String os = System.getProperty("os.name").toLowerCase();

                if (os.contains("win")) {
                    pb.command("xcopy", worldDir.getAbsolutePath(), tempCopyPath, "/I", "/E", "/Y");
                } else {
                    // Unix: use cp -r
                    pb.command("cp", "-r", worldDir.getAbsolutePath(), tempCopyPath);
                }

                pb.redirectErrorStream(true);
                Process copyProcess = pb.start();
                int copyExitCode = copyProcess.waitFor(5, TimeUnit.MINUTES);

                if (copyExitCode != 0) {
                    McBackupMod.LOGGER.error("World copy failed with exit code: {}", copyExitCode);
                    return false;
                }

                McBackupMod.LOGGER.info("Temp world copy created at: {}", tempCopyPath);
                return true;

            } catch (Exception e) {
                McBackupMod.LOGGER.error("Failed to create temp world copy", e);
                return false;
            }
        }

        private Process spawnBackupProcess() {
            try {
                // Find mcbackup executable
                String mcBackupPath = findMcBackupPath();
                if (mcBackupPath == null) {
                    McBackupMod.LOGGER.error("Could not find mcbackup executable");
                    return null;
                }

                // Get world directory
                File worldDir = server.getSavesDirectory().toFile();

                // Build command
                List<String> command = new ArrayList<>();
                command.add("python");
                command.add("-m");
                command.add("mcbackup");
                command.add("mod-backup");
                command.add("--world-path");
                command.add(worldDir.getAbsolutePath());
                command.add("--store-path");
                command.add(McBackupConfig.getBackupStore());
                command.add("--restore-path");
                command.add(tempCopyPath);
                command.add("--validate");

                if (McBackupConfig.isVerbose()) {
                    command.add("--verbose");
                }

                command.add("--diff-chain");
                command.add(McBackupConfig.getDiffChain());

                // Add notify path for failure reporting
                String notifyPath = new File(
                    new File(McBackupConfig.getTempCopyBase()),
                    "mcbackup_notify.json"
                ).getAbsolutePath();
                command.add("--notify-failure-path");
                command.add(notifyPath);

                // Start process
                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(true);

                McBackupMod.LOGGER.info("Spawning backup process: {}", String.join(" ", command));
                return pb.start();

            } catch (IOException e) {
                McBackupMod.LOGGER.error("Failed to spawn backup process", e);
                return null;
            }
        }

        private int waitForBackupProcess(Process process) {
            try {
                // Log process output
                new Thread(() -> {
                    try (Scanner scanner = new Scanner(process.getInputStream())) {
                        while (scanner.hasNextLine()) {
                            String line = scanner.nextLine();
                            if (McBackupConfig.isVerbose()) {
                                McBackupMod.LOGGER.info("[backup] {}", line);
                            }
                        }
                    }
                }).start();

                // Wait for completion with timeout
                boolean completed = process.waitFor(30, TimeUnit.MINUTES);
                if (!completed) {
                    McBackupMod.LOGGER.error("Backup process timed out");
                    process.destroyForcibly();
                    return -1;
                }

                return process.exitValue();

            } catch (InterruptedException e) {
                McBackupMod.LOGGER.error("Backup process interrupted", e);
                process.destroyForcibly();
                return -1;
            }
        }

        private void handleBackupResult(int exitCode) {
            long duration = (System.currentTimeMillis() - startTime) / 1000;

            switch (exitCode) {
                case 0:
                    // Success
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
            String message = String.format(
                "Backup successful (version unknown, %d seconds)",
                durationSeconds
            );

            server.execute(() -> {
                Text text = Text.of("§a[McBackup] ✓ " + message);
                // Broadcast to all ops if configured, or all players
                if (McBackupConfig.shouldNotifyOpsOnly()) {
                    server.getPlayerManager().getPlayerList().stream()
                        .filter(p -> server.getPlayerManager().isOperator(p.getGameProfile()))
                        .forEach(p -> p.sendMessage(text, false));
                } else {
                    server.getPlayerManager().broadcast(text, false);
                }
            });

            McBackupMod.LOGGER.info("Backup succeeded in {} seconds", durationSeconds);
        }

        private void notifyValidationFailure() {
            // Try to read the failure notification JSON
            try {
                String notifyPath = new File(
                    new File(McBackupConfig.getTempCopyBase()),
                    "mcbackup_notify.json"
                ).getAbsolutePath();

                if (Files.exists(Paths.get(notifyPath))) {
                    String content = new String(Files.readAllBytes(Paths.get(notifyPath)));
                    // Parse JSON and extract reason
                    // For now, just use a generic message
                    String message = "Backup validation failed. Temp copy preserved for troubleshooting.";
                    notifyOps(message);
                } else {
                    notifyOps("Backup validation failed.");
                }
            } catch (IOException e) {
                notifyOps("Backup validation failed.");
            }
        }

        private void notifyFailure(String reason) {
            notifyOps("Backup failed: " + reason);
            //Keep temp copy for analysis
            McBackupMod.LOGGER.error("Backup failed: {}", reason);
        }

        private void notifyOps(String message) {
            server.execute(() -> {
                Text text = Text.of("§c[McBackup] ⚠ " + message);
                server.getPlayerManager().getPlayerList().stream()
                    .filter(p -> server.getPlayerManager().isOperator(p.getGameProfile()))
                    .forEach(p -> p.sendMessage(text, false));
            });
        }

        private String findMcBackupPath() {
            // Try common locations
            String[] paths = {
                "python",
                "/usr/bin/python3",
                "C:\\Python311\\python.exe"
            };

            for (String path : paths) {
                try {
                    Process p = new ProcessBuilder(path, "--version").start();
                    p.waitFor(5, TimeUnit.SECONDS);
                    if (p.exitValue() == 0) {
                        return path;
                    }
                } catch (Exception ignored) {
                }
            }

            return null;
        }

        public boolean isRunning() {
            return running;
        }

        public boolean isCompleted() {
            return completed;
        }
    }
}
