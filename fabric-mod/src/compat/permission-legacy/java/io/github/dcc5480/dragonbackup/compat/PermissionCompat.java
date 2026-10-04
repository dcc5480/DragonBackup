package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.server.command.ServerCommandSource;

/** Command permission checks for Minecraft 1.14 through 1.21.10. See build.gradle. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(ServerCommandSource source, int level) {
        return source.hasPermissionLevel(level);
    }
}
