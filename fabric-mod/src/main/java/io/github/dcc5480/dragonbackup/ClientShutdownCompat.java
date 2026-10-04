package io.github.dcc5480.dragonbackup;

import net.minecraft.client.MinecraftClient;

/**
 * Client-only shutdown request, isolated in its own class so dedicated servers never
 * load MinecraftClient. Only call this after confirming the environment is a client.
 */
final class ClientShutdownCompat {
    private ClientShutdownCompat() {
    }

    /**
     * Ask the client to leave its main loop and exit normally. Safe from any thread:
     * it only clears the client's running flag, and the render thread then disconnects,
     * stops the integrated server and exits the JVM (running shutdown hooks).
     */
    static boolean requestStop() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) {
            return false;
        }
        client.scheduleStop();
        return true;
    }
}
