package io.github.dcc5480.dragonbackup;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.play.server.S02PacketChat;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.WorldServer;

/** Game calls whose MCP names differ between the builds of the 1.12.2 sources (Minecraft 1.8.9). */
final class VersionCalls {
    static final String MINECRAFT_VERSIONS = "[1.8.9]";
    static final String DEPENDENCIES = "required-after:Forge";  // Forge's mod id before 1.12

    private VersionCalls() {
    }

    static WorldServer overworld(MinecraftServer server) {
        return server.worldServerForDimension(0);
    }

    /** Writes the queued chunk saves out, as /save-all flush does. */
    static void flushToDisk(WorldServer world) {
        world.flush();
    }

    /** Shows a line above the player's hotbar (the action bar: a chat packet of type 2). */
    static void actionBar(EntityPlayerMP player, IChatComponent text) {
        player.playerNetServerHandler.sendPacket(new S02PacketChat(text, (byte) 2));
    }
}
