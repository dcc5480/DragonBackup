package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.world.ClientWorld;

/** Client actions for Minecraft 1.21.11+ (see build.gradle for the version rule). */
public final class ClientCompat {
    private ClientCompat() {
    }

    public static boolean isInWorld(MinecraftClient client) {
        return client.world != null && client.player != null;
    }

    public static void openWorld(MinecraftClient client, String name) {
        client.createIntegratedServerLoader().start(name, () -> client.setScreen(new TitleScreen()));
    }

    public static void sendCommand(MinecraftClient client, String command) {
        client.player.networkHandler.sendChatCommand(command);
    }

    public static void leaveWorld(MinecraftClient client) {
        // Same sequence as the pause menu's "Save and Quit to Title": disconnecting the
        // world is what tells the integrated server to stop; the saving screen then waits.
        client.world.disconnect(ClientWorld.QUITTING_MULTIPLAYER_TEXT);
        client.disconnectWithSavingScreen();
        client.setScreen(new TitleScreen());
    }
}
