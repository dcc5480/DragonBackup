package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.gui.screens.GenericMessageScreen;
import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientLevel;

/** Singleplayer client actions for Minecraft 26.2+ (screens moved to Gui), in Mojang names. */
public final class SingleplayerCompat {
    private SingleplayerCompat() {
    }

    public static boolean isAtTitleScreen(Minecraft client) {
        return client.level == null && client.gui.screen() instanceof TitleScreen;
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
        client.level.disconnect(ClientLevel.DEFAULT_QUIT_MESSAGE);
        client.disconnectWithSavingScreen();
    }

    /** As leaveWorld, but the game's saving screen says the world is being restored (SingleplayerRestoreFlow.LEAVING):
     * the game draws it, unchanged, until the integrated server has saved and stopped. */
    private static void leaveWorldForRestore(Minecraft client) {
        client.level.disconnect(ClientLevel.DEFAULT_QUIT_MESSAGE);
        client.disconnect(new GenericMessageScreen(ChatCompat.literal(SingleplayerRestoreFlow.LEAVING)), false);
    }

    /** The restore screen saying {@code text} (SingleplayerRestoreFlow's), as the game's "Saving world" does. */
    public static void showMessage(Minecraft client, String text) {
        client.gui.setScreen(new RestoreScreen());
    }

    public static void showTitle(Minecraft client) {
        client.gui.setScreen(new TitleScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(Minecraft client, String worldFolder) {
        client.createWorldOpenFlows().openWorld(worldFolder, () -> client.gui.setScreen(new TitleScreen()));
    }

    /** Whether the restore screen is up, and shows what it should. */
    public static boolean showsRestoreScreen(Minecraft client) {
        return client.gui.screen() instanceof RestoreScreen;
    }

    /** Whether the screen up is the restore screen, current or not. */
    public static boolean isRestoreScreen(Minecraft client) {
        return client.gui.screen() instanceof RestoreScreen;
    }

    /** Puts up the restore screen; it follows the restore by itself. */
    public static void showRestoreScreen(Minecraft client) {
        client.gui.setScreen(new RestoreScreen());
    }

    /** Back to the world. */
    public static void closeScreen(Minecraft client) {
        client.gui.setScreen(null);
    }
}
