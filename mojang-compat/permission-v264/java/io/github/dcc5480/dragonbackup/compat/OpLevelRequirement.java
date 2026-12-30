package io.github.dcc5480.dragonbackup.compat;

import com.mojang.serialization.MapCodec;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionProviderCheck;
import net.minecraft.server.permissions.PermissionSet;

import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** A command's requirement in the game's own kind (Minecraft 26.4+), which is told only what permissions
 * someone has, not who they are: for Forge, and NeoForge's first builds. See build.gradle. */
final class OpLevelRequirement implements PermissionCheck {
    /** Whether the command is offered, given which op levels someone has. */
    private final Predicate<IntPredicate> offered;

    private OpLevelRequirement(Predicate<IntPredicate> offered) {
        this.offered = offered;
    }

    static Predicate<CommandSourceStack> of(Predicate<IntPredicate> offered) {
        return new PermissionProviderCheck<>(new OpLevelRequirement(offered));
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
