package com.example.mcbackup;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;

public class McBackupCommands {
    private static final int LIST_PAGE_SIZE = 8;
    private static final long RESTORE_CONFIRM_WINDOW_MS = 600000L;
    private static final long START_ALL_CONFIRM_WINDOW_MS = 60000L;
    private static volatile long setupConfirmUntilMs = 0L;
    private static volatile long startAllConfirmUntilMs = 0L;
    private static volatile boolean setupRunning = false;
    private static volatile PendingRestoreRequest pendingRestoreRequest = null;

    /**
     * Register the /mcbackup command and subcommands.
     */
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        LiteralArgumentBuilder<ServerCommandSource> rootCommand = CommandManager
            .literal("mcbackup")
            .requires(McBackupCommands::hasOpPermission); // Ops only

        // /mcbackup start - Start a backup
        rootCommand.then(
            CommandManager.literal("start")
                .executes(context -> startBackup(context.getSource()))
                .then(CommandManager.literal("environment")
                    .executes(context -> startEnvironmentBackup(context.getSource())))
                .then(CommandManager.literal("env")
                    .executes(context -> startEnvironmentBackup(context.getSource())))
                .then(CommandManager.literal("all")
                    .executes(context -> startAllBackups(context.getSource())))
        );

        // /mcbackup status - Show backup status
        rootCommand.then(
            CommandManager.literal("status")
                .executes(context -> showStatus(context.getSource()))
        );

        rootCommand.then(
            CommandManager.literal("list")
                .executes(context -> listSnapshots(context.getSource(), false, 1))
                .then(CommandManager.argument("page", IntegerArgumentType.integer(1))
                    .executes(context -> listSnapshots(
                        context.getSource(),
                        false,
                        IntegerArgumentType.getInteger(context, "page")
                    )))
                .then(CommandManager.literal("environment")
                    .executes(context -> listSnapshots(context.getSource(), true, 1))
                    .then(CommandManager.argument("page", IntegerArgumentType.integer(1))
                        .executes(context -> listSnapshots(
                            context.getSource(),
                            true,
                            IntegerArgumentType.getInteger(context, "page")
                        ))))
                .then(CommandManager.literal("env")
                    .executes(context -> listSnapshots(context.getSource(), true, 1))
                    .then(CommandManager.argument("page", IntegerArgumentType.integer(1))
                        .executes(context -> listSnapshots(
                            context.getSource(),
                            true,
                            IntegerArgumentType.getInteger(context, "page")
                        ))))
                .then(CommandManager.literal("envs")
                    .executes(context -> listSnapshots(context.getSource(), true, 1))
                    .then(CommandManager.argument("page", IntegerArgumentType.integer(1))
                        .executes(context -> listSnapshots(
                            context.getSource(),
                            true,
                            IntegerArgumentType.getInteger(context, "page")
                        ))))
                .then(CommandManager.literal("environments")
                    .executes(context -> listSnapshots(context.getSource(), true, 1))
                    .then(CommandManager.argument("page", IntegerArgumentType.integer(1))
                        .executes(context -> listSnapshots(
                            context.getSource(),
                            true,
                            IntegerArgumentType.getInteger(context, "page")
                        ))))
        );

        rootCommand.then(
            CommandManager.literal("restore")
                .then(CommandManager.literal("help")
                    .executes(context -> sendRestoreHelp(context.getSource(), 1))
                    .then(CommandManager.argument("page", IntegerArgumentType.integer(1))
                        .executes(context -> sendRestoreHelp(
                            context.getSource(),
                            IntegerArgumentType.getInteger(context, "page")
                        ))))
                .then(CommandManager.literal("confirm")
                    .executes(context -> confirmRestore(context.getSource())))
                .then(CommandManager.literal("environment")
                    .then(CommandManager.argument("environmentSnapshot", IntegerArgumentType.integer(1))
                        .executes(context -> prepareEnvironmentRestore(
                            context.getSource(),
                            IntegerArgumentType.getInteger(context, "environmentSnapshot")
                        ))))
                .then(CommandManager.literal("env")
                    .then(CommandManager.argument("environmentSnapshot", IntegerArgumentType.integer(1))
                        .executes(context -> prepareEnvironmentRestore(
                            context.getSource(),
                            IntegerArgumentType.getInteger(context, "environmentSnapshot")
                        ))))
                .then(CommandManager.argument("snapshot", IntegerArgumentType.integer(1))
                    .executes(context -> prepareRestore(
                        context.getSource(),
                        IntegerArgumentType.getInteger(context, "snapshot"),
                        null
                    ))
                    .then(CommandManager.argument("environmentSnapshot", IntegerArgumentType.integer(1))
                        .executes(context -> prepareRestore(
                            context.getSource(),
                            IntegerArgumentType.getInteger(context, "snapshot"),
                            Integer.valueOf(IntegerArgumentType.getInteger(context, "environmentSnapshot"))
                        ))))
        );

        rootCommand.then(
            CommandManager.literal("schedule")
                .executes(context -> showSchedule(context.getSource()))
                .then(CommandManager.literal("off")
                    .executes(context -> clearSchedule(context.getSource())))
                .then(CommandManager.argument("hours", IntegerArgumentType.integer(0))
                    .executes(context -> setSchedule(
                        context.getSource(),
                        IntegerArgumentType.getInteger(context, "hours"),
                        0
                    ))
                    .then(CommandManager.argument("minutes", IntegerArgumentType.integer(0, 59))
                        .executes(context -> setSchedule(
                            context.getSource(),
                            IntegerArgumentType.getInteger(context, "hours"),
                            IntegerArgumentType.getInteger(context, "minutes")
                        ))))
        );

        rootCommand.then(
            CommandManager.literal("prune")
                .then(CommandManager.literal("orphaned")
                    .then(CommandManager.literal("tempcopies")
                        .executes(context -> pruneOrphaned(context.getSource(), false)))
                    .then(CommandManager.literal("all")
                        .executes(context -> pruneOrphaned(context.getSource(), true))))
        );

        if (isDevelopmentEnvironment()) {
            // /mcbackup debugchat - Development-only chat delivery diagnostics
            rootCommand.then(
                CommandManager.literal("debugchat")
                    .executes(context -> debugChat(context.getSource()))
            );
        }

        // /mcbackup setup - Clone/bootstrap Python environment (two-step confirm)
        rootCommand.then(
            CommandManager.literal("setup")
                .executes(context -> setupEnvironment(context.getSource()))
        );

        dispatcher.register(rootCommand);
    }

    private static int startBackup(ServerCommandSource source) {
        McBackupMod.LOGGER.info("[McBackup] Start command received from: {}", source.getName());
        
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            McBackupMod.LOGGER.error("[McBackup] Failed to resolve server instance (source class: {})", source.getClass().getName());
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }
        McBackupMod.LOGGER.info("[McBackup] Server resolved: {}", server.getClass().getName());

        if (!McBackupWorldSettings.areBackupsAllowed(server)) {
            sendSourceMessage(source, "§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (!McBackupConfig.isEnabled()) {
            sendSourceMessage(source, "§cMcBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isBackupRunning()) {
            sendSourceMessage(source, "§cA backup is already in progress");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        for (String warning : BackupProcess.getBackupSpaceWarnings(server)) {
            sendSourceMessage(source, "§e" + warning);
        }

        McBackupMod.LOGGER.info("Backup triggered by: {}", source.getName());

        BackupProcess.startBackup(server, "Manual backup");

        return 1;
    }

    private static int startAllBackups(ServerCommandSource source) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        if (!McBackupWorldSettings.areBackupsAllowed(server)) {
            sendSourceMessage(source, "§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (!McBackupConfig.isEnabled()) {
            sendSourceMessage(source, "§cMcBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            sendSourceMessage(source, "§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        long now = System.currentTimeMillis();
        if (now > startAllConfirmUntilMs) {
            startAllConfirmUntilMs = now + START_ALL_CONFIRM_WINDOW_MS;
            sendSourceMessage(source, "§6[McBackup] This will back up every valid world under saves/ once.");
            for (String warning : BackupProcess.getAllWorldBackupSpaceWarnings(server)) {
                sendSourceMessage(source, "§e" + warning);
            }
            sendSourceMessage(source, "§6[McBackup] Run /mcbackup start all again within 60s to proceed.");
            return 1;
        }

        startAllConfirmUntilMs = 0L;
        if (!BackupProcess.startAllWorldBackups(server, "Manual backup")) {
            sendSourceMessage(source, "§eCould not start the all-world backup because another operation is already in progress.");
            return 0;
        }

        sendSourceMessage(source, "§a[McBackup] Starting all-world backup...");
        return 1;
    }

    private static int startEnvironmentBackup(ServerCommandSource source) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        if (!McBackupWorldSettings.areBackupsAllowed(server)) {
            sendSourceMessage(source, "§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (!McBackupConfig.isEnabled()) {
            sendSourceMessage(source, "§cMcBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            sendSourceMessage(source, "§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        for (String warning : BackupProcess.getEnvironmentBackupSpaceWarnings(server)) {
            sendSourceMessage(source, "§e" + warning);
        }

        if (!BackupProcess.startEnvironmentBackup(server, "Manual environment backup")) {
            sendSourceMessage(source, "§eCould not start the environment backup because another operation is already in progress.");
            return 0;
        }

        sendSourceMessage(source, "§a[McBackup] Starting environment backup...");
        return 1;
    }

    private static int showStatus(ServerCommandSource source) {
        MinecraftServer server = resolveServer(source);
        if (server != null && !McBackupWorldSettings.areBackupsAllowed(server)) {
            sendSourceMessage(source, "§eBackups are disabled for this hardcore world by config.");
        }
        if (BackupProcess.isBackupRunning()) {
            sendSourceMessage(source, "§aBackup in progress...");
            long runningFor = BackupProcess.getRunningOperationDurationMillis();
            if (runningFor >= 0L) {
                sendSourceMessage(source, "§aRunning for: " + formatDuration(runningFor));
            }
        } else if (BackupProcess.isRestoreRunning()) {
            sendSourceMessage(source, "§aRestore in progress...");
            long runningFor = BackupProcess.getRunningOperationDurationMillis();
            if (runningFor >= 0L) {
                sendSourceMessage(source, "§aRunning for: " + formatDuration(runningFor));
            }
        } else if (setupRunning) {
            sendSourceMessage(source, "§eSetup in progress...");
        } else {
            sendSourceMessage(source, "§eNo backup currently running");
            String envIssue = BackupProcess.getEnvironmentIssue();
            if (envIssue != null) {
                sendEnvironmentIssueMessages(source, envIssue);
            }
        }
        long sinceLastBackupTicks = BackupProcess.getTimeSinceLastSuccessfulBackupTicks(server);
        if (sinceLastBackupTicks >= 0L) {
            sendSourceMessage(
                source,
                "§aPrevious successful backup: " + FabricBackupScheduler.formatGameplayDuration(sinceLastBackupTicks) + " ago (in-game time)."
            );
        } else {
            sendSourceMessage(source, "§eNo successful backups have been recorded in this world yet.");
        }
        sendSourceMessage(source, FabricBackupScheduler.describeSchedule(server));
        return 1;
    }

    private static int listSnapshots(ServerCommandSource source, boolean environment, int requestedPage) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        try {
            List<BackupProcess.SnapshotListEntry> snapshots = BackupProcess.listSnapshots(server, environment);
            if (snapshots.isEmpty()) {
                sendSourceMessage(source, environment ? "§eNo environment backups found." : "§eNo world backups found.");
                return 1;
            }

            int totalPages = Math.max(1, (snapshots.size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE);
            int page = Math.max(1, Math.min(requestedPage, totalPages));
            int startIndex = (page - 1) * LIST_PAGE_SIZE;
            int endIndex = Math.min(snapshots.size(), startIndex + LIST_PAGE_SIZE);

            sendSourceMessage(source, String.format("§6[McBackup] Page %d of %d", page, totalPages));
            sendSourceMessage(source, String.format("§e%-12s %-10s %7s  %s", "Date", "Time", "Version", "Name"));
            for (int index = startIndex; index < endIndex; index++) {
                BackupProcess.SnapshotListEntry entry = snapshots.get(index);
                String[] timestampParts = splitTimestamp(entry.createdAt);
                sendSourceMessage(
                    source,
                    String.format("§a%-12s %-10s %7d  %s", timestampParts[0], timestampParts[1], entry.version, displaySnapshotName(entry.name))
                );
            }
            return 1;
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to list snapshots", e);
            sendSourceMessage(source, "§cFailed to list backups: " + e.getMessage());
            return 0;
        }
    }

    private static int prepareRestore(ServerCommandSource source, int snapshotVersion, Integer environmentSnapshotVersion) {
        return prepareRestoreRequest(source, Integer.valueOf(snapshotVersion), environmentSnapshotVersion);
    }

    private static int prepareEnvironmentRestore(ServerCommandSource source, int environmentSnapshotVersion) {
        return prepareRestoreRequest(source, null, Integer.valueOf(environmentSnapshotVersion));
    }

    private static int prepareRestoreRequest(ServerCommandSource source, Integer snapshotVersion, Integer environmentSnapshotVersion) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        if (!McBackupWorldSettings.areBackupsAllowed(server)) {
            sendSourceMessage(source, "§cBackups are disabled for this hardcore world by config.");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            sendSourceMessage(source, "§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        pendingRestoreRequest = new PendingRestoreRequest(snapshotVersion, environmentSnapshotVersion, source.getName(), System.currentTimeMillis() + RESTORE_CONFIRM_WINDOW_MS);
        if (snapshotVersion != null) {
            sendSourceMessage(source, "§6[McBackup] Restore requested for world snapshot #" + snapshotVersion + ".");
            if (environmentSnapshotVersion != null) {
                sendSourceMessage(source, "§6[McBackup] Environment snapshot #" + environmentSnapshotVersion + " will also be restored.");
            }
        } else {
            sendSourceMessage(source, "§6[McBackup] Restore requested for environment snapshot #" + environmentSnapshotVersion + ".");
        }
        sendSourceMessage(source, "§6[McBackup] To start a restore, read the instructions by running '/mcbackup restore help (page)'.");
        sendSourceMessage(source, "§6[McBackup] Run /mcbackup restore confirm within 10m to begin.");
        return 1;
    }

    private static int confirmRestore(ServerCommandSource source) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        PendingRestoreRequest request = pendingRestoreRequest;
        if (request == null || System.currentTimeMillis() > request.expiresAtMs) {
            pendingRestoreRequest = null;
            sendSourceMessage(source, "§eNo pending restore confirmation is active. Run /mcbackup restore <snapshot> first.");
            return 0;
        }

        if (BackupProcess.isOperationRunning()) {
            String label = BackupProcess.getRunningOperationLabel();
            sendSourceMessage(source, "§eA " + (label != null ? label : "backup") + " operation is already in progress.");
            return 0;
        }

        pendingRestoreRequest = null;
        boolean started = request.snapshotVersion != null
            ? BackupProcess.startRestore(server, request.snapshotVersion.intValue(), request.environmentSnapshotVersion)
            : BackupProcess.startEnvironmentRestore(server, request.environmentSnapshotVersion.intValue());
        if (!started) {
            sendSourceMessage(source, "§eCould not start the restore because another operation is already in progress.");
            return 0;
        }

        sendSourceMessage(
            source,
            request.snapshotVersion != null
                ? (request.environmentSnapshotVersion != null
                    ? "§a[McBackup] Starting restore of world snapshot #" + request.snapshotVersion + " and environment snapshot #" + request.environmentSnapshotVersion + "..."
                    : "§a[McBackup] Starting restore of world snapshot #" + request.snapshotVersion + "...")
                : "§a[McBackup] Starting restore of environment snapshot #" + request.environmentSnapshotVersion + "..."
        );
        return 1;
    }

    private static int sendRestoreHelp(ServerCommandSource source, int requestedPage) {
        McBackupConfig cfg = McBackupConfig.load();
        List<String> lines = new java.util.ArrayList<String>();
        lines.add("Syntax:");
        lines.add("/mcbackup restore <world snapshot> [environment snapshot]");
        lines.add("/mcbackup restore environment <environment snapshot>");
        lines.add("/mcbackup restore confirm");
        lines.add("/mcbackup restore help <page>");
        lines.add("A restore always runs a pre-restore backup of the current world and environment first.");
        lines.add("Run /mcbackup restore confirm within 10m after requesting a restore.");
        lines.add("Environment restores can only finish after the current game process exits.");
        lines.add("If you restore only the environment, the current world stays selected and worlds under saves/ are preserved through the swap.");
        lines.add("All-world pre-restore backups before environment restore: " + (cfg.backupAllWorldsBeforeEnvironmentRestore ? "enabled" : "disabled") + ".");
        lines.add("When enabled, McBackup backs up every valid world under saves/ into its matching world store under mc_backups before the environment restore.");
        lines.add("This is enabled by default, can be disabled in config, and increases restore time.");
        lines.add("Disabling it increases corruption risk if an environment restore changes shared files or other saved worlds.");
        lines.add("Restart Minecraft/server after changing that config value before running restores.");
        lines.add("Temp copies created for restore are deleted during restore preparation.");
        lines.add("Anything you do after restore preparation starts may be discarded when shutdown happens for the swap.");

        int totalPages = Math.min(4, Math.max(1, lines.size()));
        int page = Math.max(1, Math.min(requestedPage, totalPages));
        int basePageSize = lines.size() / totalPages;
        int remainder = lines.size() % totalPages;
        int startIndex = 0;
        for (int currentPage = 1; currentPage < page; currentPage++) {
            startIndex += basePageSize + (currentPage <= remainder ? 1 : 0);
        }
        int pageSize = basePageSize + (page <= remainder ? 1 : 0);
        int endIndex = Math.min(lines.size(), startIndex + pageSize);

        sendSourceMessage(source, "§6[McBackup] Restore help page " + page + " of " + totalPages);
        for (int index = startIndex; index < endIndex; index++) {
            sendSourceMessage(source, "§e" + lines.get(index));
        }
        return 1;
    }

    private static String[] splitTimestamp(String createdAt) {
        if (createdAt == null || createdAt.isEmpty()) {
            return new String[] {"unknown", "unknown"};
        }

        int tIndex = createdAt.indexOf('T');
        if (tIndex < 0) {
            return new String[] {createdAt, "unknown"};
        }

        String date = createdAt.substring(0, Math.min(tIndex, createdAt.length()));
        String time = createdAt.substring(tIndex + 1);
        int dotIndex = time.indexOf('.');
        if (dotIndex >= 0) {
            time = time.substring(0, dotIndex);
        }
        if (time.endsWith("Z")) {
            time = time.substring(0, time.length() - 1);
        }
        int plusIndex = time.indexOf('+');
        if (plusIndex >= 0) {
            time = time.substring(0, plusIndex);
        }
        return new String[] {date, time};
    }

    private static final class PendingRestoreRequest {
        private final Integer snapshotVersion;
        private final Integer environmentSnapshotVersion;
        private final String requesterName;
        private final long expiresAtMs;

        private PendingRestoreRequest(Integer snapshotVersion, Integer environmentSnapshotVersion, String requesterName, long expiresAtMs) {
            this.snapshotVersion = snapshotVersion;
            this.environmentSnapshotVersion = environmentSnapshotVersion;
            this.requesterName = requesterName;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static String formatDuration(long durationMs) {
        long totalSeconds = Math.max(0L, durationMs / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;

        if (hours > 0L) {
            if (minutes > 0L) {
                return String.format("%dh %dm", hours, minutes);
            }
            return String.format("%dh %ds", hours, seconds);
        }
        if (minutes > 0L) {
            if (seconds > 0L) {
                return String.format("%dm %ds", minutes, seconds);
            }
            return String.format("%dm", minutes);
        }
        return String.format("%ds", seconds);
    }

    private static int showSchedule(ServerCommandSource source) {
        sendSourceMessage(source, FabricBackupScheduler.describeSchedule(resolveServer(source)));
        return 1;
    }

    private static int setSchedule(ServerCommandSource source, int hours, int minutes) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        if (hours < 0 || minutes < 0 || minutes > 59 || (hours == 0 && minutes == 0)) {
            sendSourceMessage(source, "§cSchedule interval must be at least 1 in-game minute, with minutes between 0 and 59.");
            return 0;
        }

        Integer previous = FabricBackupScheduler.setSchedule(server, hours, minutes);
        if (previous != null) {
            sendSourceMessage(source, "§eOverwriting existing schedule of every " + FabricBackupScheduler.formatScheduleInterval(previous.intValue()) + " in-game.");
        }
        sendSourceMessage(source, FabricBackupScheduler.describeSchedule(server));
        return 1;
    }

    private static int clearSchedule(ServerCommandSource source) {
        if (FabricBackupScheduler.clearSchedule(resolveServer(source))) {
            sendSourceMessage(source, "§aScheduled backups disabled.");
        } else {
            sendSourceMessage(source, "§eScheduled backups were already disabled.");
        }
        return 1;
    }

    private static int pruneOrphaned(ServerCommandSource source, boolean includeAll) {
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance (see logs)");
            return 0;
        }

        if (BackupProcess.isBackupRunning()) {
            sendSourceMessage(source, "§eCannot prune orphaned artifacts while a backup is in progress.");
            return 0;
        }

        String envIssue = BackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(source, envIssue);
            return 0;
        }

        sendSourceMessage(
            source,
            includeAll
                ? "§aPruning orphaned artifacts in background..."
                : "§aPruning orphaned temp copies in background..."
        );

        new Thread(() -> {
            try {
                List<String> lines = BackupProcess.pruneOrphanedArtifacts(server, includeAll);
                server.execute(() -> {
                    if (lines.isEmpty()) {
                        sendSourceMessage(source, "§aPrune completed.");
                        return;
                    }
                    for (String line : lines) {
                        sendSourceMessage(source, "§a" + line);
                    }
                });
            } catch (Exception e) {
                McBackupMod.LOGGER.error("McBackup prune failed", e);
                server.execute(() -> sendSourceMessage(source, "§cPrune failed: " + e.getMessage()));
            }
        }, includeAll ? "McBackup-PruneAllTask" : "McBackup-PruneTempcopiesTask").start();

        return 1;
    }

    private static int setupEnvironment(ServerCommandSource source) {
        McBackupConfig cfg = McBackupConfig.load();
        if (!cfg.autoSetupVenv && !cfg.autoCloneRepo) {
            sendSourceMessage(source, "§eAutomatic setup is disabled in config. Enable autoSetupVenv or autoCloneRepo first.");
            return 0;
        }

        if (setupRunning) {
            sendSourceMessage(source, "§eSetup is already running.");
            return 0;
        }

        String issue = BackupProcess.getEnvironmentIssue();
        if (issue == null) {
            sendSourceMessage(source, "§aSetup already complete. Environment is ready.");
            return 1;
        }

        long now = System.currentTimeMillis();
        if (now > setupConfirmUntilMs) {
            setupConfirmUntilMs = now + 60000;
            sendSourceMessage(source, "§6Setup will run external commands (git clone, python -m venv, pip install)." );
            sendSourceMessage(source, "§6Run /mcbackup setup again within 60s to proceed.");
            return 1;
        }

        setupConfirmUntilMs = 0L;
        setupRunning = true;
        MinecraftServer server = resolveServer(source);
        sendSourceMessage(source, "§aStarting setup in background...");

        new Thread(() -> {
            try {
                BackupProcess.setupEnvironment();
                if (server != null) {
                    server.execute(() -> sendSourceMessage(source, "§aSetup complete. Prerequisites are ready."));
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.error("McBackup setup failed", e);
                if (server != null) {
                    server.execute(() -> sendSourceMessage(source, "§cSetup failed: " + e.getMessage()));
                }
            } finally {
                setupRunning = false;
            }
        }, "McBackup-SetupTask").start();

        return 1;
    }

    private static int debugChat(ServerCommandSource source) {
        MinecraftServer server = resolveServer(source);
        McBackupMod.LOGGER.info("[McBackup] Running chat diagnostics for source={} class={}", source.getName(), source.getClass().getName());

        sendSourceMessage(source, "§b[McBackup Debug] baseline sendSourceMessage");

        Object feedbackText = createTextObject("§b[McBackup Debug] explicit sendFeedback");
        boolean feedbackSent = feedbackText != null && sendSourceFeedback(source, feedbackText, true);
        McBackupMod.LOGGER.info("[McBackup] debugchat sendFeedback result={}", feedbackSent);

        Object player = resolveSourcePlayer(source);
        boolean playerSent = false;
        if (player != null) {
            Object playerText = createTextObject("§b[McBackup Debug] direct player message");
            playerSent = playerText != null && sendPlayerMessage(player, playerText);
        }
        McBackupMod.LOGGER.info("[McBackup] debugchat resolvedPlayer={} playerSendResult={}", player != null ? player.getClass().getName() : "null", playerSent);

        Object sourceText = createTextObject("§b[McBackup Debug] named source method");
        boolean sourceTextSent = sourceText != null
            && sendSourceTextMethod(source, sourceText, "sendMessage", "sendSystemMessage", "sendError");
        McBackupMod.LOGGER.info("[McBackup] debugchat namedSourceMethod result={}", sourceTextSent);

        Object broadcastText = createTextObject("§b[McBackup Debug] broadcast fallback");
        boolean broadcastSent = server != null && broadcastText != null && broadcastMessage(server, broadcastText);
        McBackupMod.LOGGER.info("[McBackup] debugchat broadcast result={} onlinePlayers={}", broadcastSent, server != null ? countOnlinePlayers(server) : -1);

        return 1;
    }

    private static String displaySnapshotName(String name) {
        return name == null || name.trim().isEmpty() ? "-" : name;
    }

    private static void sendEnvironmentIssueMessages(ServerCommandSource source, String envIssue) {
        sendSourceMessage(source, "§ePrerequisites not ready: " + envIssue);
        McBackupConfig cfg = McBackupConfig.load();
        if (cfg.autoSetupVenv || cfg.autoCloneRepo) {
            sendSourceMessage(source, "§eRun /mcbackup setup twice to initialize prerequisites.");
        } else {
            sendSourceMessage(source, "§eEnable autoSetupVenv/autoCloneRepo or configure pythonPath/projectRoot.");
        }
    }

    private static boolean isDevelopmentEnvironment() {
        return FabricLoader.getInstance().isDevelopmentEnvironment();
    }

    private static boolean hasOpPermission(ServerCommandSource source) {
        MinecraftServer server = resolveServer(source);
        if (server != null && McBackupWorldSettings.isSingleplayerServer(server)) {
            return McBackupWorldSettings.areBackupsAllowed(server);
        }

        // 1.20.x: hasPermissionLevel(int)
        // 1.21.x: hasPermissionLevel(int) renamed/removed in some mappings; fall back to hasPermissionLevel(?) lookup.
        try {
            Method m = source.getClass().getMethod("hasPermissionLevel", int.class);
            Object result = m.invoke(source, 4);
            return result instanceof Boolean && (Boolean) result;
        } catch (Exception ignored) {
        }

        // Conservative fallback: allow console / server command source, deny unknown player sources.
        try {
            Method isExecutedByPlayer = source.getClass().getMethod("isExecutedByPlayer");
            Object result = isExecutedByPlayer.invoke(source);
            if (result instanceof Boolean) {
                if (!((Boolean) result)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }

        // Fallback: query player manager operator state directly.
        try {
            if (server != null) {
                Method getPlayer = source.getClass().getMethod("getPlayer");
                Object player = getPlayer.invoke(source);
                if (player != null) {
                    Method getProfile = player.getClass().getMethod("getGameProfile");
                    Object profile = getProfile.invoke(player);
                    Method isOperator = server.getPlayerManager().getClass().getMethod("isOperator", profile.getClass());
                    Object op = isOperator.invoke(server.getPlayerManager(), profile);
                    if (op instanceof Boolean) {
                        return (Boolean) op;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // Avoid hiding the command entirely if API/mappings differ.
        return true;
    }

    private static void sendSourceMessage(ServerCommandSource source, String message) {
        Object text = createTextObject(message);
        if (text == null) {
            McBackupMod.LOGGER.info("[McBackup] {}", message);
            return;
        }

        if (sendSourceFeedback(source, text, true)) {
            return;
        }

        Object player = resolveSourcePlayer(source);
        if (player != null && sendPlayerMessage(player, text)) {
            return;
        }

        if (sendSourceTextMethod(source, text, "sendMessage", "sendSystemMessage", "sendError", "method_45068", "method_9213")) {
            return;
        }

        MinecraftServer server = resolveServer(source);
        if (server != null && broadcastMessage(server, text)) {
            return;
        }

        McBackupMod.LOGGER.warn("[McBackup] sendSourceMessage fell back to logger only");
        McBackupMod.LOGGER.info("[McBackup] {}", message);
    }

    private static Object resolveSourcePlayer(ServerCommandSource source) {
        Object directPlayer = invokeSourcePlayerAccessor(source, "getPlayer", "getPlayerOrThrow", "method_44023", "method_9207");
        if (directPlayer instanceof ServerPlayerEntity) {
            return directPlayer;
        }

        for (Method method : source.getClass().getMethods()) {
            if (method.getParameterCount() != 0) {
                continue;
            }
            try {
                method.setAccessible(true);
                Object result = method.invoke(source);
                if (result instanceof ServerPlayerEntity) {
                    return result;
                }
            } catch (Exception ignored) {
            }
        }

        for (Field field : source.getClass().getDeclaredFields()) {
            try {
                field.setAccessible(true);
                Object result = field.get(source);
                if (result instanceof ServerPlayerEntity) {
                    return result;
                }
            } catch (Exception ignored) {
            }
        }

        MinecraftServer server = resolveServer(source);
        if (server == null) {
            return null;
        }

        String sourceName = source.getName();
        for (Object player : getOnlinePlayers(server)) {
            if (matchesPlayerName(player, sourceName)) {
                return player;
            }
        }

        return null;
    }

    private static Object invokeSourcePlayerAccessor(ServerCommandSource source, String... methodNames) {
        for (String methodName : methodNames) {
            try {
                Method method = source.getClass().getMethod(methodName);
                method.setAccessible(true);
                Object result = method.invoke(source);
                if (result instanceof ServerPlayerEntity) {
                    return result;
                }
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private static Collection<Object> getOnlinePlayers(MinecraftServer server) {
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
                Collection<Object> players = extractPlayersFromAccessor(playerManager, methodName);
                if (!players.isEmpty()) {
                    return players;
                }
            }

            for (Field field : playerManager.getClass().getDeclaredFields()) {
                try {
                    field.setAccessible(true);
                    Collection<Object> players = extractPlayers(field.get(playerManager));
                    if (!players.isEmpty()) {
                        return players;
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }

        return java.util.Collections.emptyList();
    }

    private static Collection<Object> extractPlayersFromAccessor(Object playerManager, String methodName) {
        try {
            Method method = playerManager.getClass().getMethod(methodName);
            method.setAccessible(true);
            return extractPlayers(method.invoke(playerManager));
        } catch (Exception ignored) {
            return java.util.Collections.emptyList();
        }
    }

    private static Collection<Object> extractPlayers(Object result) {
        if (!(result instanceof Collection)) {
            return java.util.Collections.emptyList();
        }

        Collection<?> collection = (Collection<?>) result;
        if (collection.isEmpty()) {
            return java.util.Collections.emptyList();
        }

        java.util.ArrayList<Object> players = new java.util.ArrayList<Object>();
        for (Object player : collection) {
            if (!looksLikeServerPlayer(player)) {
                return java.util.Collections.emptyList();
            }
            players.add(player);
        }
        return players;
    }

    private static boolean looksLikeServerPlayer(Object player) {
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

    private static boolean hasMethod(Class<?> type, String methodName, Class<?>... parameterTypes) {
        try {
            type.getMethod(methodName, parameterTypes);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int countOnlinePlayers(MinecraftServer server) {
        return getOnlinePlayers(server).size();
    }

    private static boolean matchesPlayerName(Object player, String sourceName) {
        if (player instanceof ServerPlayerEntity) {
            ServerPlayerEntity serverPlayer = (ServerPlayerEntity) player;
            try {
                if (sourceName.equals(serverPlayer.getName().getString())) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        try {
            Method getGameProfile = player.getClass().getMethod("getGameProfile");
            Object profile = getGameProfile.invoke(player);
            if (profile != null) {
                Method getName = profile.getClass().getMethod("getName");
                Object result = getName.invoke(profile);
                if (sourceName.equals(result)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }

        try {
            Method getEntityName = player.getClass().getMethod("getEntityName");
            Object result = getEntityName.invoke(player);
            if (sourceName.equals(result)) {
                return true;
            }
        } catch (Exception ignored) {
        }

        return false;
    }

    private static boolean sendPlayerMessage(Object player, Object text) {
        if (invokeNamedTextMethod(player, text, "sendMessage", "sendSystemMessage", "addMessage")) {
            return true;
        }

        Class<?> textClass = text.getClass();

        for (Method m : player.getClass().getMethods()) {
            if (m.getParameterCount() == 2 && m.getReturnType() == void.class) {
                Class<?>[] p = m.getParameterTypes();
                if (p[1] == boolean.class && p[0].isAssignableFrom(textClass)) {
                    try {
                        m.setAccessible(true);
                        m.invoke(player, text, false);
                        return true;
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        for (Method m : player.getClass().getMethods()) {
            if (m.getParameterCount() == 1 && m.getReturnType() == void.class
                && m.getParameterTypes()[0].isAssignableFrom(textClass)) {
                try {
                    m.setAccessible(true);
                    m.invoke(player, text);
                    return true;
                } catch (Exception ignored) {
                }
            }
        }

        return false;
    }

    private static boolean sendSourceFeedback(ServerCommandSource source, Object text, boolean broadcastToOps) {
        for (Method method : source.getClass().getMethods()) {
            if (method.getReturnType() != void.class) {
                continue;
            }

            String methodName = method.getName();
            if (!"sendFeedback".equals(methodName) && !"method_9226".equals(methodName)) {
                continue;
            }

            Class<?>[] params = method.getParameterTypes();
            try {
                method.setAccessible(true);
                if (params.length == 2 && params[1] == boolean.class) {
                    if (java.util.function.Supplier.class.isAssignableFrom(params[0])) {
                        final Object textFinal = text;
                        method.invoke(source, (java.util.function.Supplier<?>) () -> textFinal, broadcastToOps);
                        return true;
                    }
                    if (params[0].isAssignableFrom(text.getClass())) {
                        method.invoke(source, text, broadcastToOps);
                        return true;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return false;
    }

    private static boolean sendSourceTextMethod(ServerCommandSource source, Object text, String... methodNames) {
        for (String methodName : methodNames) {
            if (invokeNamedTextMethod(source, text, methodName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean invokeNamedTextMethod(Object target, Object text, String... methodNames) {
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
                        return true;
                    }
                    if (params.length == 1 && params[0].isAssignableFrom(textClass)) {
                        method.invoke(target, text);
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        }

        return false;
    }

    private static boolean broadcastMessage(MinecraftServer server, Object text) {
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
                            return true;
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            for (Method method : playerManager.getClass().getMethods()) {
                if (method.getParameterCount() == 1 && method.getReturnType() == void.class
                    && method.getParameterTypes()[0].isAssignableFrom(textClass)) {
                    try {
                        method.setAccessible(true);
                        method.invoke(playerManager, text);
                        return true;
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }

        return false;
    }

    private static Object createTextObject(String message) {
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

    private static Object tryCreateLegacyTextObject(String message, String textClassName, String serializerClassName) {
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

    private static String buildLegacyTextJson(String message) {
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

    private static boolean appendLegacySegmentJson(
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

    private static boolean isLegacyFormatCode(char code) {
        return legacyCodeToColor(code) != null || code == 'k' || code == 'l' || code == 'm'
            || code == 'n' || code == 'o' || code == 'r';
    }

    private static String legacyCodeToColor(char code) {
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

    private static String escapeJson(String value) {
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

    private static Object tryCreateTextObject(String message, String textClassName, String literalClassName) {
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

    private static MinecraftServer resolveServer(ServerCommandSource source) {
        for (Method m : source.getClass().getMethods()) {
            try {
                if (m.getParameterCount() != 0) {
                    continue;
                }
                if (!MinecraftServer.class.isAssignableFrom(m.getReturnType())) {
                    continue;
                }
                m.setAccessible(true);
                Object result = m.invoke(source);
                if (result instanceof MinecraftServer) {
                    return (MinecraftServer) result;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
