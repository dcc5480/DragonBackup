package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.LiteralText;

/** Chat and command-source calls for Minecraft 1.14.4–1.15 (see build.gradle for the version rule). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayerEntity player, String message) {
        player.addChatMessage(new LiteralText(message), false);
    }

    public static void sendToSource(ServerCommandSource source, String message) {
        source.sendFeedback(new LiteralText(message), false);
    }

    public static MinecraftServer server(ServerCommandSource source) {
        return source.getMinecraftServer();
    }
}
