package com.example.mcbackup;

import com.example.mcbackup.compat.ChatCompat;
import com.example.mcbackup.compat.PermissionCompat;
import com.example.mcbackup.platform.CommandSender;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.concurrent.CompletableFuture;

/** Registers /mcbackup with Brigadier; the command itself is {@link McBackupCommands}. */
public final class FabricCommands {
    private FabricCommands() {
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(CommandManager.literal("mcbackup")
            .requires(source -> McBackupCommands.canUse(platform(source), sender(source)))
            .executes(context -> run(context.getSource(), ""))
            .then(CommandManager.argument("arguments", StringArgumentType.greedyString())
                .suggests((context, builder) -> suggest(builder))
                .executes(context -> run(context.getSource(), StringArgumentType.getString(context, "arguments")))));
    }

    private static int run(ServerCommandSource source, String arguments) {
        String trimmed = arguments.trim();
        return McBackupCommands.execute(platform(source), sender(source), trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+"));
    }

    private static CompletableFuture<Suggestions> suggest(SuggestionsBuilder builder) {
        String remaining = builder.getRemaining();
        int lastSpace = remaining.lastIndexOf(' ');
        SuggestionsBuilder offset = builder.createOffset(builder.getStart() + lastSpace + 1);
        for (String option : McBackupCommands.complete(remaining.split(" ", -1))) {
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
            public boolean isOperator() {
                // Operators only (vanilla default op level 4); fails closed.
                return PermissionCompat.hasPermissionLevel(source, 4);
            }

            @Override
            public boolean isPlayer() {
                return source.getEntity() instanceof ServerPlayerEntity;
            }

            @Override
            public String name() {
                return source.getName();
            }
        };
    }
}
