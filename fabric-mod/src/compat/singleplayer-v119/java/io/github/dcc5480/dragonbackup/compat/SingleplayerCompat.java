package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.MessageScreen;
import net.minecraft.client.gui.screen.TitleScreen;

/** Singleplayer client actions for Minecraft 1.19–1.20.2 (see build.gradle for the version rule). */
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
        client.createIntegratedServerLoader().start(new TitleScreen(), worldFolder);
    }

    // The restore screen while a restore is prepared over the world: here the game's message
    // screen, with the progress in its one line, put up again as the line changes.
    private static net.minecraft.client.gui.screen.Screen restoreScreen;
    private static String restoreLine;

    /** Whether the restore screen is up, and shows what it should. */
    public static boolean showsRestoreScreen(MinecraftClient client) {
        return isRestoreScreen(client) && io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow.line().equals(restoreLine);
    }

    /** Whether the screen up is the restore screen, current or not. */
    public static boolean isRestoreScreen(MinecraftClient client) {
        return restoreScreen != null && client.currentScreen == restoreScreen;
    }

    /** Puts up the restore screen. */
    public static void showRestoreScreen(MinecraftClient client) {
        restoreLine = io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow.line();
        showMessage(client, restoreLine);
        restoreScreen = client.currentScreen;
    }

    /** Back to the world. */
    public static void closeScreen(MinecraftClient client) {
        restoreScreen = null;
        client.setScreen(null);
    }
}
