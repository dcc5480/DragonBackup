package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.command.permission.Permission;
import net.minecraft.command.permission.PermissionLevel;
import net.minecraft.server.command.ServerCommandSource;

/** Command permission checks for Minecraft 1.21.11+, which replaced numeric levels with
 * permission predicates. See build.gradle. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(ServerCommandSource source, int level) {
        return source.getPermissions().hasPermission(new Permission.Level(PermissionLevel.fromLevel(level)));
    }
}
