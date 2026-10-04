package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;

/** Singleplayer client actions for Minecraft 1.20.3–1.21.5 (see build.gradle for the version rule). */
public final class SingleplayerCompat {
    private SingleplayerCompat() {
    }

    public static boolean isAtTitleScreen(MinecraftClient client) {
        return client.world == null && client.currentScreen instanceof TitleScreen;
    }

    /** The pause menu's "Save and Quit to Title": the integrated server saves and stops. */
    public static void leaveToTitle(MinecraftClient client) {
        client.world.disconnect();
        client.disconnect();
        client.setScreen(new TitleScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(MinecraftClient client, String worldFolder) {
        client.createIntegratedServerLoader().start(worldFolder, () -> client.setScreen(new TitleScreen()));
    }
}
