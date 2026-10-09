package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.network.ServerPlayerEntity;

/** Player calls for Minecraft 1.16 and later (see build.gradle for the version rule). */
public final class PlayerCompat {
    private PlayerCompat() {
    }

    /** The player's address as Minecraft reports it. */
    public static String ipAddress(ServerPlayerEntity player) {
        return player.getIp();
    }
}
