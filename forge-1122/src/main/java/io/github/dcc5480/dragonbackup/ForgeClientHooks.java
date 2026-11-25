package io.github.dcc5480.dragonbackup;

import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}); registered on clients only. */
public class ForgeClientHooks {
    /** Ticks until the world is left, once the connection stopped reading (0: not leaving). */
    private int leaveInTicks;

    /**
     * As the integrated server stops, the game puts up the title screen of its own accord (its
     * connection closed); during a restore the restore screen stays instead, so that nothing
     * there can open a world before the swap is done.
     */
    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        Minecraft mc = Minecraft.getMinecraft();
        GuiScreen opening = ClientCalls.opening(event);
        // No screen without a world is the title screen, which 1.8.9's Forge puts in after this event.
        if (mc.world == null && opening instanceof GuiDisconnected && SingleplayerRestoreFlow.reopenAfterDisconnect()) {
            ClientCalls.openInstead(event, new RestoreScreen());
            return;
        }
        if (mc.world == null && (opening == null || opening instanceof GuiMainMenu)) {
            String text = SingleplayerRestoreFlow.textInsteadOfTitle();
            if (text != null) {
                ClientCalls.openInstead(event, new RestoreScreen());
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
            if (mc.world != null) {
                // First the connection stops reading: what it already passed on (a read under way
                // can still add a packet) runs in the next few ticks, while the world is still
                // there (after loadWorld(null) each packet would fail, a FATAL log line each).
                NetHandlerPlayClient connection = mc.getConnection();
                if (connection != null) {
                    connection.getNetworkManager().disableAutoRead();
                }
                leaveInTicks = 5;
            }
            return;
        }
        if (leaveInTicks > 0) {
            if (--leaveInTicks > 0) {
                return;
            }
            if (mc.world != null) {
                // Like the pause menu's "Save and Quit to Title", but without first sending the
                // disconnect packet: that stops the integrated server at once, and 1.10.2's
                // loadWorld(null) then waits forever for a task the stopping server never runs
                // (the restore swap keeps it in its stopped event). The server still saves the
                // player and the worlds as it stops.
                Log.info("Leaving the singleplayer world to swap in the restored world");
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new RestoreScreen());
            }
            return;
        }
        if (mc.world != null && !SingleplayerRestoreFlow.waiting()) {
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
        if (mc.world == null && SingleplayerRestoreFlow.waiting()) {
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
