package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import java.nio.file.Path;

/** The running world's folder (Minecraft 1.16+, Mojang names). */
public final class VersionCompat {
    private VersionCompat() {
    }

    /** Absolute, normalized directory of the world the server is running. */
    public static Path worldRoot(MinecraftServer server) {
        // WorldSavePath.ROOT is "." so the raw result ends in "/."; normalize it away.
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }
}
