package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraftforge.client.event.GuiOpenEvent;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}); registered on clients only. */
public class ForgeClientHooks {
    /**
     * As the integrated server stops, the game may put up the title screen of its own accord;
     * during a restore the restore screen stays instead, so that nothing there can open a
     * world before the swap is done. (Forge's event bus; the tick on FML's.)
     */
    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        // No screen without a world is the title screen, which the game puts in after this event.
        if (Minecraft.getMinecraft().theWorld == null && (event.gui == null || event.gui instanceof GuiMainMenu)) {
            String text = SingleplayerRestoreFlow.textInsteadOfTitle();
            if (text != null) {
                event.gui = new RestoreScreen();
            }
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (SingleplayerRestoreFlow.takeLeaveRequest()) {
            if (mc.theWorld != null) {
                // The pause menu's "Save and Quit to Title".
                Log.info("Leaving the singleplayer world to swap in the restored world");
                mc.theWorld.sendQuittingDisconnectingPacket();
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new RestoreScreen());
            }
            return;
        }
        if (mc.theWorld != null && !SingleplayerRestoreFlow.waiting()) {
            // A restore being prepared: its screen covers the world, and goes once the restore ends.
            if (SingleplayerRestoreFlow.coversWorld()) {
                if (!(mc.currentScreen instanceof RestoreScreen)) {
                    mc.displayGuiScreen(new RestoreScreen());
                }
            } else if (mc.currentScreen instanceof RestoreScreen) {
                mc.displayGuiScreen(null);
            }
            return;
        }
        if (mc.theWorld == null && SingleplayerRestoreFlow.waiting()) {
            String text = SingleplayerRestoreFlow.screenText(mc.currentScreen instanceof GuiMainMenu);
            if (text != null) {
                mc.displayGuiScreen(new RestoreScreen());
            }
            String folder = SingleplayerRestoreFlow.takeWorldToReopen();
            if (folder != null) {
                mc.launchIntegratedServer(folder, folder, null);
            } else if (!SingleplayerRestoreFlow.waiting()) {
                mc.displayGuiScreen(new GuiMainMenu());
            }
        }
    }
}
