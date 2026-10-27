package io.github.dcc5480.dragonbackup.autopilot;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.neoforged.fml.common.Mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a singleplayer client, controlled by the test harness (same protocol
 * as the Fabric autopilot): the harness writes "<id> <op> <argument>" to
 * autopilot/request.txt, with ops open_world, command, leave_world and quit; each runs once
 * on the client thread and is acknowledged in the log as "[Autopilot] ack <id> ok|error",
 * and state changes are logged as "[Autopilot] event title_screen|joined|left".
 * While a world it was asked to open loads, it answers the "Worlds using Experimental
 * Settings are not supported" question with "I know what I'm doing!" (logged as "event
 * confirmed"): some NeoForge builds (20.5 betas) mark their worlds experimental.
 */
@Mod("dragonbackup_autopilot")
public final class Autopilot {
    private static final org.apache.logging.log4j.Logger LOGGER = org.apache.logging.log4j.LogManager.getLogger("autopilot");
    private static final Path REQUEST = Paths.get("autopilot", "request.txt");
    private static long lastRequestId = 0;
    private static boolean announcedTitle;
    private static boolean inWorld;
    private static int tickCounter;
    private static boolean opening;
    private static Screen confirmed;

    public Autopilot() {
        AutopilotTicks.afterClientTick(() -> tick(Minecraft.getInstance()));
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
            opening = false;
            if (!nowInWorld) {
                announcedTitle = false;
            }
        }
        if (opening && !nowInWorld && client.screen != null && client.screen != confirmed) {
            confirmLoad(client);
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
                    opening = true;
                    SingleplayerCompat.openWorld(client, argument);
                    break;
                case "command":
                    client.player.connection.sendCommand(argument.startsWith("/") ? argument.substring(1) : argument);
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

    /** Presses the experimental-settings warning's "I know what I'm doing!" button, if shown. */
    private static void confirmLoad(Minecraft client) {
        for (GuiEventListener child : client.screen.children()) {
            if (child instanceof Button button && button.getMessage().getContents() instanceof TranslatableContents key
                    && key.getKey().equals("selectWorld.backupJoinSkipButton")) {
                confirmed = client.screen;
                log("event confirmed " + key.getKey());
                button.onPress();
                return;
            }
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
        // NeoForge does not pass System.out to the log; the harness reads logs/latest.log.
        LOGGER.info("[Autopilot] " + message);
    }
}
