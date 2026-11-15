package io.github.dcc5480.dragonbackup.mixin.unforced;

import io.github.dcc5480.dragonbackup.UnforcedSave;
import net.minecraft.world.storage.StorageIoWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/**
 * In the save before a backup, the wait for a storage's writes that ends with forcing its
 * region files to the disk is waited for off the server thread, without the force
 * (UnforcedSave). Not applied on 1.17, which this jar also runs: there it keeps its force.
 * The target is completeAll(boolean) by its runtime (intermediary) name, the same from 1.17.1
 * to 1.21.11, with the descriptor, which Loom's remapping drops: 1.17's completeAll() has
 * that name too, and an injection into it would fail.
 */
@Mixin(StorageIoWorker.class)
public abstract class StorageIoWorkerMixin {
    @Inject(method = "method_23698(Z)Ljava/util/concurrent/CompletableFuture;", remap = false, at = @At("HEAD"), cancellable = true)
    private void dragonbackupDeferWrites(boolean sync, CallbackInfoReturnable<CompletableFuture<Void>> info) {
        if (sync && UnforcedSave.deferring()) {
            StorageIoWorker worker = (StorageIoWorker) (Object) this;
            info.setReturnValue(UnforcedSave.defer(() -> worker.completeAll(false)));
        }
    }
}
