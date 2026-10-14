package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.dimension.DimensionType;

import java.nio.file.Path;

/**
 * Minecraft 1.14-1.15 implementations of APIs that changed between versions.
 *
 * Gradle compiles exactly one compat source folder per target version (see build.gradle),
 * so these are direct calls that Loom remaps. Never look these members up by name with
 * reflection: at runtime every Minecraft member has an intermediary name (method_NNNN).
 */
public final class VersionCompat {
    private VersionCompat() {
    }

    /** Absolute, normalized directory of the world the server is running. */
    public static Path worldRoot(MinecraftServer server) {
        return server.getWorld(DimensionType.OVERWORLD).getSaveHandler().getWorldDir()
            .toPath().toAbsolutePath().normalize();
    }

    /** A world's dimension id, such as minecraft:the_nether. */
    public static String dimension(net.minecraft.server.world.ServerWorld world) {
        return String.valueOf(DimensionType.getId(world.getDimension().getType()));
    }
}
