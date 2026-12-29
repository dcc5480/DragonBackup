package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;

import java.util.function.Predicate;

/** Command permission checks before Minecraft 1.21.11 (numeric levels), in Mojang names. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(CommandSourceStack source, int level) {
        return source.hasPermission(level);
    }

    /** The command's requirement (before Minecraft 26.4, any predicate). */
    public static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse) {
        return canUse;
    }
}
