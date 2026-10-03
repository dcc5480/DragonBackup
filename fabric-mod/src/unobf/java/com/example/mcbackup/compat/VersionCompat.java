package com.example.mcbackup.compat;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import java.nio.file.Path;

/**
 * Minecraft 1.16+ implementations of APIs that changed between versions.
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
        // WorldSavePath.ROOT is "." so the raw result ends in "/."; normalize it away.
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }
}
