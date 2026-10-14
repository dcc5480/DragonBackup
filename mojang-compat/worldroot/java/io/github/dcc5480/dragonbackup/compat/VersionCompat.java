package io.github.dcc5480.dragonbackup.compat;

import io.github.dcc5480.dragonbackup.platform.Position;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import java.nio.file.Path;

/** The running world's folder and game time (Minecraft 1.16+, Mojang names). */
public final class VersionCompat {
    private VersionCompat() {
    }

    /** Absolute, normalized directory of the world the server is running. */
    public static Path worldRoot(MinecraftServer server) {
        // WorldSavePath.ROOT is "." so the raw result ends in "/."; normalize it away.
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    /** Where a command's source is: the block (coordinates rounded down) and its dimension's id. */
    public static Position position(CommandSourceStack source) {
        return new Position((int) Math.floor(source.getPosition().x), (int) Math.floor(source.getPosition().y),
            (int) Math.floor(source.getPosition().z), Position.fromKey(source.getLevel().dimension()));
    }

    /** The overworld's game time in ticks (what the scheduler counts). */
    public static long gameTime(MinecraftServer server) {
        return server.overworld().getLevelData().getGameTime();
    }
}
