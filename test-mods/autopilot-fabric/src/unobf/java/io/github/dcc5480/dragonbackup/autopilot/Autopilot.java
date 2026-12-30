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
 * autopilot/request.txt, with ops open_world, command, leave_world, screenshot, press, screen, keys, key and quit; each runs once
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
                case "offered":  // whether the server offers a command while typing
                    log("ack " + id + " ok offered " + (offeredCommands(client.player.connection).getRoot().getChild(argument) != null));
                    return;
                case "leave_world":
                    SingleplayerCompat.leaveToTitle(client);
                    break;
                case "screenshot":  // saved to screenshots/, as F2 does
                    net.minecraft.client.Screenshot.grab(client.gameDirectory, mainRenderTarget(client), message -> { });
                    break;
                case "press":
                    if (!press(screen(client), argument)) {
                        log("ack " + id + " error no active button " + argument);
                        return;
                    }
                    break;
                case "keys": {
                    // The names of every key binding, the game's and the mods' (for "key").
                    StringBuilder names = new StringBuilder();
                    for (net.minecraft.client.KeyMapping mapping : client.options.keyMappings) {
                        names.append(names.length() == 0 ? "" : ",").append(mapping.getName());
                    }
                    log("ack " + id + " ok keys " + names);
                    return;
                }
                case "key": {
                    // Presses a key binding once by its name, as pressing its key does.
                    net.minecraft.client.KeyMapping mapping = net.minecraft.client.KeyMapping.get(argument);
                    if (mapping == null) {
                        log("ack " + id + " error no key binding " + argument);
                        return;
                    }
                    net.minecraft.client.KeyMapping.click(com.mojang.blaze3d.platform.InputConstants.getKey(mapping.saveString()));
                    break;
                }
                case "screen":
                    Object screen = screen(client);
                    log("ack " + id + " ok screen " + (screen == null ? "none" : screen.getClass().getSimpleName()));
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

    /** The commands the server offers: kept by the connection, inside a box of the game's own from 26.4. */
    private static com.mojang.brigadier.CommandDispatcher<?> offeredCommands(Object holder) throws IllegalAccessException {
        for (Class<?> type = holder.getClass(); type != null; type = type.getSuperclass()) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                boolean box = field.getType().getSimpleName().equals("SuggestionBox") && field.getType() != type;
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())
                    || !box && field.getType() != com.mojang.brigadier.CommandDispatcher.class) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(holder);
                return box ? offeredCommands(value) : (com.mojang.brigadier.CommandDispatcher<?>) value;
            }
        }
        throw new IllegalStateException("no commands in " + holder.getClass().getName());
    }

    /** Presses the screen's active button labelled {@code label} (as Enter would); false if it has none. */
    private static boolean press(Object screen, String label) {
        if (!(screen instanceof net.minecraft.client.gui.screens.Screen)) {
            return false;
        }
        for (Object element : ((net.minecraft.client.gui.screens.Screen) screen).children()) {
            if (element instanceof net.minecraft.client.gui.components.Button) {
                net.minecraft.client.gui.components.Button button = (net.minecraft.client.gui.components.Button) element;
                if (button.active && label.equals(button.getMessage().getString())) {
                    button.onPress(new net.minecraft.client.input.MouseButtonInfo(0, 0));
                    return true;
                }
            }
        }
        return false;
    }

    /** The screen up, or null: Minecraft.screen on 26.1, Gui.screen() since 26.2 (by name, as below). */
    private static Object screen(Minecraft client) throws ReflectiveOperationException {
        try {
            return Minecraft.class.getField("screen").get(client);
        } catch (NoSuchFieldException e) {
            Object gui = Minecraft.class.getField("gui").get(client);
            return gui.getClass().getMethod("screen").invoke(gui);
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
