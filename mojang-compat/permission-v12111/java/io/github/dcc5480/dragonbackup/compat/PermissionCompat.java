package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;

import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Command permission checks for Minecraft 1.21.11 to 26.3, which replaced numeric levels with
 * permission predicates. See build.gradle. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(CommandSourceStack source, int level) {
        return source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(level)));
    }

    /** The command's requirement (before Minecraft 26.4, any predicate). offered: for loaders that tell only op levels. */
    public static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse, Predicate<IntPredicate> offered) {
        return canUse;
    }
}
