package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.BlockPos;

import java.util.Arrays;
import java.util.List;

/**
 * Registers /dragonbackup (alias /dbackup) with Forge 1.8.9, whose commands have the older
 * method names and no server argument; the command itself is {@link DragonBackupCommands}.
 */
public class BackupCommand extends CommandBase {
    @Override
    public String getCommandName() {
        return "dragonbackup";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/dragonbackup <start|status|list|restore|schedule|prune|help>";
    }

    @Override
    public List<String> getCommandAliases() {
        return Arrays.asList("dbackup");
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 4;
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return DragonBackupCommands.canUse(ForgeServerPlatform.of(MinecraftServer.getServer()), sender(sender));
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        DragonBackupCommands.execute(ForgeServerPlatform.of(MinecraftServer.getServer()), sender(sender), args);
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args, BlockPos targetPos) {
        return DragonBackupCommands.complete(args);
    }

    private CommandSender sender(final ICommandSender sender) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                sender.addChatMessage(DragonBackupMod.formatChatMessage(message));
            }

            @Override
            public boolean isOperator() {
                return sender.canCommandSenderUseCommand(4, "dragonbackup");
            }

            @Override
            public boolean isPlayer() {
                return sender instanceof EntityPlayerMP;
            }

            @Override
            public boolean isWorldHost() {
                // The player the integrated server records as its owner (null on servers).
                MinecraftServer server = MinecraftServer.getServer();
                return sender instanceof EntityPlayerMP && server != null && sender.getName().equals(server.getServerOwner());
            }

            @Override
            public boolean isGameMaster() {
                return sender.canCommandSenderUseCommand(2, "dragonbackup");
            }

            @Override
            public String name() {
                return sender.getName();
            }
        };
    }
}
