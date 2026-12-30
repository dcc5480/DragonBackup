package io.github.dcc5480.dragonbackup.compat;

import com.mojang.serialization.MapCodec;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ServerPlayerSuggestionContext;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionProviderCheck;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.PermissionSetSupplier;

import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** A command's requirement in the game's own kind (Minecraft 26.4+), which is told only what permissions
 * someone has, not who they are: for Forge, and NeoForge's first builds. A mixin (PermissionProviderCheckMixin)
 * has it asked about the player first, where the game knows them. See build.gradle. */
public final class OpLevelRequirement implements PermissionCheck {
    private final Predicate<CommandSourceStack> canUse;
    /** Whether the command is offered, given which op levels someone has. */
    private final Predicate<IntPredicate> offered;

    private OpLevelRequirement(Predicate<CommandSourceStack> canUse, Predicate<IntPredicate> offered) {
        this.canUse = canUse;
        this.offered = offered;
    }

    static Predicate<CommandSourceStack> of(Predicate<CommandSourceStack> canUse, Predicate<IntPredicate> offered) {
        return new PermissionProviderCheck<>(new OpLevelRequirement(canUse, offered));
    }

    /** The answer for the one the game asks about, from the mixin; null, to go by op level alone, when the
     * requirement is another command's, the game does not say who it is, or anything here fails. */
    public static Boolean byPlayer(Object requirement, PermissionSetSupplier asked) {
        try {
            if (!(((PermissionProviderCheck<?>) requirement).test() instanceof OpLevelRequirement ours)) {
                return null;
            }
            if (asked instanceof CommandSourceStack source) {
                return ours.canUse.test(source);
            }
            // The commands offered to a player while typing.
            return asked instanceof ServerPlayerSuggestionContext context && context.entity() instanceof ServerPlayer player
                ? ours.canUse.test(player.createCommandSourceStack()) : null;
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    @Override
    public boolean check(PermissionSet permissions) {
        return offered.test(level -> permissions.hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(level))));
    }

    /** Only for writing a requirement to a file, which the game does with those of its data packs. */
    @Override
    public MapCodec<? extends PermissionCheck> codec() {
        return PermissionCheck.AlwaysPass.MAP_CODEC;
    }
}
