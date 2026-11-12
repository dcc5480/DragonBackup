package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.ChatCompat;
import io.github.dcc5480.dragonbackup.compat.PermissionCompat;
import io.github.dcc5480.dragonbackup.compat.PlayerCompat;
import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.concurrent.CompletableFuture;

/** Registers /dragonbackup (alias /dbackup) with Brigadier; the command itself is {@link DragonBackupCommands}. */
public final class FabricCommands {
    private FabricCommands() {
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        for (String name : DragonBackupCommands.NAMES) {
            dispatcher.register(CommandManager.literal(name)
                .requires(source -> DragonBackupCommands.canUse(platform(source), sender(source)))
                .executes(context -> run(context.getSource(), ""))
                .then(CommandManager.argument("arguments", StringArgumentType.greedyString())
                    .suggests((context, builder) -> suggest(builder))
                    .executes(context -> run(context.getSource(), StringArgumentType.getString(context, "arguments")))));
        }
    }

    private static int run(ServerCommandSource source, String arguments) {
        String trimmed = arguments.trim();
        return DragonBackupCommands.execute(platform(source), sender(source), trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+"));
    }

    private static CompletableFuture<Suggestions> suggest(SuggestionsBuilder builder) {
        String remaining = builder.getRemaining();
        int lastSpace = remaining.lastIndexOf(' ');
        SuggestionsBuilder offset = builder.createOffset(builder.getStart() + lastSpace + 1);
        for (String option : DragonBackupCommands.complete(remaining.split(" ", -1))) {
            offset.suggest(option);
        }
        return offset.buildFuture();
    }

    private static FabricServerPlatform platform(ServerCommandSource source) {
        return FabricServerPlatform.of(ChatCompat.server(source));
    }

    static CommandSender sender(ServerCommandSource source) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                ChatCompat.sendToSource(source, message);
            }

            @Override
            public boolean sendActionBar(String message) {
                if (!(source.getEntity() instanceof ServerPlayerEntity)) {
                    return false;
                }
                ChatCompat.sendActionBar((ServerPlayerEntity) source.getEntity(), message);
                return true;
            }

            @Override
            public Position position() {
                if (!(source.getEntity() instanceof ServerPlayerEntity)) {
                    return null;
                }
                net.minecraft.util.math.Vec3d at = source.getPosition();
                return new Position((int) Math.floor(at.x), (int) Math.floor(at.y), (int) Math.floor(at.z),
                    io.github.dcc5480.dragonbackup.compat.VersionCompat.dimension(source.getWorld()));
            }

            @Override
            public boolean isPlayer() {
                return source.getEntity() instanceof ServerPlayerEntity;
            }

            @Override
            public boolean isWorldHost() {
                return source.getEntity() instanceof ServerPlayerEntity
                    && DragonBackupCommands.isLocalConnection(PlayerCompat.ipAddress((ServerPlayerEntity) source.getEntity()));
            }

            @Override
            public boolean isConsole() {
                return source.getEntity() == null && PermissionCompat.hasPermissionLevel(source, 4);
            }

            @Override
            public int permissionLevel() {
                for (int level = 4; level > 0; level--) {
                    if (PermissionCompat.hasPermissionLevel(source, level)) {
                        return level;
                    }
                }
                return 0;
            }

            @Override
            public String uuid() {
                return source.getEntity() instanceof ServerPlayerEntity ? source.getEntity().getUuidAsString() : null;
            }

            @Override
            public void refreshCommands() {
                if (source.getEntity() instanceof ServerPlayerEntity) {
                    ChatCompat.server(source).getCommandManager().sendCommandTree((ServerPlayerEntity) source.getEntity());
                }
            }

            @Override
            public void disconnect(String reason) {
                if (source.getEntity() instanceof ServerPlayerEntity) {
                    FabricCommands.disconnect((ServerPlayerEntity) source.getEntity(), reason);
                }
            }

            @Override
            public String name() {
                return source.getName();
            }
        };
    }

    /**
     * Disconnects a player with a reason. 1.20.2 moved disconnect to the handler's new
     * superclass (intermediary class_8609.method_52396), which the 1.20.1 jar also runs:
     * there it is found by its intermediary name.
     */
    static void disconnect(ServerPlayerEntity player, String reason) {
        try {
            player.networkHandler.disconnect(ChatCompat.literal(reason));
        } catch (NoSuchMethodError v1202) {
            String name = net.fabricmc.loader.api.FabricLoader.getInstance().getMappingResolver()
                .mapMethodName("intermediary", "net.minecraft.class_8609", "method_52396", "(Lnet/minecraft/class_2561;)V");
            try {
                for (Class<?> c = player.networkHandler.getClass(); c != null; c = c.getSuperclass()) {
                    for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                        if (m.getName().equals(name) && m.getParameterCount() == 1) {
                            m.setAccessible(true);
                            m.invoke(player.networkHandler, ChatCompat.literal(reason));
                            return;
                        }
                    }
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Could not disconnect a player", e);
            }
            throw v1202;
        }
    }
}
