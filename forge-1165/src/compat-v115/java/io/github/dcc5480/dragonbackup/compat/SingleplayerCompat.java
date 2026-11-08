package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screen.DirtMessageScreen;
import net.minecraft.client.gui.screen.MainMenuScreen;
import net.minecraft.util.text.TranslationTextComponent;

/** Singleplayer client actions for Minecraft 1.15, in Forge's names. */
public final class SingleplayerCompat {
    private SingleplayerCompat() {
    }

    public static boolean isAtTitleScreen(Minecraft client) {
        return client.level == null && client.screen instanceof MainMenuScreen;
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
        client.clearLevel(new DirtMessageScreen(new TranslationTextComponent("menu.savingLevel")));
    }

    /** The game's own screen with a message and no buttons, as for "Saving world". */
    public static void showMessage(Minecraft client, String text) {
        client.setScreen(new DirtMessageScreen(ChatCompat.literal(text)));
    }

    public static void showTitle(Minecraft client) {
        client.setScreen(new MainMenuScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(Minecraft client, String worldFolder) {
        client.selectLevel(worldFolder, worldFolder, null);
    }
}
