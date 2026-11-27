package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.Minecraft;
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
        leaveWorldForRestore(client);
        showMessage(client, text);
    }

    private static void leaveWorld(Minecraft client) {
        client.level.disconnect();
        client.disconnect();
    }

    /** As leaveWorld, but the game's saving screen says the world is being restored (SingleplayerRestoreFlow.LEAVING):
     * the game draws it, unchanged, until the integrated server has saved and stopped. */
    private static void leaveWorldForRestore(Minecraft client) {
        client.level.disconnect();
        client.disconnect(new GenericDirtMessageScreen(ChatCompat.literal(SingleplayerRestoreFlow.LEAVING)));
    }

    /** The restore screen saying {@code text} (SingleplayerRestoreFlow's), as the game's "Saving world" does. */
    public static void showMessage(Minecraft client, String text) {
        client.setScreen(new RestoreScreen());
    }

    public static void showTitle(Minecraft client) {
        client.setScreen(new TitleScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(Minecraft client, String worldFolder) {
        client.createWorldOpenFlows().loadLevel(new TitleScreen(), worldFolder);
    }

    /** Whether the restore screen is up, and shows what it should. */
    public static boolean showsRestoreScreen(Minecraft client) {
        return client.screen instanceof RestoreScreen;
    }

    /** Whether the screen up is the restore screen, current or not. */
    public static boolean isRestoreScreen(Minecraft client) {
        return client.screen instanceof RestoreScreen;
    }

    /** Puts up the restore screen; it follows the restore by itself. */
    public static void showRestoreScreen(Minecraft client) {
        client.setScreen(new RestoreScreen());
    }

    /** Back to the world. */
    public static void closeScreen(Minecraft client) {
        client.setScreen(null);
    }
}
