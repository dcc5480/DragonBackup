package com.example.mcbackup;

import com.example.mcbackup.platform.CommandSender;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;

import java.util.Arrays;
import java.util.List;

/** Registers /mcbackup (alias /backup) with Forge 1.12.2; the command itself is {@link McBackupCommands}. */
public class BackupCommand extends CommandBase {
    @Override
    public String getName() {
        return "mcbackup";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/mcbackup <start|status|list|restore|schedule|prune|help>";
    }

    @Override
    public List<String> getAliases() {
        return Arrays.asList("backup");
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 4;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return McBackupCommands.canUse(ForgeServerPlatform.of(server), sender(sender));
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
        McBackupCommands.execute(ForgeServerPlatform.of(server), sender(sender), args);
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, BlockPos targetPos) {
        return McBackupCommands.complete(args);
    }

    private CommandSender sender(final ICommandSender sender) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                sender.sendMessage(McBackupMod.formatChatMessage(message));
            }

            @Override
            public boolean isOperator() {
                return sender.canUseCommand(4, "mcbackup");
            }

            @Override
            public boolean isPlayer() {
                return sender instanceof EntityPlayerMP;
            }

            @Override
            public String name() {
                return sender.getName();
            }
        };
    }
}
