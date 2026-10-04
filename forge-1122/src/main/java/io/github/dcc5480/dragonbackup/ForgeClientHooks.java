package io.github.dcc5480.dragonbackup;

import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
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
            if (mc.world != null) {
                // The pause menu's "Save and Quit to Title".
                Log.info("Leaving the singleplayer world to swap in the restored world");
                mc.world.sendQuittingDisconnectingPacket();
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new GuiMainMenu());
            }
            return;
        }
        if (mc.world == null && mc.currentScreen instanceof GuiMainMenu) {
            String folder = SingleplayerRestoreFlow.takeWorldToReopen();
            if (folder != null) {
                mc.launchIntegratedServer(folder, folder, null);
            }
        }
    }
}
