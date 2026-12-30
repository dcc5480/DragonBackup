package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;

import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Command permission checks for Minecraft 26.4+ on Forge. The game refuses to start with a command
 * whose requirement is a plain predicate, because it also asks for the requirement without a
 * command source: for the commands a player is offered, and while it reads data pack functions.
 * Forge has no kind of requirement that says which player it is about: a mixin adds it. See build.gradle. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(CommandSourceStack source, int level) {
        return source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(level)));
    }

    /** By player where the game says who it is, else by op level (OpLevelRequirement); the command checks again when it runs. */
    public static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse, Predicate<IntPredicate> offered) {
        return OpLevelRequirement.of(canUse, offered);
    }
}
