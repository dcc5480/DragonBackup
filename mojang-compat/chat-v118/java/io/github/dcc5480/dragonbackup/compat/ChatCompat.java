package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.Util;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Chat and command-source calls for Minecraft 1.16-1.18 in Mojang names (before Component.literal). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Plain text, as the game's screens and messages take it. */
    public static TextComponent literal(String message) {
        return new TextComponent(message);
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayer player, String message) {
        player.sendMessage(new TextComponent(message), Util.NIL_UUID);
    }

    /** Shows a line above the player's hotbar (the action bar). */
    public static void sendActionBar(ServerPlayer player, String message) {
        player.displayClientMessage(new TextComponent(message), true);
    }

    public static void sendToSource(CommandSourceStack source, String message) {
        source.sendSuccess(new TextComponent(message), false);
    }

    public static MinecraftServer server(CommandSourceStack source) {
        return source.getServer();
    }
}
