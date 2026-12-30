package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.compat.ArgumentCompat;
import io.github.dcc5480.dragonbackup.compat.ChatCompat;
import io.github.dcc5480.dragonbackup.compat.PermissionCompat;
import io.github.dcc5480.dragonbackup.platform.CommandSender;
import io.github.dcc5480.dragonbackup.platform.Position;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;

/** Registers /dragonbackup (alias /dbackup) with Brigadier; the command itself is {@link DragonBackupCommands}. */
public final class NeoForgeCommands {
    private NeoForgeCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        for (String name : DragonBackupCommands.NAMES) {
            dispatcher.register(Commands.literal(name)
                .requires(PermissionCompat.requirement(source -> DragonBackupCommands.canUse(platform(source), sender(source)),
                    hasOpLevel -> DragonBackupCommands.offered(
                        NeoForgeServerPlatform.of(net.neoforged.neoforge.server.ServerLifecycleHooks.getCurrentServer()), hasOpLevel)))
                .executes(context -> run(context.getSource(), ""))
                .then(Commands.argument("arguments", ArgumentCompat.restOfLine())
                    .suggests(ArgumentCompat.suggestions(NeoForgeCommands::suggest))
                    .executes(context -> run(context.getSource(), StringArgumentType.getString(context, "arguments")))));
        }
    }

    private static int run(CommandSourceStack source, String arguments) {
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

    private static NeoForgeServerPlatform platform(CommandSourceStack source) {
        return NeoForgeServerPlatform.of(ChatCompat.server(source));
    }

    static CommandSender sender(CommandSourceStack source) {
        return new CommandSender() {
            @Override
            public void sendMessage(String message) {
                ChatCompat.sendToSource(source, message);
            }

            @Override
            public boolean sendActionBar(String message) {
                if (!(source.getEntity() instanceof ServerPlayer)) {
                    return false;
                }
                ChatCompat.sendActionBar((ServerPlayer) source.getEntity(), message);
                return true;
            }

            @Override
            public Position position() {
                if (!(source.getEntity() instanceof ServerPlayer)) {
                    return null;
                }
                return io.github.dcc5480.dragonbackup.compat.VersionCompat.position(source);
            }

            @Override
            public boolean isPlayer() {
                return source.getEntity() instanceof ServerPlayer;
            }

            @Override
            public boolean isWorldHost() {
                return source.getEntity() instanceof ServerPlayer
                    && DragonBackupCommands.isLocalConnection(((ServerPlayer) source.getEntity()).getIpAddress());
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
                return source.getEntity() instanceof ServerPlayer ? source.getEntity().getUUID().toString() : null;
            }

            @Override
            public void refreshCommands() {
                if (source.getEntity() instanceof ServerPlayer) {
                    ChatCompat.server(source).getCommands().sendCommands((ServerPlayer) source.getEntity());
                }
            }

            @Override
            public void disconnect(String reason) {
                if (source.getEntity() instanceof ServerPlayer) {
                    ((ServerPlayer) source.getEntity()).connection.disconnect(ChatCompat.literal(reason));
                }
            }

            @Override
            public String name() {
                return source.getTextName();
            }
        };
    }
}
