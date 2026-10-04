package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;

/** Runs a command as the player, sent to the server like typed chat: Minecraft 1.21.2+. */
final class CommandCompat {
    private CommandCompat() {
    }

    static void send(MinecraftClient client, String command) {
        client.player.networkHandler.sendChatCommand(command);
    }
}
