package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;

/** Joins a server from the title screen: only driven on Minecraft 1.14 (later clients join with --server). */
final class ConnectCompat {
    private ConnectCompat() {
    }

    static void connect(MinecraftClient client, String host, int port) {
        throw new UnsupportedOperationException("joining from the title screen is driven on Minecraft 1.14 only");
    }
}
