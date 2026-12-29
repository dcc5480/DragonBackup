package io.github.dcc5480.dragonbackup.compat;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ServerPlayerSuggestionContext;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionProviderCheck;
import net.neoforged.neoforge.server.permission.handler.NeoPermissionProviderCheck;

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

    /** The command's requirement. Without a source or a player to ask about, it passes: the command checks again when it runs.
     * NeoForge's builds for 26.4 itself do not have their own kind yet: there everyone is offered the command. */
    public static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse) {
        try {
            return ByPlayer.requirement(canUse);
        } catch (NoClassDefFoundError e) {
            return PermissionProviderCheck.ALWAYS_PASS.cast();
        }
    }

    /** Apart, so that PermissionCompat loads without NeoPermissionProviderCheck. */
    private static final class ByPlayer {
        static Predicate<CommandSourceStack> requirement(Predicate<CommandSourceStack> canUse) {
            return new NeoPermissionProviderCheck<>(asked -> {
                if (asked instanceof CommandSourceStack source) {
                    return canUse.test(source);
                }
                return !(asked instanceof ServerPlayerSuggestionContext context && context.entity() instanceof ServerPlayer player)
                    || canUse.test(player.createCommandSourceStack());
            });
        }
    }
}
