package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;

/** Singleplayer client actions for Minecraft 1.20.2, in Mojang names (leaving as in 1.20.3, opening as in 1.19). */
public final class SingleplayerCompat {
    private SingleplayerCompat() {
    }

    public static boolean isAtTitleScreen(Minecraft client) {
        return client.level == null && client.screen instanceof TitleScreen;
    }

    /** The pause menu's "Save and Quit to Title": the integrated server saves and stops. */
    public static void leaveToTitle(Minecraft client) {
        leaveWorld(client);
        showTitle(client);
    }

    /** As leaveToTitle, but to a screen saying {@code text} (see showMessage). */
    public static void leaveToMessage(Minecraft client, String text) {
        leaveWorld(client);
        showMessage(client, text);
    }

    private static void leaveWorld(Minecraft client) {
        client.level.disconnect();
        client.disconnect();
    }

    /** The game's own screen with a message and no buttons, as for "Saving world". */
    public static void showMessage(Minecraft client, String text) {
        client.setScreen(new GenericDirtMessageScreen(ChatCompat.literal(text)));
    }

    public static void showTitle(Minecraft client) {
        client.setScreen(new TitleScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(Minecraft client, String worldFolder) {
        client.createWorldOpenFlows().loadLevel(new TitleScreen(), worldFolder);
    }
}
