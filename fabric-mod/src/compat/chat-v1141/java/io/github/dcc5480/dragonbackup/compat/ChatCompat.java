package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.ChatFormat;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.ArrayList;
import java.util.List;

/** Chat and command-source calls for Minecraft 1.14.1–1.14.3 (see build.gradle for the version rule). */
public final class ChatCompat {
    private ChatCompat() {
    }

    /** Plain text, as the game's screens and messages take it. */
    public static TextComponent literal(String message) {
        return new TextComponent(message);
    }

    /** Sends a chat line; legacy § formatting codes render as colors. */
    public static void sendToPlayer(ServerPlayerEntity player, String message) {
        player.addChatMessage(styled(message), false);
    }

    /**
     * Shows a line above the player's hotbar (the action bar). The client shows only the
     * line's text, without styles, so the § codes stay in the text (it never wraps).
     */
    public static void sendActionBar(ServerPlayerEntity player, String message) {
        player.addChatMessage(new TextComponent(message), true);
    }

    public static void sendToSource(ServerCommandSource source, String message) {
        source.sendFeedback(styled(message), false);
    }

    /**
     * The format a § code names, or null. ChatFormat.bySectionSignCode(char) is missing in
     * these versions' servers (a server crashed on the first coloured reply), and each
     * format's toString() is its code.
     */
    static ChatFormat format(char code) {
        char lower = Character.toLowerCase(code);
        for (ChatFormat f : ChatFormat.values()) {
            String s = f.toString();
            if (s.length() == 2 && s.charAt(1) == lower) {
                return f;
            }
        }
        return null;
    }

    /**
     * The message with its § codes turned into styles: this version's chat keeps a code's
     * color only on the first line when a message wraps, but a style on every line.
     */
    static TextComponent styled(String message) {
        TextComponent root = new TextComponent("");
        List<ChatFormat> formats = new ArrayList<>();
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            ChatFormat f = c == '\u00a7' && i + 1 < message.length() ? format(message.charAt(i + 1)) : null;
            if (f == null) {
                run.append(c);
                continue;
            }
            i++;
            if (run.length() > 0) {
                root.append(new TextComponent(run.toString()).applyFormat(formats.toArray(new ChatFormat[0])));
                run.setLength(0);
            }
            if (f.isColor() || f == ChatFormat.RESET) {
                formats.clear();
            }
            if (f != ChatFormat.RESET) {
                formats.add(f);
            }
        }
        if (run.length() > 0) {
            root.append(new TextComponent(run.toString()).applyFormat(formats.toArray(new ChatFormat[0])));
        }
        return root;
    }

    public static MinecraftServer server(ServerCommandSource source) {
        return source.getMinecraftServer();
    }
}
