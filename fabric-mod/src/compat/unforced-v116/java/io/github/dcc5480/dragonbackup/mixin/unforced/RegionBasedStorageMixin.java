package io.github.dcc5480.dragonbackup.mixin.unforced;

import io.github.dcc5480.dragonbackup.UnforcedSave;
import net.minecraft.world.storage.RegionBasedStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Skips forcing the open region files to the disk at the end of a wait UnforcedSave deferred. */
@Mixin(RegionBasedStorage.class)
public abstract class RegionBasedStorageMixin {
    @Inject(method = "method_26982", at = @At("HEAD"), cancellable = true)
    private void dragonbackupSkipForce(CallbackInfo info) {
        if (UnforcedSave.skipForce()) {
            info.cancel();
        }
    }
}
