package io.github.dcc5480.dragonbackup.mixin.unforced;

import io.github.dcc5480.dragonbackup.UnforcedSave;
import net.minecraft.world.chunk.storage.RegionFileCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips forcing the open region files to the disk at the end of a wait UnforcedSave deferred
 * (flush() by its runtime (SRG) name).
 */
@Mixin(RegionFileCache.class)
public abstract class RegionFileCacheMixin {
    @Inject(method = "func_235987_a_()V", remap = false, at = @At("HEAD"), cancellable = true)
    private void dragonbackupSkipForce(CallbackInfo info) {
        if (UnforcedSave.skipForce()) {
            info.cancel();
        }
    }
}
