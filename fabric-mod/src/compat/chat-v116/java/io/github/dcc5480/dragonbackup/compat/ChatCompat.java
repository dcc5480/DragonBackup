package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.LiteralText;

/** Chat and command-source calls for Minecraft 1.16 (see build.gradle for the version rule). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Plain text, as the game's screens and messages take it. */
    public static LiteralText literal(String message) {
        return new LiteralText(message);
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayerEntity player, String message) {
        player.sendMessage(new LiteralText(message), false);
    }

    /** Shows a line above the player's hotbar (the action bar). */
    public static void sendActionBar(ServerPlayerEntity player, String message) {
        player.sendMessage(new LiteralText(message), true);
    }

    public static void sendToSource(ServerCommandSource source, String message) {
        source.sendFeedback(new LiteralText(message), false);
    }

    public static MinecraftServer server(ServerCommandSource source) {
        return source.getMinecraftServer();
    }
}
