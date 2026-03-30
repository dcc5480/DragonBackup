package com.example.mcbackup;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;

public class McBackupCommands {
    /**
     * Register the /mcbackup command and subcommands.
     */
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        LiteralArgumentBuilder<ServerCommandSource> rootCommand = CommandManager
            .literal("mcbackup")
            .requires(source -> source.hasPermissionLevel(4)); // Ops only

        // /mcbackup start - Start a backup
        rootCommand.then(
            CommandManager.literal("start")
                .executes(context -> startBackup(context.getSource()))
        );

        // /mcbackup status - Show backup status
        rootCommand.then(
            CommandManager.literal("status")
                .executes(context -> showStatus(context.getSource()))
        );

        dispatcher.register(rootCommand);
    }

    private static int startBackup(ServerCommandSource source) {
        if (!McBackupConfig.isEnabled()) {
            source.sendMessage(Text.literal("§cMcBackup is disabled in config"));
            return 0;
        }

        if (BackupProcess.isBackupRunning()) {
            source.sendMessage(Text.literal("§cA backup is already in progress"));
            return 0;
        }

        source.sendMessage(Text.literal("§aStarting backup..."));
        McBackupMod.LOGGER.info("Backup triggered by: {}", source.getName());

        // Start backup asynchronously
        BackupProcess.startBackup(source.getServer());

        return 1;
    }

    private static int showStatus(ServerCommandSource source) {
        if (BackupProcess.isBackupRunning()) {
            source.sendMessage(Text.literal("§aBackup in progress..."));
        } else {
            source.sendMessage(Text.literal("§eNo backup currently running"));
        }
        return 1;
    }
}
