package io.github.dcc5480.dragonbackup.mixin.unforced;

import io.github.dcc5480.dragonbackup.UnforcedSave;
import net.minecraft.world.chunk.storage.IOWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/**
 * In the save before a backup, the wait for a storage's writes is waited for off the server
 * thread (UnforcedSave); 1.16's wait always ends with the force, which RegionFileCacheMixin
 * then skips. The target is synchronize() by its runtime (SRG) name.
 */
@Mixin(IOWorker.class)
public abstract class IOWorkerMixin {
    @Inject(method = "func_227088_a_()Ljava/util/concurrent/CompletableFuture;", remap = false, at = @At("HEAD"), cancellable = true)
    private void dragonbackupDeferWrites(CallbackInfoReturnable<CompletableFuture<Void>> info) {
        if (UnforcedSave.deferring()) {
            IOWorker worker = (IOWorker) (Object) this;
            info.setReturnValue(UnforcedSave.defer(worker::synchronize));
        }
    }
}
