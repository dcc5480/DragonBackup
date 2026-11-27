package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.client.gui.screen.MessageScreen;
import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.world.ClientWorld;

/** Singleplayer client actions for Minecraft 1.21.6+ (see build.gradle for the version rule). */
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
        leaveWorldForRestore(client);
        showMessage(client, text);
    }

    private static void leaveWorld(MinecraftClient client) {
        client.world.disconnect(ClientWorld.QUITTING_MULTIPLAYER_TEXT);
        client.disconnectWithSavingScreen();
    }

    /** As leaveWorld, but the game's saving screen says the world is being restored (SingleplayerRestoreFlow.LEAVING):
     * the game draws it, unchanged, until the integrated server has saved and stopped. */
    private static void leaveWorldForRestore(MinecraftClient client) {
        client.world.disconnect(ClientWorld.QUITTING_MULTIPLAYER_TEXT);
        client.disconnect(new MessageScreen(ChatCompat.literal(SingleplayerRestoreFlow.LEAVING)), false);
    }

    /** The restore screen saying {@code text} (SingleplayerRestoreFlow's), as the game's "Saving world" does. */
    public static void showMessage(MinecraftClient client, String text) {
        client.setScreen(new RestoreScreen());
    }

    /** Whether the restore screen is up, and shows what it should. */
    public static boolean showsRestoreScreen(MinecraftClient client) {
        return client.currentScreen instanceof RestoreScreen;
    }

    /** Whether the screen up is the restore screen, current or not. */
    public static boolean isRestoreScreen(MinecraftClient client) {
        return client.currentScreen instanceof RestoreScreen;
    }

    /** Puts up the restore screen; it follows the restore by itself. */
    public static void showRestoreScreen(MinecraftClient client) {
        client.setScreen(new RestoreScreen());
    }

    /** Back to the world. */
    public static void closeScreen(MinecraftClient client) {
        client.setScreen(null);
    }

    public static void showTitle(MinecraftClient client) {
        client.setScreen(new TitleScreen());
    }

    /** Opens a singleplayer world by its folder name in the saves directory. */
    public static void openWorld(MinecraftClient client, String worldFolder) {
        client.createIntegratedServerLoader().start(worldFolder, () -> client.setScreen(new TitleScreen()));
    }
}
