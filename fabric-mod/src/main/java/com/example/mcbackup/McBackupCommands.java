package com.example.mcbackup;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

public class McBackupCommands {
    /**
     * Register the /mcbackup command and subcommands.
     */
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        LiteralArgumentBuilder<ServerCommandSource> rootCommand = CommandManager
            .literal("mcbackup")
            .requires(McBackupCommands::hasOpPermission); // Ops only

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
        MinecraftServer server = resolveServer(source);
        if (server == null) {
            sendSourceMessage(source, "§cFailed to resolve server instance");
            return 0;
        }

        if (!McBackupConfig.isEnabled()) {
            sendSourceMessage(source, "§cMcBackup is disabled in config");
            return 0;
        }

        if (BackupProcess.isBackupRunning()) {
            sendSourceMessage(source, "§cA backup is already in progress");
            return 0;
        }

        sendSourceMessage(source, "§aStarting backup...");
        McBackupMod.LOGGER.info("Backup triggered by: {}", source.getName());

        // Start backup asynchronously
        BackupProcess.startBackup(server);

        return 1;
    }

    private static int showStatus(ServerCommandSource source) {
        if (BackupProcess.isBackupRunning()) {
            sendSourceMessage(source, "§aBackup in progress...");
        } else {
            sendSourceMessage(source, "§eNo backup currently running");
        }
        return 1;
    }

    private static boolean hasOpPermission(ServerCommandSource source) {
        // 1.20.x: hasPermissionLevel(int)
        // 1.21.x: hasPermissionLevel(int) renamed/removed in some mappings; fall back to hasPermissionLevel(?) lookup.
        try {
            Method m = source.getClass().getMethod("hasPermissionLevel", int.class);
            Object result = m.invoke(source, 4);
            return result instanceof Boolean && (Boolean) result;
        } catch (Exception ignored) {
        }

        // Conservative fallback: allow console / server command source, deny unknown player sources.
        try {
            Method isExecutedByPlayer = source.getClass().getMethod("isExecutedByPlayer");
            Object result = isExecutedByPlayer.invoke(source);
            if (result instanceof Boolean) {
                return !((Boolean) result);
            }
        } catch (Exception ignored) {
        }

        return true;
    }

    private static void sendSourceMessage(ServerCommandSource source, String message) {
        Object text = createTextObject(message);
        if (text == null) {
            McBackupMod.LOGGER.info("[McBackup] {}", message);
            return;
        }

        // Prefer sendMessage(Text) where present.
        for (Method m : source.getClass().getMethods()) {
            if (m.getName().equals("sendMessage") && m.getParameterCount() == 1) {
                try {
                    m.invoke(source, text);
                    return;
                } catch (Exception ignored) {
                }
            }
        }

        // Legacy fallback: sendFeedback(Text, boolean broadcastToOps)
        for (Method m : source.getClass().getMethods()) {
            if (m.getName().equals("sendFeedback") && m.getParameterCount() == 2) {
                Class<?>[] p = m.getParameterTypes();
                if (p[1] == boolean.class) {
                    try {
                        m.invoke(source, text, false);
                        return;
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        McBackupMod.LOGGER.info("[McBackup] {}", message);
    }

    private static Object createTextObject(String message) {
        try {
            // Modern API: Text.literal(String)
            Class<?> textClass = Class.forName("net.minecraft.text.Text");
            try {
                Method literal = textClass.getMethod("literal", String.class);
                return literal.invoke(null, message);
            } catch (NoSuchMethodException ignored) {
            }

            // Older variant: Text.of(String)
            try {
                Method of = textClass.getMethod("of", String.class);
                return of.invoke(null, message);
            } catch (NoSuchMethodException ignored) {
            }
        } catch (Exception ignored) {
        }

        try {
            // Legacy API: new LiteralText(String)
            Class<?> literalTextClass = Class.forName("net.minecraft.text.LiteralText");
            Constructor<?> ctor = literalTextClass.getConstructor(String.class);
            return ctor.newInstance(message);
        } catch (Exception ignored) {
        }

        return null;
    }

    private static MinecraftServer resolveServer(ServerCommandSource source) {
        try {
            Method getServer = source.getClass().getMethod("getServer");
            Object result = getServer.invoke(source);
            if (result instanceof MinecraftServer) {
                return (MinecraftServer) result;
            }
        } catch (Exception ignored) {
        }

        try {
            Method getMinecraftServer = source.getClass().getMethod("getMinecraftServer");
            Object result = getMinecraftServer.invoke(source);
            if (result instanceof MinecraftServer) {
                return (MinecraftServer) result;
            }
        } catch (Exception ignored) {
        }

        return null;
    }
}
