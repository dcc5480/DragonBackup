package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

/**
 * Runs a command as the player: Minecraft 1.19-1.21.1 (the 1.19.4, 1.20.1 and 1.21.1 jars).
 * The client's command calls changed in 1.19.1 and 1.19.3, inside the range of the 1.19.4
 * jar, so the command runs on the integrated server with the player's own command source
 * (singleplayer only).
 */
final class CommandCompat {
    private CommandCompat() {
    }

    static void send(MinecraftClient client, String command) {
        MinecraftServer server = client.getServer();
        ServerPlayerEntity player = server.getPlayerManager().getPlayer(client.player.getUuid());
        server.execute(() -> server.getCommandManager().executeWithPrefix(player.getCommandSource(), command));
    }

    static void openToLan(MinecraftClient client, int port, boolean commands) {
        throw new UnsupportedOperationException("opening to LAN is driven on Minecraft 1.21.2+ only");
    }

    static void serverCommand(MinecraftClient client, String command) {
        throw new UnsupportedOperationException("server commands are driven on Minecraft 1.21.2+ only");
    }
}
