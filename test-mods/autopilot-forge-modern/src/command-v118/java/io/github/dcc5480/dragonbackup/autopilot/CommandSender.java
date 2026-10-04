package io.github.dcc5480.dragonbackup.autopilot;

import net.minecraft.client.Minecraft;

/** Runs a command as the player: Minecraft 1.18 and older (commands go through chat). */
final class CommandSender {
    private CommandSender() {
    }

    static void send(Minecraft client, String command) {
        client.player.chat("/" + command);
    }
}
