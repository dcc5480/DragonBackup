package com.example.mcbackup;

import com.example.mcbackup.platform.CommandSender;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommand;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import java.util.Arrays;
import java.util.List;

/** Registers /mcbackup (alias /backup); the command itself is {@link McBackupCommands}. */
public class BackupCommand extends CommandBase {
    @Override
    public String getCommandName() {
        return "mcbackup";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/mcbackup <start|status|list|restore|schedule|prune|help>";
    }

    @Override
    @SuppressWarnings("rawtypes")
    public List getCommandAliases() {
        return Arrays.asList("backup");
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 4;
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return McBackupCommands.canUse(ForgeServerPlatform.of(MinecraftServer.getServer()), sender(sender));
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        McBackupCommands.execute(ForgeServerPlatform.of(MinecraftServer.getServer()), sender(sender), args);
    }

    @Override
    @SuppressWarnings("rawtypes")
    public List addTabCompletionOptions(ICommandSender sender, String[] args) {
        return McBackupCommands.complete(args);
    }

    /** The mapped jars carry no generic signatures, so Comparable is raw here. */
    @Override
    public int compareTo(Object other) {
        return other instanceof ICommand ? compareTo((ICommand) other) : 0;
    }

    private CommandSender sender(final ICommandSender sender) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                Chat.send(sender, message);
            }

            @Override
            public boolean isOperator() {
                return sender.canCommandSenderUseCommand(4, "mcbackup");
            }

            @Override
            public boolean isPlayer() {
                return sender instanceof EntityPlayerMP;
            }

            @Override
            public String name() {
                return sender.getCommandSenderName();
            }
        };
    }
}
