package io.github.dcc5480.dragonbackup;

import net.minecraft.client.LoadingScreenRenderer;
import net.minecraft.client.Minecraft;

/**
 * The game's loading screen while a restore leaves the world (1.7.10, ForgeClientHooks).
 * Leaving waits for the integrated server to save and stop, and meanwhile Forge draws its
 * "Shutting down internal server..." once; with this in place, that frame shows the restore's
 * title and line ({@link SingleplayerRestoreFlow#SAVING_FIRST}) instead.
 */
final class RestoreLoadingScreen extends LoadingScreenRenderer {
    private static RestoreLoadingScreen kept;
    private static int keptWidth;
    private static int keptHeight;

    private RestoreLoadingScreen(Minecraft mc) {
        super(mc);
    }

    /**
     * The one to put in place, showing the restore's title. Kept while the window keeps its size:
     * each holds a framebuffer of the window's size, as the game's own does (made again when the
     * window is resized).
     */
    static RestoreLoadingScreen of(Minecraft mc) {
        if (kept == null || keptWidth != mc.displayWidth || keptHeight != mc.displayHeight) {
            kept = new RestoreLoadingScreen(mc);
            keptWidth = mc.displayWidth;
            keptHeight = mc.displayHeight;
        }
        kept.resetProgressAndMessage(SingleplayerRestoreFlow.title());
        return kept;
    }

    @Override
    public void resetProgresAndWorkingMessage(String message) {
        super.resetProgresAndWorkingMessage(message.isEmpty() ? message : SingleplayerRestoreFlow.detail());
    }
}
