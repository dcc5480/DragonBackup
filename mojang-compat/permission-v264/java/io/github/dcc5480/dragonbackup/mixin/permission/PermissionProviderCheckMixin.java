package io.github.dcc5480.dragonbackup.mixin.permission;

import io.github.dcc5480.dragonbackup.compat.OpLevelRequirement;
import net.minecraft.server.permissions.PermissionProviderCheck;
import net.minecraft.server.permissions.PermissionSetSupplier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The game's kind of requirement keeps only the permissions of the one it is asked about. For
 * /dragonbackup's own requirement this asks about the player, so that those with a Dragon Backup
 * level are offered it and others are not (OpLevelRequirement). Optional: if it cannot be applied,
 * the command is offered by op level.
 */
@Mixin(PermissionProviderCheck.class)
public abstract class PermissionProviderCheckMixin {
    @Inject(method = "test(Lnet/minecraft/server/permissions/PermissionSetSupplier;)Z", remap = false, at = @At("HEAD"), cancellable = true)
    private void dragonbackupAskAboutThePlayer(PermissionSetSupplier asked, CallbackInfoReturnable<Boolean> info) {
        Boolean answer = OpLevelRequirement.byPlayer(this, asked);
        if (answer != null) {
            info.setReturnValue(answer);
        }
    }
}
