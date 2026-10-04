package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;

/** Runs a command as the player: Minecraft 1.21.11+. */
final class CommandCompat {
    private CommandCompat() {
    }

    static void send(MinecraftClient client, String command) {
        client.player.networkHandler.sendChatCommand(command);
    }
}
