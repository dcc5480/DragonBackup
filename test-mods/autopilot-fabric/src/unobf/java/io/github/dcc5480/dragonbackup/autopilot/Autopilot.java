package io.github.dcc5480.dragonbackup.autopilot;

import io.github.dcc5480.dragonbackup.compat.SingleplayerCompat;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a Minecraft 26.x singleplayer client in Mojang names, controlled by
 * the test harness (same protocol as src/main's Autopilot): the harness writes "<id> <op> <argument>" to
 * autopilot/request.txt, with ops open_world, command, leave_world and quit; each runs once
 * on the client thread and is acknowledged in the log as "[Autopilot] ack <id> ok|error",
 * and state changes are logged as "[Autopilot] event title_screen|joined|left".
 */
public final class Autopilot {
    private static final Path REQUEST = Paths.get("autopilot", "request.txt");
    private static long lastRequestId = 0;
    private static boolean announcedTitle;
    private static boolean inWorld;
    private static int tickCounter;

    private Autopilot() {
    }

    public static void tick(Minecraft client) {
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
                    client.player.connection.sendCommand(argument.startsWith("/") ? argument.substring(1) : argument);
                    break;
                case "leave_world":
                    SingleplayerCompat.leaveToTitle(client);
                    break;
                case "screenshot":  // saved to screenshots/, as F2 does
                    net.minecraft.client.Screenshot.grab(client.gameDirectory, mainRenderTarget(client), message -> { });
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

    /**
     * The game's picture: Minecraft.getMainRenderTarget() on 26.1, GameRenderer.mainRenderTarget()
     * since 26.2 (by name: these versions are not obfuscated).
     */
    private static com.mojang.blaze3d.pipeline.RenderTarget mainRenderTarget(Minecraft client) throws ReflectiveOperationException {
        try {
            return (com.mojang.blaze3d.pipeline.RenderTarget) Minecraft.class.getMethod("getMainRenderTarget").invoke(client);
        } catch (NoSuchMethodException e) {
            Object renderer = Minecraft.class.getField("gameRenderer").get(client);
            return (com.mojang.blaze3d.pipeline.RenderTarget) renderer.getClass().getMethod("mainRenderTarget").invoke(renderer);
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
        System.out.println("[Autopilot] " + message);
        System.out.flush();
    }
}
