package io.github.dcc5480.dragonbackup.autopilot;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a Forge 1.20.1 singleplayer client, controlled by the test harness
 * (same protocol as the Fabric autopilot): the harness writes "<id> <op> <argument>" to
 * autopilot/request.txt, with ops open_world, command, leave_world and quit; each runs once
 * on the client thread and is acknowledged in the log as "[Autopilot] ack <id> ok|error",
 * and state changes are logged as "[Autopilot] event title_screen|joined|left".
 */
@Mod("dragonbackup_autopilot")
public final class Autopilot {
    private static final org.apache.logging.log4j.Logger LOGGER = org.apache.logging.log4j.LogManager.getLogger("autopilot");
    private static final Path REQUEST = Paths.get("autopilot", "request.txt");
    private static long lastRequestId = 0;
    private static boolean announcedTitle;
    private static boolean inWorld;
    private static int tickCounter;

    public Autopilot() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                tick(Minecraft.getInstance());
            }
        });
    }

    private static void tick(Minecraft client) {
        if (SingleplayerCompat.isAtTitleScreen(client) && !announcedTitle) {
            announcedTitle = true;
            log("event title_screen");
        }
        boolean nowInWorld = client.level != null && client.player != null;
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
            switch (op) {
                case "open_world":
                    SingleplayerCompat.openWorld(client, argument);
                    break;
                case "command":
                    CommandSender.send(client, argument.startsWith("/") ? argument.substring(1) : argument);
                    break;
                case "leave_world":
                    SingleplayerCompat.leaveToTitle(client);
                    break;
                case "quit":
                    client.stop();
                    break;
                default:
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
            if (!Files.exists(REQUEST)) {
                return null;
            }
            return new String(Files.readAllBytes(REQUEST), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static void log(String message) {
        // Forge does not pass System.out to the log; the harness reads logs/latest.log.
        LOGGER.info("[Autopilot] " + message);
    }
}
