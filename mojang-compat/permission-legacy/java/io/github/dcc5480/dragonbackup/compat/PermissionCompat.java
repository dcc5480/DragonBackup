package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;

/** Command permission checks before Minecraft 1.21.11 (numeric levels), in Mojang names. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(CommandSourceStack source, int level) {
        return source.hasPermission(level);
    }
}
