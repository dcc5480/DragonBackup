package io.github.dcc5480.dragonbackup.compat;

import io.github.dcc5480.dragonbackup.platform.Position;
import java.nio.file.Path;
import net.minecraft.command.CommandSource;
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

    /** Where a command's source is: the block (coordinates rounded down) and its dimension's id. */
    public static Position position(CommandSource source) {
        return new Position((int) Math.floor(source.getPosition().x), (int) Math.floor(source.getPosition().y),
            (int) Math.floor(source.getPosition().z), String.valueOf(DimensionType.getName(source.getLevel().getDimension().getType())));
    }

    /** The overworld's game time in ticks (what the scheduler counts). */
    public static long gameTime(MinecraftServer server) {
        return server.getLevel(DimensionType.OVERWORLD).getGameTime();
    }
}
