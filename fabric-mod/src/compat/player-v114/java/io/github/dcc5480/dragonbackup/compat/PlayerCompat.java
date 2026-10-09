package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.network.ServerPlayerEntity;

/** Player calls for Minecraft 1.14–1.15 (see build.gradle for the version rule). */
public final class PlayerCompat {
    private PlayerCompat() {
    }

    /** The player's address as Minecraft reports it (Yarn names the method wrongly here). */
    public static String ipAddress(ServerPlayerEntity player) {
        return player.getServerBrand();
    }
}
