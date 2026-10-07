package io.github.dcc5480.dragonbackup.compat;

import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.dimension.DimensionType;

/** The running world's folder and game time (Minecraft 1.15, Forge's names). */
public final class VersionCompat {
    private VersionCompat() {
    }

    /** Absolute, normalized directory of the world the server is running. */
    public static Path worldRoot(MinecraftServer server) {
        return server.getLevel(DimensionType.OVERWORLD).getLevelStorage().getFolder().toPath().toAbsolutePath().normalize();
    }

    /** The overworld's game time in ticks (what the scheduler counts). */
    public static long gameTime(MinecraftServer server) {
        return server.getLevel(DimensionType.OVERWORLD).getGameTime();
    }
}
