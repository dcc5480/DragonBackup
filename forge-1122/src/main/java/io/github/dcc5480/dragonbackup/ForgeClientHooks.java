package io.github.dcc5480.dragonbackup;

import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraft.client.LoadingScreenRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.server.integrated.IntegratedServer;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;

/** Client side of singleplayer restores (see {@link SingleplayerRestoreFlow}); registered on clients only. */
public class ForgeClientHooks {
    /** While set, the restore screen pauses the game (RestoreScreen.doesGuiPauseGame). */
    static volatile boolean pauseForLeave;
    /** Ticks the leave waits at most for the integrated server to pause (0: not waiting). */
    private int pauseWaitTicks;
    private static final int PAUSE_TICKS = 200;  // a lagging server first ends the tick under way, then saves
    /** Ticks the leave waits at most for the game to go on again (0: not waiting). */
    private int resumeWaitTicks;
    /** IntegratedServer.isGamePaused, by its name at run time then in development; null: not found. */
    private static Field serverPaused;
    private static boolean serverPausedLooked;
    /** A task the paused server ran: its first paused tick (which saves first) is over. */
    private AtomicBoolean pausedTaskRan;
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
                // First the game pauses for a moment. Before 1.13 the server's thread runs every
                // tick it is behind in one go and looks for the request to stop only between
                // those runs: a server lagging in a large pack ran on for tens of seconds after
                // the leave. Paused, the integrated server skips its ticks, so it ends that run
                // at once. The leave itself is then made with the game going on again: from a
                // paused server, 1.10.2 sent a chunk packet after the world was left.
                pauseForLeave = true;
                pauseWaitTicks = PAUSE_TICKS;
                pausedTaskRan = null;
                if (!(mc.currentScreen instanceof RestoreScreen)) {
                    mc.displayGuiScreen(new RestoreScreen());
                }
            }
            return;
        }
        if (pauseWaitTicks > 0) {
            // The server sets its pause flag as its tick begins, then saves ("Saving and pausing
            // game"), then runs its queued tasks: a task queued once the flag is set runs after
            // that save, and the ticks it still owes then pass at once.
            if (pausedTaskRan == null && mc.isGamePaused() && serverPaused(mc)) {
                final AtomicBoolean ran = new AtomicBoolean();
                IntegratedServer server = mc.getIntegratedServer();
                if (server != null) {
                    server.addScheduledTask(() -> ran.set(true));
                } else {
                    ran.set(true);
                }
                pausedTaskRan = ran;
            }
            if (--pauseWaitTicks > 0 && (pausedTaskRan == null || !pausedTaskRan.get())) {
                return;
            }
            pauseWaitTicks = 0;
            pauseForLeave = false;
            resumeWaitTicks = 20;
            return;
        }
        if (resumeWaitTicks > 0) {
            if (--resumeWaitTicks > 0 && mc.isGamePaused()) {
                return;
            }
            resumeWaitTicks = 0;
            if (mc.world != null) {
                // Then the connection stops reading: what it already passed on (a read under way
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
                LoadingScreenRenderer gameLoading = mc.loadingScreen;  // the frame drawn while the server saves: the restore's
                if (gameLoading != null) {
                    mc.loadingScreen = RestoreLoadingScreen.of(mc);
                }
                try {
                    mc.loadWorld((WorldClient) null);
                } finally {
                    if (mc.loadingScreen instanceof RestoreLoadingScreen) {
                        mc.loadingScreen = gameLoading;
                    }
                }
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

    /** Whether the integrated server has paused (its own flag, set as its tick begins); true if it cannot be read. */
    private static boolean serverPaused(Minecraft mc) {
        IntegratedServer server = mc.getIntegratedServer();
        if (server == null) {
            return true;
        }
        if (!serverPausedLooked) {
            serverPausedLooked = true;
            for (String name : new String[] {"field_71348_o", "isGamePaused"}) {
                try {
                    Field f = IntegratedServer.class.getDeclaredField(name);
                    if (f.getType() == boolean.class) {
                        f.setAccessible(true);
                        serverPaused = f;
                        break;
                    }
                } catch (NoSuchFieldException | RuntimeException e) {
                    // not this name
                }
            }
        }
        try {
            return serverPaused == null || serverPaused.getBoolean(server);
        } catch (IllegalAccessException | RuntimeException e) {
            return true;
        }
    }
}
