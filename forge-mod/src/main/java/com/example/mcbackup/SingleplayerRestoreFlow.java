package com.example.mcbackup;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;

/**
 * Singleplayer world restores without closing the game (Forge 1.7.10).
 *
 * <ol>
 *   <li>The restore task prepares the restored world, then calls {@link #requestLeave}.</li>
 *   <li>On the next client tick the client leaves the world to the title screen, as the
 *       pause menu's "Save and Quit to Title" does.</li>
 *   <li>When the integrated server has stopped (FMLServerStoppedEvent, after the world is
 *       saved), ForgeBackupProcess swaps the restored world in and calls {@link #swapFinished}.</li>
 *   <li>Once the title screen is showing, the restored world is opened again (config
 *       {@code reopenWorldAfterRestore}).</li>
 * </ol>
 *
 * Registered on the client only, so its client classes never load on a dedicated server.
 */
public final class SingleplayerRestoreFlow {
    private static volatile boolean leaveRequested;
    private static volatile boolean swapPending;
    private static volatile boolean swapSucceeded;
    private static volatile String reopenWorldFolder;

    static void requestLeave(String worldFolder, boolean reopen) {
        reopenWorldFolder = reopen ? worldFolder : null;
        swapSucceeded = false;
        swapPending = true;
        leaveRequested = true;
    }

    static void swapFinished(boolean succeeded) {
        swapSucceeded = succeeded;
        swapPending = false;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (leaveRequested) {
            leaveRequested = false;
            if (mc.theWorld != null) {
                McBackupMod.LOGGER.info("Leaving the singleplayer world to swap in the restored world");
                mc.theWorld.sendQuittingDisconnectingPacket();
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new GuiMainMenu());
            }
            return;
        }
        String folder = reopenWorldFolder;
        if (folder != null && !swapPending && mc.theWorld == null && mc.currentScreen instanceof GuiMainMenu) {
            reopenWorldFolder = null;
            if (swapSucceeded) {
                McBackupMod.LOGGER.info("Opening the restored world {}", folder);
                mc.launchIntegratedServer(folder, folder, null);
            } else {
                McBackupMod.LOGGER.warn("Not reopening {}: the restore swap did not complete", folder);
            }
        }
    }
}
