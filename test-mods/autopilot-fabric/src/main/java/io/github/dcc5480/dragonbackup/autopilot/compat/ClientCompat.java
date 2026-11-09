package io.github.dcc5480.dragonbackup.autopilot.compat;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.MinecraftClient;

/**
 * Client actions: opening and leaving worlds with the mod's own calls (its SingleplayerCompat
 * variant for this version, compiled against and shipped by the mod), commands through
 * {@link CommandCompat}.
 */
public final class ClientCompat {
    private ClientCompat() {
    }

    public static boolean isInWorld(MinecraftClient client) {
        return client.world != null && client.player != null;
    }

    public static void openWorld(MinecraftClient client, String name) {
        SingleplayerCompat.openWorld(client, name);
    }

    public static void sendCommand(MinecraftClient client, String command) {
        CommandCompat.send(client, command);
    }

    public static void openToLan(MinecraftClient client, int port, boolean commands) {
        CommandCompat.openToLan(client, port, commands);
    }

    /** Joins a server from the title screen (1.14: see the harness's TestClient.start). */
    public static void connect(MinecraftClient client, String host, int port) {
        ConnectCompat.connect(client, host, port);
    }

    public static void serverCommand(MinecraftClient client, String command) {
        CommandCompat.serverCommand(client, command);
    }

    /** Saves a screenshot to screenshots/ (the harness picks it up from there). */
    public static void screenshot(MinecraftClient client) {
        ScreenshotCompat.take(client);
    }

    public static void leaveWorld(MinecraftClient client) {
        SingleplayerCompat.leaveToTitle(client);
    }
}
