package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.MessageScreen;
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
        leaveWorld(client);
        showTitle(client);
    }

    /** As leaveToTitle, but to a screen saying {@code text} (see showMessage). */
    public static void leaveToMessage(MinecraftClient client, String text) {
        leaveWorld(client);
        showMessage(client, text);
    }

    private static void leaveWorld(MinecraftClient client) {
        client.world.disconnect();
        client.disconnect();
    }

    /** The game's own screen with a message and no buttons, as for "Saving world". */
    public static void showMessage(MinecraftClient client, String text) {
        client.setScreen(new MessageScreen(ChatCompat.literal(text)));
    }

    public static void showTitle(MinecraftClient client) {
        client.setScreen(new TitleScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(MinecraftClient client, String worldFolder) {
        client.createIntegratedServerLoader().start(worldFolder, () -> client.setScreen(new TitleScreen()));
    }
}
