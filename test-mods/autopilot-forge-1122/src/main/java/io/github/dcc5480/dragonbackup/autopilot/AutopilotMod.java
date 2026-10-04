package io.github.dcc5480.dragonbackup.autopilot;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.multiplayer.WorldClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a Forge 1.12.2 singleplayer client; same protocol as the Fabric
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
            MinecraftForge.EVENT_BUS.register(this);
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
        boolean nowInWorld = mc.world != null && mc.player != null;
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
                mc.player.sendChatMessage(argument.startsWith("/") ? argument : "/" + argument);
            } else if ("leave_world".equals(op)) {
                // Same sequence as the pause menu's "Save and Quit to Title".
                mc.world.sendQuittingDisconnectingPacket();
                mc.loadWorld((WorldClient) null);
                mc.displayGuiScreen(new GuiMainMenu());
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
