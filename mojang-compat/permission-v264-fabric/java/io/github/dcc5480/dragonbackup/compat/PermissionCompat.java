package io.github.dcc5480.dragonbackup.compat;

import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionNode;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;

import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Command permission checks for Minecraft 26.4+ on Fabric. The game refuses to start with a command
 * whose requirement is a plain predicate, because it also asks for the requirement without a
 * command source: for the commands a player is offered, and while it reads data pack functions.
 * Fabric API asks a named permission instead, which this answers. See build.gradle. */
public final class PermissionCompat {
    private static final PermissionNode<Boolean> USE = PermissionNode.of("dragonbackup", "command");
    private static volatile Predicate<CommandSourceStack> check;

    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(CommandSourceStack source, int level) {
        return source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(level)));
    }

    /** The command's requirement. Without a source or a player to ask about, it passes: the command checks again when it runs. */
    public static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse, Predicate<IntPredicate> offered) {
        boolean first = check == null;
        check = canUse;
        if (first) {
            PermissionEvents.ON_REQUEST.register(new PermissionEvents.OnRequest() {
                @Override
                public <T> T handlePermissionRequest(PermissionContext context, PermissionNode<T> node) {
                    return USE.key().equals(node.key()) ? node.cast(allowed(context)) : null;
                }
            });
        }
        return PermissionPredicates.require(USE, true);
    }

    private static boolean allowed(PermissionContext context) {
        CommandSourceStack source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
        if (source == null && context.get(PermissionContext.ENTITY) instanceof ServerPlayer player) {
            source = player.createCommandSourceStack();
        }
        return source == null || check.test(source);
    }
}
