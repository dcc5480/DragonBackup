package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Chat and command-source calls for Minecraft 1.19.x in Mojang names (sendSuccess takes the component itself). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Plain text, as the game's screens and messages take it. */
    public static Component literal(String message) {
        return Component.literal(message);
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayer player, String message) {
        player.sendSystemMessage(Component.literal(message));
    }

    /** Shows a line above the player's hotbar (the action bar). Not sendSystemMessage(..., true):
     *  1.19.0 has no such overload, so a mod built against 1.19.2 crashed there. */
    public static void sendActionBar(ServerPlayer player, String message) {
        player.displayClientMessage(Component.literal(message), true);
    }

    public static void sendToSource(CommandSourceStack source, String message) {
        source.sendSuccess(Component.literal(message), false);
    }

    public static MinecraftServer server(CommandSourceStack source) {
        return source.getServer();
    }
}
