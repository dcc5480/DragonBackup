package io.github.dcc5480.dragonbackup;

import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}); registered on clients only. */
public class ForgeClientHooks {
    private boolean atTitle;

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (SingleplayerRestoreFlow.takeLeaveRequest()) {
            if (mc.world != null) {
                // Like the pause menu's "Save and Quit to Title", but without first sending the
                // disconnect packet: that stops the integrated server at once, and 1.10.2's
                // loadWorld(null) then waits forever for a task the stopping server never runs
                // (the restore swap keeps it in its stopped event). The server still saves the
                // player and the worlds as it stops.
                Log.info("Leaving the singleplayer world to swap in the restored world");
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new GuiMainMenu());
            }
            return;
        }
        if (mc.world == null && mc.currentScreen instanceof GuiMainMenu) {
            // Reopen from the second tick at the title screen on: opening the world blocks the
            // client until it has loaded, so the title screen would otherwise never be shown.
            if (!atTitle) {
                atTitle = true;
                return;
            }
            String folder = SingleplayerRestoreFlow.takeWorldToReopen();
            if (folder != null) {
                atTitle = false;
                mc.launchIntegratedServer(folder, folder, null);
            }
        } else {
            atTitle = false;
        }
    }
}
