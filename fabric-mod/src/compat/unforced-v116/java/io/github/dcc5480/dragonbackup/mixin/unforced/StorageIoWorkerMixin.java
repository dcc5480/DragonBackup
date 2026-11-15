package io.github.dcc5480.dragonbackup.mixin.unforced;

import io.github.dcc5480.dragonbackup.UnforcedSave;
import net.minecraft.world.storage.StorageIoWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/**
 * In the save before a backup, the wait for a storage's writes is waited for off the server
 * thread (UnforcedSave); 1.16's wait always ends with the force, which
 * RegionBasedStorageMixin then skips.
 */
@Mixin(StorageIoWorker.class)
public abstract class StorageIoWorkerMixin {
    @Inject(method = "completeAll()Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"), cancellable = true)
    private void dragonbackupDeferWrites(CallbackInfoReturnable<CompletableFuture<Void>> info) {
        if (UnforcedSave.deferring()) {
            StorageIoWorker worker = (StorageIoWorker) (Object) this;
            info.setReturnValue(UnforcedSave.defer(worker::completeAll));
        }
    }
}
