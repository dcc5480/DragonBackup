package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;
import org.bukkit.command.Command;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.logging.Level;

/** Bukkit entry point; the backup logic is the shared mod code (mod-common). */
public class DragonBackupPlugin extends JavaPlugin {
    private BukkitServerPlatform platform;

    /**
     * Runs before the worlds load (onEnable runs after): a restore helper still swapping in a
     * restore (the server started again at once by a script) is waited for first, and a
     * swap cut short is finished (which needs the plugin's folder, for the engine).
     */
    @Override
    public void onLoad() {
        DragonBackupConfig.setModDirectory(getDataFolder().toPath());
        BackupProcess.waitForRestoreHelper(StoreLocation.gameDirectory(), true);
    }

    @Override
    public void onEnable() {
        Log.setSink(new Log.Sink() {
            @Override
            public void log(Log.Level level, String message, Throwable error) {
                getLogger().log(level == Log.Level.ERROR ? Level.SEVERE : level == Log.Level.WARN ? Level.WARNING : Level.INFO,
                        message, error);
            }
        });
        DragonBackupConfig.setModDirectory(getDataFolder().toPath());
        DragonBackupConfig.load();
        platform = new BukkitServerPlatform(this);

        PluginCommand command = getCommand("dragonbackup");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }
        getServer().getScheduler().runTaskTimer(this, new Runnable() {
            @Override
            public void run() {
                platform.tasks.runPending();
                BackupScheduler.onServerTick(platform);
            }
        }, 1L, 1L);
        BackupScheduler.setTickAvailable(true);
        // Runs on the first tick, once the server has finished starting.
        getServer().getScheduler().runTask(this, new Runnable() {
            @Override
            public void run() {
                BackupProcess.onServerStarted(platform);
            }
        });
    }

    @Override
    public void onDisable() {
        if (platform != null) {
            platform.tasks.close();
            // Plugins are disabled before the worlds are saved: a prepared restore is
            // swapped in by a helper once the server process has exited.
            BackupProcess.onDisabledBeforeWorldsSaved(platform);
        }
    }

    @Override
    public boolean onCommand(org.bukkit.command.CommandSender sender, Command command, String label, String[] args) {
        CommandSender wrapped = wrap(sender);
        if (!DragonBackupCommands.canUse(platform, wrapped)) {
            sender.sendMessage("§cYou do not have permission to use /dragonbackup.");
            return true;
        }
        DragonBackupCommands.execute(platform, wrapped, args);
        return true;
    }

    @Override
    public List<String> onTabComplete(org.bukkit.command.CommandSender sender, Command command, String alias, String[] args) {
        return DragonBackupCommands.canUse(platform, wrap(sender)) ? DragonBackupCommands.complete(args)
            : java.util.Collections.<String>emptyList();
    }

    /**
     * Shows a line above a player's hotbar: Player.Spigot.sendMessage(ChatMessageType.ACTION_BAR,
     * ...), which Spigot and Paper have had since 1.9. Called by reflection, since the plugin
     * compiles against the 1.8.8 API; false where the server has no such call. The line goes
     * as one text with its § codes in it: clients before 1.13 show an action bar's text
     * without its styles.
     */
    static boolean actionBar(Player player, String message) {
        try {
            if (actionBarSend == null) {
                ClassLoader loader = Player.class.getClassLoader();
                Class<?> type = Class.forName("net.md_5.bungee.api.ChatMessageType", true, loader);
                Class<?> text = Class.forName("net.md_5.bungee.api.chat.TextComponent", true, loader);
                Class<?> components = Class.forName("[Lnet.md_5.bungee.api.chat.BaseComponent;", true, loader);
                actionBarType = type.getField("ACTION_BAR").get(null);
                actionBarText = text.getConstructor(String.class);
                actionBarSend = Player.Spigot.class.getMethod("sendMessage", type, components);
            }
            Object line = java.lang.reflect.Array.newInstance(actionBarText.getDeclaringClass(), 1);
            java.lang.reflect.Array.set(line, 0, actionBarText.newInstance(message));
            actionBarSend.invoke(player.spigot(), actionBarType, line);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    private static volatile java.lang.reflect.Method actionBarSend;
    private static volatile java.lang.reflect.Constructor<?> actionBarText;
    private static volatile Object actionBarType;

    static CommandSender wrap(final org.bukkit.command.CommandSender sender) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                sender.sendMessage(message);
            }

            @Override
            public boolean sendActionBar(String message) {
                return sender instanceof Player && actionBar((Player) sender, message);
            }

            @Override
            public Position position() {
                if (!(sender instanceof Player)) {
                    return null;
                }
                org.bukkit.Location at = ((Player) sender).getLocation();
                org.bukkit.World world = at.getWorld();
                String dimension;
                switch (world.getEnvironment()) {
                    case NETHER:
                        dimension = "the_nether";
                        break;
                    case THE_END:
                        dimension = "the_end";
                        break;
                    case NORMAL:
                        dimension = "overworld";
                        break;
                    default:
                        dimension = world.getName();
                }
                return new Position(at.getBlockX(), at.getBlockY(), at.getBlockZ(), dimension);
            }

            @Override
            public boolean isPlayer() {
                return sender instanceof Player;
            }

            @Override
            public boolean isWorldHost() {
                return false;  // Bukkit servers are never singleplayer worlds
            }

            @Override
            public boolean isConsole() {
                return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
            }

            @Override
            public int permissionLevel() {
                return BukkitServerPlatform.permissionLevel(sender);
            }

            @Override
            public String uuid() {
                return sender instanceof Player ? ((Player) sender).getUniqueId().toString() : null;
            }

            @Override
            public void refreshCommands() {
                if (sender instanceof Player) {
                    try {
                        // Player.updateCommands: Bukkit 1.14+, newer than the API this compiles against.
                        sender.getClass().getMethod("updateCommands").invoke(sender);
                    } catch (ReflectiveOperationException | RuntimeException ignored) {
                        // older servers: the player sees the change after rejoining
                    }
                }
            }

            @Override
            public void disconnect(String reason) {
                if (sender instanceof Player) {
                    ((Player) sender).kickPlayer(reason);
                }
            }

            @Override
            public String name() {
                return sender.getName();
            }
        };
    }
}
