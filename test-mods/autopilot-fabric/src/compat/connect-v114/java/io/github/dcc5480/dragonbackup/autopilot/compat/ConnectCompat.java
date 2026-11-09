package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ConnectScreen;
import net.minecraft.client.gui.screen.TitleScreen;

/** Joins a server from the title screen: Minecraft 1.14. */
final class ConnectCompat {
    private ConnectCompat() {
    }

    static void connect(MinecraftClient client, String host, int port) {
        client.openScreen(new ConnectScreen(new TitleScreen(), client, host, port));
    }
}
