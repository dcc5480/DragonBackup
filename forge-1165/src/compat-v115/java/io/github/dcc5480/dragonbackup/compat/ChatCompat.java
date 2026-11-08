package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.command.CommandSource;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.StringTextComponent;

/** Chat and command-source calls for Minecraft 1.15 (Forge's names; no sender UUID yet). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Plain text, as the game's screens and messages take it. */
    public static StringTextComponent literal(String message) {
        return new StringTextComponent(message);
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayerEntity player, String message) {
        player.sendMessage(new StringTextComponent(message));
    }

    /** Shows a line above the player's hotbar (the action bar). */
    public static void sendActionBar(ServerPlayerEntity player, String message) {
        player.displayClientMessage(new StringTextComponent(message), true);
    }

    public static void sendToSource(CommandSource source, String message) {
        source.sendSuccess(new StringTextComponent(message), false);
    }

    public static MinecraftServer server(CommandSource source) {
        return source.getServer();
    }
}
