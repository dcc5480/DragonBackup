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
    public String getCommandName() {
        return "mcbackup";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/mcbackup <start|status>";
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
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7a[McBackup] Starting backup\u2026"));
                    ForgeBackupProcess.startBackup(MinecraftServer.getServer());
                }
                break;

            case "status":
                if (ForgeBackupProcess.isRunning()) {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7e[McBackup] Backup is currently running."));
                } else {
                    sender.addChatMessage(new ChatComponentText(
                        "\u00a7a[McBackup] No backup in progress."));
                }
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
}
