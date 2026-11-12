package io.github.dcc5480.dragonbackup.autopilot;

import io.github.dcc5480.dragonbackup.autopilot.compat.ClientCompat;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Test-only driver for a singleplayer client, controlled by the test harness.
 *
 * The harness writes one request at a time to autopilot/request.txt as
 * "<id> <op> <argument>"; ops are open_world, command, leave_world, quit, lan ("<port>" or
 * "<port> commands": open the world to LAN, with commands for those who join),
 * server_command (run a command as the server), connect ("<host> <port>": join a server
 * from the title screen; Minecraft 1.14 only), screenshot (save one to screenshots/, as
 * F2 does), press ("<label>": press that button on the current screen) and screen (the ack
 * names the current screen's class). Each request
 * runs once on the client thread, and the result is printed to the log as
 * "[Autopilot] ack <id> ok|error <detail>". State changes are printed as
 * "[Autopilot] event title_screen|joined|left". Everything else (chat, backup results)
 * is read from the normal client log by the harness.
 */
public final class Autopilot {
    private static final Path REQUEST = Paths.get("autopilot", "request.txt");
    private static long lastRequestId = 0;
    private static boolean announcedTitle;
    private static boolean inWorld;
    private static int tickCounter;

    private Autopilot() {
    }

    public static void tick(MinecraftClient client) {
        // Not while the game still loads its resources behind the loading overlay: a world
        // joined then can have blocks without models yet (1.14 crashes rendering them).
        if (client.currentScreen instanceof TitleScreen && client.getOverlay() == null && !announcedTitle) {
            announcedTitle = true;
            log("event title_screen");
        }
        boolean nowInWorld = ClientCompat.isInWorld(client);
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
                    ClientCompat.openWorld(client, argument);
                    break;
                case "command":
                    ClientCompat.sendCommand(client, argument.startsWith("/") ? argument.substring(1) : argument);
                    break;
                case "leave_world":
                    ClientCompat.leaveWorld(client);
                    break;
                case "lan": {
                    String[] lan = argument.split(" ");
                    ClientCompat.openToLan(client, Integer.parseInt(lan[0]), lan.length > 1 && lan[1].equals("commands"));
                    break;
                }
                case "connect": {
                    String[] address = argument.split(" ");
                    ClientCompat.connect(client, address[0], Integer.parseInt(address[1]));
                    break;
                }
                case "server_command":
                    ClientCompat.serverCommand(client, argument);
                    break;
                case "screenshot":
                    ClientCompat.screenshot(client);
                    break;
                case "press":
                    if (!ClientCompat.press(client, argument)) {
                        log("ack " + id + " error no active button " + argument);
                        return;
                    }
                    break;
                case "screen":
                    log("ack " + id + " ok screen " + ClientCompat.screen(client));
                    return;
                case "quit":
                    client.scheduleStop();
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
        System.out.println("[Autopilot] " + message);
        System.out.flush();
    }
}
