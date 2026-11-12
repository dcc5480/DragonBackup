package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.TranslatableComponent;

/** Singleplayer client actions for Minecraft 1.18, in Mojang names. */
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
        client.clearLevel(new GenericDirtMessageScreen(new TranslatableComponent("menu.savingLevel")));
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
        client.loadLevel(worldFolder);
    }

    // The restore screen while a restore is prepared over the world: here the game's message
    // screen, with the progress in its one line, put up again as the line changes.
    private static net.minecraft.client.gui.screens.Screen restoreScreen;
    private static String restoreLine;

    /** Whether the restore screen is up, and shows what it should. */
    public static boolean showsRestoreScreen(Minecraft client) {
        return isRestoreScreen(client) && io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow.line().equals(restoreLine);
    }

    /** Whether the screen up is the restore screen, current or not. */
    public static boolean isRestoreScreen(Minecraft client) {
        return restoreScreen != null && client.screen == restoreScreen;
    }

    /** Puts up the restore screen. */
    public static void showRestoreScreen(Minecraft client) {
        restoreLine = io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow.line();
        showMessage(client, restoreLine);
        restoreScreen = client.screen;
    }

    /** Back to the world. */
    public static void closeScreen(Minecraft client) {
        restoreScreen = null;
        client.setScreen(null);
    }
}
