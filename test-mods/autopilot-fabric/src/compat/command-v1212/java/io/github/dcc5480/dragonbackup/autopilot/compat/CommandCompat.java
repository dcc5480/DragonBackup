package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.world.GameMode;

/** Runs a command as the player, sent to the server like typed chat: Minecraft 1.21.2-1.21.5. */
final class CommandCompat {
    private CommandCompat() {
    }

    static void send(MinecraftClient client, String command) {
        client.player.networkHandler.sendChatCommand(command);
    }

    /** Opens the world to LAN on port, in survival, with or without commands for those who
     * join. Test clients have offline accounts, so it does not check them with Mojang either. */
    static void openToLan(MinecraftClient client, int port, boolean commands) {
        if (!client.getServer().openToLan(GameMode.SURVIVAL, commands, port)) {
            throw new IllegalStateException("could not open the world to LAN on port " + port);
        }
        client.getServer().setOnlineMode(false);
    }

    /** Runs a command as the server itself (permission level 4), as a server console would. */
    static void serverCommand(MinecraftClient client, String command) {
        client.getServer().getCommandManager().executeWithPrefix(client.getServer().getCommandSource(), command);
    }
}
