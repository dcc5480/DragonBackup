package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;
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

    static CommandSender sender(final ICommandSender sender) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                sender.addChatMessage(DragonBackupMod.formatChatMessage(message));
            }

            @Override
            public boolean sendActionBar(String message) {
                if (!(sender instanceof EntityPlayerMP)) {
                    return false;
                }
                VersionCalls.actionBar((EntityPlayerMP) sender, message);
                return true;
            }

            @Override
            public Position position() {
                if (!(sender instanceof EntityPlayerMP)) {
                    return null;
                }
                EntityPlayerMP player = (EntityPlayerMP) sender;
                return new Position((int) Math.floor(player.posX), (int) Math.floor(player.posY), (int) Math.floor(player.posZ),
                    Position.dimensionWord(player.dimension));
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
            public boolean isConsole() {
                return !(sender instanceof net.minecraft.entity.Entity) && sender.canCommandSenderUseCommand(4, "dragonbackup");
            }

            @Override
            public int permissionLevel() {
                for (int level = 4; level > 0; level--) {
                    if (sender.canCommandSenderUseCommand(level, "dragonbackup")) {
                        return level;
                    }
                }
                return 0;
            }

            @Override
            public String uuid() {
                return sender instanceof EntityPlayerMP ? ((EntityPlayerMP) sender).getUniqueID().toString() : null;
            }

            @Override
            public void refreshCommands() {
                // Clients before Minecraft 1.13 do not keep a list of commands.
            }

            @Override
            public void disconnect(String reason) {
                if (sender instanceof EntityPlayerMP) {
                    VersionCalls.disconnect((EntityPlayerMP) sender, reason);
                }
            }

            @Override
            public String name() {
                return sender.getName();
            }
        };
    }
}
