package io.github.dcc5480.dragonbackup;

import cpw.mods.fml.common.ITickHandler;
import cpw.mods.fml.common.TickType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;

import java.util.EnumSet;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}); registered on clients only. */
public class ForgeClientHooks implements ITickHandler {
    /**
     * Before the game handles input in a tick: as the integrated server stops, the game may put
     * up the title screen of its own accord; during a restore the restore screen takes its place
     * before anything there can be clicked (Forge 1.5.2 has no screen-opening event).
     */
    @Override
    public void tickStart(EnumSet<TickType> type, Object... tickData) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld == null && mc.currentScreen instanceof GuiMainMenu) {
            String text = SingleplayerRestoreFlow.textInsteadOfTitle();
            if (text != null) {
                mc.displayGuiScreen(new RestoreScreen());
            }
        }
    }

    @Override
    public void tickEnd(EnumSet<TickType> type, Object... tickData) {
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

    @Override
    public EnumSet<TickType> ticks() {
        return EnumSet.of(TickType.CLIENT);
    }

    @Override
    public String getLabel() {
        return "dragonbackup-client";
    }
}
