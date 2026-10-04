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

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayer player, String message) {
        player.sendMessage(new TextComponent(message), Util.NIL_UUID);
    }

    public static void sendToSource(CommandSourceStack source, String message) {
        source.sendSuccess(new TextComponent(message), false);
    }

    public static MinecraftServer server(CommandSourceStack source) {
        return source.getServer();
    }
}
