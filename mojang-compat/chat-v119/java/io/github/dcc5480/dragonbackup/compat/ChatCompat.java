package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Chat and command-source calls for Minecraft 1.19.x in Mojang names (sendSuccess takes the component itself). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayer player, String message) {
        player.sendSystemMessage(Component.literal(message));
    }

    public static void sendToSource(CommandSourceStack source, String message) {
        source.sendSuccess(Component.literal(message), false);
    }

    public static MinecraftServer server(CommandSourceStack source) {
        return source.getServer();
    }
}
