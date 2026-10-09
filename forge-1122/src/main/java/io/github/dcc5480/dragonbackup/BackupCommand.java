package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;

import java.util.Arrays;
import java.util.List;

/** Registers /dragonbackup (alias /dbackup) with Forge 1.12.2; the command itself is {@link DragonBackupCommands}. */
public class BackupCommand extends CommandBase {
    @Override
    public String getName() {
        return "dragonbackup";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/dragonbackup <start|status|list|restore|schedule|prune|help>";
    }

    @Override
    public List<String> getAliases() {
        return Arrays.asList("dbackup");
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 4;
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return DragonBackupCommands.canUse(ForgeServerPlatform.of(server), sender(sender));
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
        DragonBackupCommands.execute(ForgeServerPlatform.of(server), sender(sender), args);
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args, BlockPos targetPos) {
        return DragonBackupCommands.complete(args);
    }

    private CommandSender sender(final ICommandSender sender) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                sender.sendMessage(DragonBackupMod.formatChatMessage(message));
            }

            @Override
            public boolean isOperator() {
                return sender.canUseCommand(4, "dragonbackup");
            }

            @Override
            public boolean isPlayer() {
                return sender instanceof EntityPlayerMP;
            }

            @Override
            public boolean isWorldHost() {
                // The player the integrated server records as its owner (null on servers).
                MinecraftServer server = sender.getServer();
                return sender instanceof EntityPlayerMP && server != null && sender.getName().equals(server.getServerOwner());
            }

            @Override
            public boolean isGameMaster() {
                return sender.canUseCommand(2, "dragonbackup");
            }

            @Override
            public String name() {
                return sender.getName();
            }
        };
    }
}
