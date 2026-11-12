package io.github.dcc5480.dragonbackup;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.WorldServer;

/** Game calls whose MCP names differ between the 1.10.2 and 1.12.2 builds (Minecraft 1.12.2). */
final class VersionCalls {
    static final String MINECRAFT_VERSIONS = "[1.12.2]";
    static final String DEPENDENCIES = "required-after:forge";

    private VersionCalls() {
    }

    static WorldServer overworld(MinecraftServer server) {
        return server.getWorld(0);
    }

    /** Writes the queued chunk saves out, as /save-all flush does. */
    static void flushToDisk(WorldServer world) {
        world.flushToDisk();
    }

    /**
     * Shows a line above the player's hotbar (the action bar). The client shows only the
     * line's text, without styles, so the § codes stay in the text.
     */
    static void actionBar(EntityPlayerMP player, String message) {
        player.sendStatusMessage(new TextComponentString(message), true);
    }

    /** Disconnects a player, showing them {@code reason}. */
    static void disconnect(EntityPlayerMP player, String reason) {
        player.connection.disconnect(new TextComponentString(reason));
    }
}
