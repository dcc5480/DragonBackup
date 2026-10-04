package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;

/** Client actions for Minecraft 1.14 (see build.gradle for the version rule). */
public final class ClientCompat {
    private ClientCompat() {
    }

    public static boolean isInWorld(MinecraftClient client) {
        return client.world != null && client.player != null;
    }

    public static void openWorld(MinecraftClient client, String name) {
        client.startIntegratedServer(name, name, null);
    }

    public static void sendCommand(MinecraftClient client, String command) {
        client.player.sendChatMessage("/" + command);
    }

    public static void leaveWorld(MinecraftClient client) {
        // Same sequence as the pause menu's "Save and Quit to Title".
        client.world.disconnect();
        client.disconnect();
        client.openScreen(new TitleScreen());
    }
}
