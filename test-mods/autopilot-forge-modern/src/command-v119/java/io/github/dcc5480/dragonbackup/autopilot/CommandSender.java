package io.github.dcc5480.dragonbackup.autopilot;

import net.minecraft.client.Minecraft;

/** Runs a command as the player: Minecraft 1.19.1-1.19.2 (unsigned; the mod's commands take no chat messages). */
final class CommandSender {
    private CommandSender() {
    }

    static void send(Minecraft client, String command) {
        client.player.commandUnsigned(command);
    }
}
