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
    private static volatile long setupConfirmUntilMs = 0L;
    private static volatile boolean setupRunning = false;


    @Override
    public String getCommandName() {
        return "mcbackup";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/mcbackup <start|status|setup|schedule>";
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
                if (ForgeBackupProcess.isRunning()) {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7e[McBackup] A backup is already in progress."));
                } else {
                    String envIssue = ForgeBackupProcess.getEnvironmentIssue();
                    if (envIssue != null) {
                        sender.addChatMessage(new ChatComponentText(
                            "\u00a7e[McBackup] Prerequisites not ready: " + envIssue));
                        sender.addChatMessage(new ChatComponentText(
                            "\u00a7e[McBackup] Run /mcbackup setup twice to initialize prerequisites."));
                        return;
                    }
                    for (String warning : ForgeBackupProcess.getBackupSpaceWarnings(MinecraftServer.getServer())) {
                        sender.addChatMessage(new ChatComponentText("\u00a7e[McBackup] " + warning));
                    }
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7a[McBackup] Starting backup\u2026"));
                    ForgeBackupProcess.startBackup(MinecraftServer.getServer());
                }
                break;

            case "status":
                if (ForgeBackupProcess.isRunning()) {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7e[McBackup] Backup is currently running."));
                    long runningFor = ForgeBackupProcess.getRunningBackupDurationMillis();
                    if (runningFor >= 0L) {
                        sender.addChatMessage(new ChatComponentText(
                            "\u00a7a[McBackup] Running for: " + formatDuration(runningFor)));
                    }
                } else if (setupRunning) {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7e[McBackup] Setup is currently running."));
                } else {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7a[McBackup] No backup in progress."));
                    String envIssue = ForgeBackupProcess.getEnvironmentIssue();
                    if (envIssue != null) {
                        sender.addChatMessage(new ChatComponentText(
                            "\u00a7e[McBackup] Prerequisites not ready: " + envIssue));
                    }
                }
                long sinceLastBackup = ForgeBackupProcess.getTimeSinceLastSuccessfulBackupMillis();
                if (sinceLastBackup >= 0L) {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7a[McBackup] Previous successful backup: " + formatDuration(sinceLastBackup) + " ago."));
                } else {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7e[McBackup] No successful backups completed since startup."));
                }
                sender.addChatMessage(new ChatComponentText(ForgeBackupScheduler.describeSchedule(MinecraftServer.getServer())));
                break;

            case "setup":
                handleSetup(sender);
                break;

            case "schedule":
                handleSchedule(sender, args);
                break;

            default:
                sender.addChatMessage(new ChatComponentText(
                    "\u00a7cUsage: " + getCommandUsage(sender)));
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
            sender.addChatMessage(new ChatComponentText(
                "\u00a7e[McBackup] Automatic setup is disabled in config. Enable autoSetupVenv or autoCloneRepo first."));
            return;
        }

        if (setupRunning) {
            sender.addChatMessage(new ChatComponentText("\u00a7e[McBackup] Setup is already running."));
            return;
        }

        String issue = ForgeBackupProcess.getEnvironmentIssue();
        if (issue == null) {
            sender.addChatMessage(new ChatComponentText("\u00a7a[McBackup] Setup already complete. Environment is ready."));
            return;
        }

        long now = System.currentTimeMillis();
        if (now > setupConfirmUntilMs) {
            setupConfirmUntilMs = now + 60000;
            sender.addChatMessage(new ChatComponentText(
                "\u00a76[McBackup] Setup will run external commands (git clone, python -m venv, pip install)."));
            sender.addChatMessage(new ChatComponentText(
                "\u00a76[McBackup] Run /mcbackup setup again within 60s to proceed."));
            return;
        }

        setupConfirmUntilMs = 0L;
        setupRunning = true;
        sender.addChatMessage(new ChatComponentText("\u00a7a[McBackup] Starting setup in background..."));

        new Thread(() -> {
            try {
                ForgeBackupProcess.setupEnvironment();
                sender.addChatMessage(new ChatComponentText("\u00a7a[McBackup] Setup complete. Prerequisites are ready."));
            } catch (Exception e) {
                McBackupMod.LOGGER.error("McBackup setup failed", e);
                sender.addChatMessage(new ChatComponentText("\u00a7c[McBackup] Setup failed: " + e.getMessage()));
            } finally {
                setupRunning = false;
            }
        }, "McBackup-SetupTask").start();
    }

    private void handleSchedule(ICommandSender sender, String[] args) {
        MinecraftServer server = MinecraftServer.getServer();
        if (args.length < 2) {
            sender.addChatMessage(new ChatComponentText(ForgeBackupScheduler.describeSchedule(server)));
            return;
        }

        if ("off".equalsIgnoreCase(args[1])) {
            if (ForgeBackupScheduler.clearSchedule()) {
                sender.addChatMessage(new ChatComponentText("\u00a7a[McBackup] Scheduled backups disabled."));
            } else {
                sender.addChatMessage(new ChatComponentText("\u00a7e[McBackup] Scheduled backups were already disabled."));
            }
            return;
        }

        int hours;
        try {
            hours = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            sender.addChatMessage(new ChatComponentText("\u00a7c[McBackup] Schedule interval must be a positive integer number of gameplay hours."));
            return;
        }

        if (hours < 1) {
            sender.addChatMessage(new ChatComponentText("\u00a7c[McBackup] Schedule interval must be at least 1 gameplay hour."));
            return;
        }

        Integer previous = ForgeBackupScheduler.setSchedule(server, hours);
        if (previous != null) {
            sender.addChatMessage(new ChatComponentText(
                "\u00a7e[McBackup] Overwriting existing schedule of every " + previous + " gameplay hour(s)."));
        }
        sender.addChatMessage(new ChatComponentText(ForgeBackupScheduler.describeSchedule(server)));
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
