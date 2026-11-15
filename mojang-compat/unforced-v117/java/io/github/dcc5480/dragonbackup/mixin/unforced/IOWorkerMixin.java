package io.github.dcc5480.dragonbackup.mixin.unforced;

import io.github.dcc5480.dragonbackup.UnforcedSave;
import net.minecraft.world.level.chunk.storage.IOWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/**
 * In the save before a backup, the wait for a storage's writes that ends with forcing its
 * region files to the disk is waited for off the server thread, without the force
 * (UnforcedSave). The target is named as it is at runtime, unmapped: synchronize where the
 * game runs on Mojang's names (NeoForge, Forge 1.20.6+, Fabric 26), m_182498_ (its SRG name
 * since 1.17) on Forge 1.17-1.20.4; only one is there, so only one applies.
 */
@Mixin(IOWorker.class)
public abstract class IOWorkerMixin {
    @Inject(method = {"synchronize(Z)Ljava/util/concurrent/CompletableFuture;", "m_182498_(Z)Ljava/util/concurrent/CompletableFuture;"},
            remap = false, at = @At("HEAD"), cancellable = true)
    private void dragonbackupDeferWrites(boolean flush, CallbackInfoReturnable<CompletableFuture<Void>> info) {
        if (flush && UnforcedSave.deferring()) {
            IOWorker worker = (IOWorker) (Object) this;
            info.setReturnValue(UnforcedSave.defer(() -> worker.synchronize(false)));
        }
    }
}
