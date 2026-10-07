package io.github.dcc5480.dragonbackup.autopilot;

import net.minecraft.client.Minecraft;

/** Runs a command as the player: Minecraft 1.19 (before the unsigned variant of 1.19.1). */
final class CommandSender {
    private CommandSender() {
    }

    static void send(Minecraft client, String command) {
        client.player.command(command);
    }
}
