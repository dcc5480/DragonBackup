package com.example.mcbackup;

import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;

import java.util.Arrays;
import java.util.List;

/**
 * /mcbackup command for Forge 1.7.10.
 *
 * Subcommands:
 *   /mcbackup start   — trigger a backup immediately
 *   /mcbackup status  — report whether a backup is running
 *
 * Requires op level 2 (operator).
 */
public class BackupCommand extends CommandBase {
    private static final int LIST_PAGE_SIZE = 8;
    private static final long RESTORE_CONFIRM_WINDOW_MS = 600000L;
    private static final long START_ALL_CONFIRM_WINDOW_MS = 60000L;
        @Override
        public boolean canCommandSenderUseCommand(ICommandSender sender) {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && ForgeWorldSettings.isSingleplayerServer(server)) {
                return ForgeWorldSettings.areBackupsAllowed(server);
            }
            return super.canCommandSenderUseCommand(sender);
        }

    private static volatile long setupConfirmUntilMs = 0L;
    private static volatile long startAllConfirmUntilMs = 0L;
    private static volatile boolean setupRunning = false;
    private static volatile PendingRestoreRequest pendingRestoreRequest = null;


    @Override
    public String getCommandName() {
        return "mcbackup";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/mcbackup <start|status|list|restore|setup|schedule|prune>";
    }

    @Override
    public List<String> getCommandAliases() {
        return Arrays.asList("backup");
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        String sub = (args.length > 0) ? args[0].toLowerCase() : "start";

        switch (sub) {
            case "start":
                if (args.length >= 2 && ("environment".equalsIgnoreCase(args[1]) || "env".equalsIgnoreCase(args[1]))) {
                    handleStartEnvironment(sender);
                    return;
                }
                if (args.length >= 2 && "all".equalsIgnoreCase(args[1])) {
                    handleStartAll(sender);
                    return;
                }
                if (!ForgeWorldSettings.areBackupsAllowed(MinecraftServer.getServer())) {
                    sendChat(sender, "\u00a7c[McBackup] Backups are disabled for this hardcore world by config.");
                    return;
                }
                if (ForgeBackupProcess.isRunning()) {
                    sendChat(sender, "\u00a7e[McBackup] A backup is already in progress.");
                } else {
                    String envIssue = ForgeBackupProcess.getEnvironmentIssue();
                    if (envIssue != null) {
                        sendEnvironmentIssueMessages(sender, envIssue);
                        return;
                    }
                    for (String warning : ForgeBackupProcess.getBackupSpaceWarnings(MinecraftServer.getServer())) {
                        sendChat(sender, "\u00a7e[McBackup] " + warning);
                    }
                    ForgeBackupProcess.startBackup(MinecraftServer.getServer(), "Manual backup");
                }
                break;

            case "status":
                if (!ForgeWorldSettings.areBackupsAllowed(MinecraftServer.getServer())) {
                    sendChat(sender, "\u00a7e[McBackup] Backups are disabled for this hardcore world by config.");
                }
                if (ForgeBackupProcess.isRunning()) {
                    sendChat(sender, "\u00a7e[McBackup] Backup is currently running.");
                    long runningFor = ForgeBackupProcess.getRunningOperationDurationMillis();
                    if (runningFor >= 0L) {
                        sendChat(sender, "\u00a7a[McBackup] Running for: " + formatDuration(runningFor));
                    }
                } else if (ForgeBackupProcess.isRestoreRunning()) {
                    sendChat(sender, "\u00a7e[McBackup] Restore is currently running.");
                    long runningFor = ForgeBackupProcess.getRunningOperationDurationMillis();
                    if (runningFor >= 0L) {
                        sendChat(sender, "\u00a7a[McBackup] Running for: " + formatDuration(runningFor));
                    }
                } else if (setupRunning) {
                    sendChat(sender, "\u00a7e[McBackup] Setup is currently running.");
                } else {
                    sendChat(sender, "\u00a7a[McBackup] No backup in progress.");
                    String envIssue = ForgeBackupProcess.getEnvironmentIssue();
                    if (envIssue != null) {
                        sendEnvironmentIssueMessages(sender, envIssue);
                    }
                }
                long sinceLastBackupTicks = ForgeBackupProcess.getTimeSinceLastSuccessfulBackupTicks(MinecraftServer.getServer());
                if (sinceLastBackupTicks >= 0L) {
                    sendChat(sender, "\u00a7a[McBackup] Previous successful backup: " + ForgeBackupScheduler.formatGameplayDuration(sinceLastBackupTicks) + " ago (in-game time).");
                } else {
                    sendChat(sender, "\u00a7e[McBackup] No successful backups have been recorded in this world yet.");
                }
                sendChat(sender, ForgeBackupScheduler.describeSchedule(MinecraftServer.getServer()));
                break;

            case "list":
                handleList(sender, args);
                break;

            case "restore":
                handleRestore(sender, args);
                break;

            case "setup":
                handleSetup(sender);
                break;

            case "schedule":
                handleSchedule(sender, args);
                break;

            case "prune":
                handlePrune(sender, args);
                break;

            default:
                sendChat(sender, "\u00a7cUsage: " + getCommandUsage(sender));
        }
    }

    /**
     * Permission level 2 = operator.
     * Only ops can trigger or query backups.
     */
    @Override
    public int getRequiredPermissionLevel() {
        return 2;
    }

    private void handleStartAll(ICommandSender sender) {
        MinecraftServer server = MinecraftServer.getServer();
        if (!ForgeWorldSettings.areBackupsAllowed(server)) {
            sendChat(sender, "\u00a7c[McBackup] Backups are disabled for this hardcore world by config.");
            return;
        }

        if (!ForgeBackupConfig.load().backupEnabled) {
            sendChat(sender, "\u00a7c[McBackup] McBackup is disabled in config.");
            return;
        }

        if (ForgeBackupProcess.isOperationRunning()) {
            String label = ForgeBackupProcess.getRunningOperationLabel();
            sendChat(sender, "\u00a7e[McBackup] A " + (label != null ? label : "backup") + " operation is already in progress.");
            return;
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(sender, envIssue);
            return;
        }

        long now = System.currentTimeMillis();
        if (now > startAllConfirmUntilMs) {
            startAllConfirmUntilMs = now + START_ALL_CONFIRM_WINDOW_MS;
            sendChat(sender, "\u00a76[McBackup] This will back up every valid world under saves/ once.");
            for (String warning : ForgeBackupProcess.getAllWorldBackupSpaceWarnings(server)) {
                sendChat(sender, "\u00a7e[McBackup] " + warning);
            }
            sendChat(sender, "\u00a76[McBackup] Run /mcbackup start all again within 60s to proceed.");
            return;
        }

        startAllConfirmUntilMs = 0L;
        if (!ForgeBackupProcess.startAllWorldBackups(server, "Manual backup")) {
            sendChat(sender, "\u00a7e[McBackup] Could not start the all-world backup because another operation is already in progress.");
            return;
        }

        sendChat(sender, "\u00a7a[McBackup] Starting all-world backup...");
    }

    private void handleStartEnvironment(ICommandSender sender) {
        MinecraftServer server = MinecraftServer.getServer();
        if (!ForgeWorldSettings.areBackupsAllowed(server)) {
            sendChat(sender, "\u00a7c[McBackup] Backups are disabled for this hardcore world by config.");
            return;
        }

        if (!ForgeBackupConfig.load().backupEnabled) {
            sendChat(sender, "\u00a7c[McBackup] McBackup is disabled in config.");
            return;
        }

        if (ForgeBackupProcess.isOperationRunning()) {
            String label = ForgeBackupProcess.getRunningOperationLabel();
            sendChat(sender, "\u00a7e[McBackup] A " + (label != null ? label : "backup") + " operation is already in progress.");
            return;
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(sender, envIssue);
            return;
        }

        for (String warning : ForgeBackupProcess.getEnvironmentBackupSpaceWarnings(server)) {
            sendChat(sender, "\u00a7e[McBackup] " + warning);
        }

        if (!ForgeBackupProcess.startEnvironmentBackup(server, "Manual environment backup")) {
            sendChat(sender, "\u00a7e[McBackup] Could not start the environment backup because another operation is already in progress.");
            return;
        }

        sendChat(sender, "\u00a7a[McBackup] Starting environment backup...");
    }

    private void handleSetup(ICommandSender sender) {
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        if (!cfg.autoSetupVenv && !cfg.autoCloneRepo) {
            sendChat(sender, "\u00a7e[McBackup] Automatic setup is disabled in config. Enable autoSetupVenv or autoCloneRepo first.");
            return;
        }

        if (setupRunning) {
            sendChat(sender, "\u00a7e[McBackup] Setup is already running.");
            return;
        }

        String issue = ForgeBackupProcess.getEnvironmentIssue();
        if (issue == null) {
            sendChat(sender, "\u00a7a[McBackup] Setup already complete. Environment is ready.");
            return;
        }

        long now = System.currentTimeMillis();
        if (now > setupConfirmUntilMs) {
            setupConfirmUntilMs = now + 60000;
            sendChat(sender, "\u00a76[McBackup] Setup will run external commands (git clone, python -m venv, pip install).");
            sendChat(sender, "\u00a76[McBackup] Run /mcbackup setup again within 60s to proceed.");
            return;
        }

        setupConfirmUntilMs = 0L;
        setupRunning = true;
        sendChat(sender, "\u00a7a[McBackup] Starting setup in background...");

        new Thread(() -> {
            try {
                ForgeBackupProcess.setupEnvironment();
                sendChat(sender, "\u00a7a[McBackup] Setup complete. Prerequisites are ready.");
            } catch (Exception e) {
                McBackupMod.LOGGER.error("McBackup setup failed", e);
                sendChat(sender, "\u00a7c[McBackup] Setup failed: " + e.getMessage());
            } finally {
                setupRunning = false;
            }
        }, "McBackup-SetupTask").start();
    }

    private void handleSchedule(ICommandSender sender, String[] args) {
        MinecraftServer server = MinecraftServer.getServer();
        if (args.length < 2) {
            sendChat(sender, ForgeBackupScheduler.describeSchedule(server));
            return;
        }

        if ("off".equalsIgnoreCase(args[1])) {
            if (ForgeBackupScheduler.clearSchedule(server)) {
                sendChat(sender, "\u00a7a[McBackup] Scheduled backups disabled.");
            } else {
                sendChat(sender, "\u00a7e[McBackup] Scheduled backups were already disabled.");
            }
            return;
        }

        int hours;
        try {
            hours = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            sendChat(sender, "\u00a7c[McBackup] Schedule hours must be a non-negative integer.");
            return;
        }

        int minutes = 0;
        if (args.length >= 3) {
            try {
                minutes = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                sendChat(sender, "\u00a7c[McBackup] Schedule minutes must be an integer between 0 and 59.");
                return;
            }
        }

        if (hours < 0 || minutes < 0 || minutes > 59 || (hours == 0 && minutes == 0)) {
            sendChat(sender, "\u00a7c[McBackup] Schedule interval must be at least 1 in-game minute, with minutes between 0 and 59.");
            return;
        }

        Integer previous = ForgeBackupScheduler.setSchedule(server, hours, minutes);
        if (previous != null) {
            sendChat(sender, "\u00a7e[McBackup] Overwriting existing schedule of every " + ForgeBackupScheduler.formatScheduleInterval(previous.intValue()) + " in-game.");
        }
        sendChat(sender, ForgeBackupScheduler.describeSchedule(server));
    }

    private void handlePrune(ICommandSender sender, String[] args) {
        if (args.length < 3 || !"orphaned".equalsIgnoreCase(args[1])) {
            sendChat(sender, "\u00a7c[McBackup] Usage: /mcbackup prune orphaned <tempcopies|all>");
            return;
        }

        if (ForgeBackupProcess.isRunning()) {
            sendChat(sender, "\u00a7e[McBackup] Cannot prune orphaned artifacts while a backup is in progress.");
            return;
        }

        String target = args[2].toLowerCase();
        final boolean includeAll;
        if ("tempcopies".equals(target)) {
            includeAll = false;
        } else if ("all".equals(target)) {
            includeAll = true;
        } else {
            sendChat(sender, "\u00a7c[McBackup] Usage: /mcbackup prune orphaned <tempcopies|all>");
            return;
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(sender, envIssue);
            return;
        }

        sendChat(
            sender,
            includeAll
                ? "\u00a7a[McBackup] Pruning orphaned artifacts in background..."
                : "\u00a7a[McBackup] Pruning orphaned temp copies in background..."
        );

        new Thread(() -> {
            try {
                List<String> lines = ForgeBackupProcess.pruneOrphanedArtifacts(MinecraftServer.getServer(), includeAll);
                if (lines.isEmpty()) {
                    sendChat(sender, "\u00a7a[McBackup] Prune completed.");
                    return;
                }
                for (String line : lines) {
                    sendChat(sender, "\u00a7a[McBackup] " + line);
                }
            } catch (Exception e) {
                McBackupMod.LOGGER.error("McBackup prune failed", e);
                sendChat(sender, "\u00a7c[McBackup] Prune failed: " + e.getMessage());
            }
        }, includeAll ? "McBackup-PruneAllTask" : "McBackup-PruneTempcopiesTask").start();
    }

    private void handleList(ICommandSender sender, String[] args) {
        boolean environment = false;
        int page = 1;

        if (args.length >= 2) {
            if ("environment".equalsIgnoreCase(args[1]) || "environments".equalsIgnoreCase(args[1])
                || "env".equalsIgnoreCase(args[1]) || "envs".equalsIgnoreCase(args[1])) {
                environment = true;
                if (args.length >= 3) {
                    page = parsePositivePage(sender, args[2]);
                    if (page < 1) {
                        return;
                    }
                }
            } else {
                page = parsePositivePage(sender, args[1]);
                if (page < 1) {
                    return;
                }
            }
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(sender, envIssue);
            return;
        }

        try {
            List<ForgeBackupProcess.SnapshotListEntry> snapshots = ForgeBackupProcess.listSnapshots(MinecraftServer.getServer(), environment);
            if (snapshots.isEmpty()) {
                sendChat(sender, environment ? "\u00a7e[McBackup] No environment backups found." : "\u00a7e[McBackup] No world backups found.");
                return;
            }

            int totalPages = Math.max(1, (snapshots.size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE);
            page = Math.max(1, Math.min(page, totalPages));
            int startIndex = (page - 1) * LIST_PAGE_SIZE;
            int endIndex = Math.min(snapshots.size(), startIndex + LIST_PAGE_SIZE);

            sendChat(sender, String.format("\u00a76[McBackup] Page %d of %d", page, totalPages));
            sendChat(sender, String.format("\u00a7e%-12s %-10s %7s  %s", "Date", "Time", "Version", "Name"));
            for (int index = startIndex; index < endIndex; index++) {
                ForgeBackupProcess.SnapshotListEntry entry = snapshots.get(index);
                String[] timestampParts = splitTimestamp(entry.createdAt);
                sendChat(sender, String.format("\u00a7a%-12s %-10s %7d  %s", timestampParts[0], timestampParts[1], entry.version, displaySnapshotName(entry.name)));
            }
        } catch (Exception e) {
            McBackupMod.LOGGER.error("Failed to list snapshots", e);
            sendChat(sender, "\u00a7c[McBackup] Failed to list backups: " + e.getMessage());
        }
    }

    private void handleRestore(ICommandSender sender, String[] args) {
        MinecraftServer server = MinecraftServer.getServer();
        if (args.length >= 2 && "confirm".equalsIgnoreCase(args[1])) {
            confirmRestore(sender, server);
            return;
        }

        if (args.length >= 2 && "help".equalsIgnoreCase(args[1])) {
            int page = 1;
            if (args.length >= 3) {
                page = parsePositivePage(sender, args[2]);
                if (page < 1) {
                    return;
                }
            }
            sendRestoreHelp(sender, page);
            return;
        }

        if (args.length >= 2 && ("environment".equalsIgnoreCase(args[1]) || "env".equalsIgnoreCase(args[1]))) {
            if (args.length < 3) {
                sendChat(sender, "\u00a7c[McBackup] Usage: /mcbackup restore environment <environment snapshot version>");
                return;
            }
            int environmentSnapshotVersion = parseSnapshotVersion(sender, args[2]);
            if (environmentSnapshotVersion < 0) {
                return;
            }
            prepareRestoreRequest(sender, null, Integer.valueOf(environmentSnapshotVersion));
            return;
        }

        if (args.length < 2) {
            sendChat(sender, "\u00a7c[McBackup] Usage: /mcbackup restore <world snapshot version> [environment snapshot version]");
            return;
        }

        if (!ForgeWorldSettings.areBackupsAllowed(server)) {
            sendChat(sender, "\u00a7c[McBackup] Backups are disabled for this hardcore world by config.");
            return;
        }

        if (ForgeBackupProcess.isOperationRunning()) {
            String label = ForgeBackupProcess.getRunningOperationLabel();
            sendChat(sender, "\u00a7e[McBackup] A " + (label != null ? label : "backup") + " operation is already in progress.");
            return;
        }

        int snapshotVersion = parseSnapshotVersion(sender, args[1]);
        if (snapshotVersion < 0) {
            return;
        }

        Integer environmentSnapshotVersion = null;
        if (args.length >= 3) {
            int parsedEnvVersion = parseSnapshotVersion(sender, args[2]);
            if (parsedEnvVersion < 0) {
                return;
            }
            environmentSnapshotVersion = Integer.valueOf(parsedEnvVersion);
        }

        prepareRestoreRequest(sender, Integer.valueOf(snapshotVersion), environmentSnapshotVersion);
    }

    private void prepareRestoreRequest(ICommandSender sender, Integer snapshotVersion, Integer environmentSnapshotVersion) {
        MinecraftServer server = MinecraftServer.getServer();

        if (!ForgeWorldSettings.areBackupsAllowed(server)) {
            sendChat(sender, "\u00a7c[McBackup] Backups are disabled for this hardcore world by config.");
            return;
        }

        if (ForgeBackupProcess.isOperationRunning()) {
            String label = ForgeBackupProcess.getRunningOperationLabel();
            sendChat(sender, "\u00a7e[McBackup] A " + (label != null ? label : "backup") + " operation is already in progress.");
            return;
        }

        String envIssue = ForgeBackupProcess.getEnvironmentIssue();
        if (envIssue != null) {
            sendEnvironmentIssueMessages(sender, envIssue);
            return;
        }

        pendingRestoreRequest = new PendingRestoreRequest(snapshotVersion, environmentSnapshotVersion, sender.getCommandSenderName(), System.currentTimeMillis() + RESTORE_CONFIRM_WINDOW_MS);
        if (snapshotVersion != null) {
            sendChat(sender, "\u00a76[McBackup] Restore requested for world snapshot #" + snapshotVersion + ".");
            if (environmentSnapshotVersion != null) {
                sendChat(sender, "\u00a76[McBackup] Environment snapshot #" + environmentSnapshotVersion + " will also be restored.");
            }
        } else {
            sendChat(sender, "\u00a76[McBackup] Restore requested for environment snapshot #" + environmentSnapshotVersion + ".");
        }
        sendChat(sender, "\u00a76[McBackup] To start a restore, read the instructions by running '/mcbackup restore help (page)'.");
        sendChat(sender, "\u00a76[McBackup] Run /mcbackup restore confirm within 10m to begin.");
    }

    private void confirmRestore(ICommandSender sender, MinecraftServer server) {
        PendingRestoreRequest request = pendingRestoreRequest;
        if (request == null || System.currentTimeMillis() > request.expiresAtMs) {
            pendingRestoreRequest = null;
            sendChat(sender, "\u00a7e[McBackup] No pending restore confirmation is active. Run /mcbackup restore <snapshot> first.");
            return;
        }

        if (ForgeBackupProcess.isOperationRunning()) {
            String label = ForgeBackupProcess.getRunningOperationLabel();
            sendChat(sender, "\u00a7e[McBackup] A " + (label != null ? label : "backup") + " operation is already in progress.");
            return;
        }

        pendingRestoreRequest = null;
        boolean started = request.snapshotVersion != null
            ? ForgeBackupProcess.startRestore(server, request.snapshotVersion.intValue(), request.environmentSnapshotVersion)
            : ForgeBackupProcess.startEnvironmentRestore(server, request.environmentSnapshotVersion.intValue());
        if (!started) {
            sendChat(sender, "\u00a7e[McBackup] Could not start the restore because another operation is already in progress.");
            return;
        }

        sendChat(
            sender,
            request.snapshotVersion != null
                ? (request.environmentSnapshotVersion != null
                    ? "\u00a7a[McBackup] Starting restore of world snapshot #" + request.snapshotVersion + " and environment snapshot #" + request.environmentSnapshotVersion + "..."
                    : "\u00a7a[McBackup] Starting restore of world snapshot #" + request.snapshotVersion + "...")
                : "\u00a7a[McBackup] Starting restore of environment snapshot #" + request.environmentSnapshotVersion + "..."
        );
    }

    private void sendRestoreHelp(ICommandSender sender, int requestedPage) {
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        java.util.ArrayList<String> lines = new java.util.ArrayList<String>();
        lines.add("Syntax:");
        lines.add("/mcbackup restore <world snapshot> [environment snapshot]");
        lines.add("/mcbackup restore environment <environment snapshot>");
        lines.add("/mcbackup restore confirm");
        lines.add("/mcbackup restore help <page>");
        lines.add("A restore always runs a pre-restore backup of the current world and environment first.");
        lines.add("Run /mcbackup restore confirm within 10m after requesting a restore.");
        lines.add("Environment restores finish only after the current Minecraft process exits.");
        lines.add("Environment-only restores keep the current world selected and preserve worlds under saves/ through the swap.");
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

        sendChat(sender, "\u00a76[McBackup] Restore help page " + page + " of " + totalPages);
        for (int index = startIndex; index < endIndex; index++) {
            sendChat(sender, "\u00a7e[McBackup] " + lines.get(index));
        }
    }

    /** Snapshot numbers start at 0. Returns -1 (after telling the sender) if invalid. */
    private int parseSnapshotVersion(ICommandSender sender, String rawValue) {
        try {
            int value = Integer.parseInt(rawValue);
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException ignored) {
        }
        sendChat(sender, "\u00a7c[McBackup] Snapshot number must be 0 or greater.");
        return -1;
    }

    private int parsePositivePage(ICommandSender sender, String rawValue) {
        try {
            int value = Integer.parseInt(rawValue);
            if (value < 1) {
                sendChat(sender, "\u00a7c[McBackup] Value must be a positive integer.");
                return -1;
            }
            return value;
        } catch (NumberFormatException e) {
            sendChat(sender, "\u00a7c[McBackup] Value must be a positive integer.");
            return -1;
        }
    }

    private String[] splitTimestamp(String createdAt) {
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

    private void sendChat(ICommandSender sender, String message) {
        sender.addChatMessage(McBackupMod.formatChatMessage(message));
    }

    private String formatDuration(long durationMs) {
        long totalSeconds = Math.max(0L, durationMs / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;

        if (hours > 0L) {
            if (minutes > 0L) {
                return hours + "h " + minutes + "m";
            }
            return hours + "h " + seconds + "s";
        }
        if (minutes > 0L) {
            if (seconds > 0L) {
                return minutes + "m " + seconds + "s";
            }
            return minutes + "m";
        }
        return seconds + "s";
    }

    private String displaySnapshotName(String name) {
        return name == null || name.trim().isEmpty() ? "-" : name;
    }

    private void sendEnvironmentIssueMessages(ICommandSender sender, String envIssue) {
        sendChat(sender, "\u00a7e[McBackup] Prerequisites not ready: " + envIssue);
        ForgeBackupConfig cfg = ForgeBackupConfig.load();
        if (cfg.autoSetupVenv || cfg.autoCloneRepo) {
            sendChat(sender, "\u00a7e[McBackup] Run /mcbackup setup twice to initialize prerequisites.");
        } else {
            sendChat(sender, "\u00a7e[McBackup] Enable autoSetupVenv/autoCloneRepo or configure pythonPath/projectRoot.");
        }
    }

}
