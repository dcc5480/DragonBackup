package io.github.dcc5480.dragonbackup.autopilot;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.neoforged.fml.common.Mod;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a singleplayer client, controlled by the test harness (same protocol
 * as the Fabric autopilot): the harness writes "<id> <op> <argument>" to
 * autopilot/request.txt, with ops open_world, command, leave_world, screenshot, press, screen and quit; each runs once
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
        if (opening && !nowInWorld) {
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
                case "screenshot":  // saved to screenshots/, as F2 does
                    net.minecraft.client.Screenshot.grab(client.gameDirectory, mainRenderTarget(client), message -> { });
                    break;
                case "press":
                    if (!pressLabelled(screen(client), argument)) {
                        log("ack " + id + " error no active button " + argument);
                        return;
                    }
                    break;
                case "screen":
                    Screen shown = screen(client);
                    log("ack " + id + " ok screen " + (shown == null ? "none" : shown.getClass().getSimpleName()));
                    return;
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
        Screen screen = screen(client);
        if (screen == null || screen == confirmed) {
            return;
        }
        for (GuiEventListener child : screen.children()) {
            if (child instanceof Button button && button.getMessage().getContents() instanceof TranslatableContents key
                    && key.getKey().equals("selectWorld.backupJoinSkipButton")) {
                confirmed = screen;
                log("event confirmed " + key.getKey());
                press(button);
                return;
            }
        }
    }

    // Found by reflection, as they differ between the versions this is built for: the screen
    // moved to Minecraft.gui in 26.2, and onPress takes the input that pressed it from 1.21.9.

    /** The screen shown, or null if it cannot be found. */
    private static Screen screen(Minecraft client) {
        try {
            for (Field f : Minecraft.class.getFields()) {
                if (f.getType() == Screen.class) {
                    return (Screen) f.get(client);
                }
            }
            Object gui = Minecraft.class.getField("gui").get(client);
            return (Screen) gui.getClass().getMethod("screen").invoke(gui);
        } catch (ReflectiveOperationException | ClassCastException e) {
            return null;
        }
    }

    /** Presses the screen's active button labelled {@code label}; false if it has none. */
    private static boolean pressLabelled(Screen screen, String label) {
        if (screen != null) {
            for (GuiEventListener child : screen.children()) {
                if (child instanceof Button button && button.active && label.equals(button.getMessage().getString())) {
                    press(button);
                    return true;
                }
            }
        }
        return false;
    }

    /** The game's picture: Minecraft.getMainRenderTarget() up to 26.1, GameRenderer.mainRenderTarget() since 26.2. */
    private static com.mojang.blaze3d.pipeline.RenderTarget mainRenderTarget(Minecraft client) throws ReflectiveOperationException {
        try {
            return (com.mojang.blaze3d.pipeline.RenderTarget) Minecraft.class.getMethod("getMainRenderTarget").invoke(client);
        } catch (NoSuchMethodException e) {
            Object renderer = Minecraft.class.getField("gameRenderer").get(client);
            return (com.mojang.blaze3d.pipeline.RenderTarget) renderer.getClass().getMethod("mainRenderTarget").invoke(renderer);
        }
    }

    private static void press(Button button) {
        try {
            for (Method m : button.getClass().getMethods()) {
                if (m.getName().equals("onPress") && m.getParameterCount() <= 1) {
                    m.invoke(button, new Object[m.getParameterCount()]);
                    return;
                }
            }
        } catch (ReflectiveOperationException e) {
            log("event confirm_failed " + e);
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
