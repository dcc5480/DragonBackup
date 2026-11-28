package io.github.dcc5480.dragonbackup.autopilot;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a Forge 1.7.10 singleplayer client; same protocol as the Fabric
 * autopilot (test-mods/autopilot-fabric): requests "<id> <op> <argument>" in
 * autopilot/request.txt, results as "[Autopilot] ack <id> ok|error ..." log lines, and
 * "[Autopilot] event title_screen|joined|left".
 */
@Mod(modid = "dragonbackup_autopilot", name = "DragonBackup test autopilot", version = "0.1.0",
     acceptableRemoteVersions = "*")
public class AutopilotMod {
    private static final Path REQUEST = Paths.get("autopilot", "request.txt");
    private long lastRequestId;
    private boolean announcedTitle;
    private boolean inWorld;
    private int tickCounter;

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide().isClient()) {
            FMLCommonHandler.instance().bus().register(this);
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.currentScreen instanceof GuiMainMenu && !announcedTitle) {
            announcedTitle = true;
            log("event title_screen");
        }
        boolean nowInWorld = mc.theWorld != null && mc.thePlayer != null;
        if (nowInWorld != inWorld) {
            inWorld = nowInWorld;
            log(nowInWorld ? "event joined" : "event left");
            if (!nowInWorld) {
                announcedTitle = false;
            }
        }
        if (++tickCounter % 10 != 0) {
            return;
        }
        String request = readRequest();
        if (request == null) {
            return;
        }
        String[] parts = request.split(" ", 3);
        long id;
        try {
            id = Long.parseLong(parts[0]);
        } catch (NumberFormatException e) {
            return;
        }
        if (id <= lastRequestId) {
            return;
        }
        lastRequestId = id;
        String op = parts.length > 1 ? parts[1] : "";
        String argument = parts.length > 2 ? parts[2] : "";
        try {
            if ("open_world".equals(op)) {
                mc.launchIntegratedServer(argument, argument, null);
            } else if ("command".equals(op)) {
                mc.thePlayer.sendChatMessage(argument.startsWith("/") ? argument : "/" + argument);
            } else if ("leave_world".equals(op)) {
                // Same sequence as the pause menu's "Save and Quit to Title".
                mc.theWorld.sendQuittingDisconnectingPacket();
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new GuiMainMenu());
            } else if ("screen".equals(op)) {
                log("ack " + id + " ok screen " + (mc.currentScreen == null ? "none" : mc.currentScreen.getClass().getSimpleName()));
                return;
            } else if ("press".equals(op)) {
                if (!press(mc.currentScreen, argument)) {
                    log("ack " + id + " error no active button " + argument);
                    return;
                }
            } else if ("quit".equals(op)) {
                mc.shutdown();
            } else {
                log("ack " + id + " error unknown op " + op);
                return;
            }
            log("ack " + id + " ok " + op);
        } catch (Throwable t) {
            log("ack " + id + " error " + t);
        }
    }

    /** Presses the screen's enabled button with this text, as a click would (buttonList and actionPerformed: by their run time names, then their development ones). */
    private static boolean press(net.minecraft.client.gui.GuiScreen screen, String text) throws Exception {
        if (screen == null) {
            return false;
        }
        java.lang.reflect.Field list = null;
        for (String name : new String[] {"field_146292_n", "buttonList"}) {
            try {
                list = net.minecraft.client.gui.GuiScreen.class.getDeclaredField(name);
                list.setAccessible(true);
                break;
            } catch (NoSuchFieldException e) {
                // not this name
            }
        }
        if (list == null) {
            return false;
        }
        for (Object o : (java.util.List<?>) list.get(screen)) {
            net.minecraft.client.gui.GuiButton button = (net.minecraft.client.gui.GuiButton) o;
            if (button.enabled && text.equals(button.displayString)) {
                for (String name : new String[] {"func_146284_a", "actionPerformed"}) {
                    try {
                        java.lang.reflect.Method m = net.minecraft.client.gui.GuiScreen.class.getDeclaredMethod(name, net.minecraft.client.gui.GuiButton.class);
                        m.setAccessible(true);
                        m.invoke(screen, button);
                        return true;
                    } catch (NoSuchMethodException e) {
                        // not this name
                    }
                }
            }
        }
        return false;
    }

    private static String readRequest() {
        try {
            return Files.exists(REQUEST) ? new String(Files.readAllBytes(REQUEST), StandardCharsets.UTF_8).trim() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static void log(String message) {
        System.out.println("[Autopilot] " + message);
        System.out.flush();
    }
}
