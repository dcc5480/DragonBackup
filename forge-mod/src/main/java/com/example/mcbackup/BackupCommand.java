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
        @Override
        public boolean canCommandSenderUseCommand(ICommandSender sender) {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && ForgeWorldSettings.isSingleplayerServer(server)) {
                return ForgeWorldSettings.areBackupsAllowed(server);
            }
            return super.canCommandSenderUseCommand(sender);
        }

    private static volatile long setupConfirmUntilMs = 0L;
    private static volatile boolean setupRunning = false;


    @Override
    public String getCommandName() {
        return "mcbackup";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/mcbackup <start|status|setup|schedule|prune>";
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
                if (!ForgeWorldSettings.areBackupsAllowed(MinecraftServer.getServer())) {
                    sendChat(sender, "\u00a7c[McBackup] Backups are disabled for this hardcore world by config.");
                    return;
                }
                if (ForgeBackupProcess.isRunning()) {
                    sendChat(sender, "\u00a7e[McBackup] A backup is already in progress.");
                } else {
                    String envIssue = ForgeBackupProcess.getEnvironmentIssue();
                    if (envIssue != null) {
                        sendChat(sender, "\u00a7e[McBackup] Prerequisites not ready: " + envIssue);
                        sendChat(sender, "\u00a7e[McBackup] Run /mcbackup setup twice to initialize prerequisites.");
                        return;
                    }
                    for (String warning : ForgeBackupProcess.getBackupSpaceWarnings(MinecraftServer.getServer())) {
                        sendChat(sender, "\u00a7e[McBackup] " + warning);
                    }
                    ForgeBackupProcess.startBackup(MinecraftServer.getServer());
                    if (ForgeWorldSettings.isSingleplayerServer(MinecraftServer.getServer())) {
                        ForgeBackupProcess.announceBackupStart(MinecraftServer.getServer());
                    } else {
                        sendChat(sender, "\u00a7a[McBackup] Starting backup...");
                    }
                }
                break;

            case "status":
                if (!ForgeWorldSettings.areBackupsAllowed(MinecraftServer.getServer())) {
                    sendChat(sender, "\u00a7e[McBackup] Backups are disabled for this hardcore world by config.");
                }
                if (ForgeBackupProcess.isRunning()) {
                    sendChat(sender, "\u00a7e[McBackup] Backup is currently running.");
                    long runningFor = ForgeBackupProcess.getRunningBackupDurationMillis();
                    if (runningFor >= 0L) {
                        sendChat(sender, "\u00a7a[McBackup] Running for: " + formatDuration(runningFor));
                    }
                } else if (setupRunning) {
                    sendChat(sender, "\u00a7e[McBackup] Setup is currently running.");
                } else {
                    sendChat(sender, "\u00a7a[McBackup] No backup in progress.");
                    String envIssue = ForgeBackupProcess.getEnvironmentIssue();
                    if (envIssue != null) {
                        sendChat(sender, "\u00a7e[McBackup] Prerequisites not ready: " + envIssue);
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
            sendChat(sender, "\u00a7c[McBackup] Schedule interval must be a positive integer number of in-game hours.");
            return;
        }

        if (hours < 1) {
            sendChat(sender, "\u00a7c[McBackup] Schedule interval must be at least 1 in-game hour.");
            return;
        }

        Integer previous = ForgeBackupScheduler.setSchedule(server, hours);
        if (previous != null) {
            sendChat(sender, "\u00a7e[McBackup] Overwriting existing schedule of every " + previous + "h in-game.");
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
            sendChat(sender, "\u00a7e[McBackup] Prerequisites not ready: " + envIssue);
            sendChat(sender, "\u00a7e[McBackup] Run /mcbackup setup twice to initialize prerequisites.");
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
}
