package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.neoforged.neoforge.server.permission.handler.NeoPermissionProviderCheck;

import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Command permission checks for Minecraft 26.4+ on NeoForge. The game refuses to start with a command
 * whose requirement is a plain predicate, because it also asks for the requirement without a
 * command source: for the commands a player is offered, and while it reads data pack functions.
 * NeoForge's own kind of requirement passes on whom the game asks about. See build.gradle. */
public final class PermissionCompat {
    private PermissionCompat() {
    }

    public static boolean hasPermissionLevel(CommandSourceStack source, int level) {
        return source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(level)));
    }

    /** The command's requirement. Without a player to ask about, it passes: the command checks again when it runs.
     * NeoForge's builds for 26.4 itself do not have their own kind yet: there it is as on Forge (OpLevelRequirement). */
    public static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse, Predicate<IntPredicate> offered) {
        try {
            return ByPlayer.requirement(canUse);
        } catch (NoClassDefFoundError e) {
            return OpLevelRequirement.of(canUse, offered);
        }
    }

    /** Apart, so that PermissionCompat loads without NeoPermissionProviderCheck. */
    private static final class ByPlayer {
        static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse) {
            return new NeoPermissionProviderCheck<>(asked -> {
                ServerPlayer player = asked.player();
                return player == null || canUse.test(player.createCommandSourceStack());
            });
        }
    }
}
