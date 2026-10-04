package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}); registered on clients only. */
public class ForgeClientHooks {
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
                mc.displayGuiScreen(new GuiMainMenu());
            }
            return;
        }
        if (mc.theWorld == null && mc.currentScreen instanceof GuiMainMenu) {
            String folder = SingleplayerRestoreFlow.takeWorldToReopen();
            if (folder != null) {
                mc.launchIntegratedServer(folder, folder, null);
            }
        }
    }
}
