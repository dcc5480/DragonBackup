package io.github.dcc5480.dragonbackup.mixin;

import io.github.dcc5480.dragonbackup.FabricHooks;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs deferred restore swaps at the end of {@code MinecraftServer.stopServer()}: the worlds
 * are saved and every region file and session lock is closed by then. (Fabric API's
 * lifecycle events are not a substitute: the legacy stop callback on 1.14 fires at the
 * start of shutdown, before the world is saved.)
 */
@Mixin(MinecraftServer.class)
public class MinecraftServerMixin {
    /** Before the worlds are saved: a backup still copying them is stopped. */
    @Inject(method = "stopServer", at = @At("HEAD"))
    private void dragonbackupStopping(CallbackInfo info) {
        FabricHooks.onServerStopping((MinecraftServer) (Object) this);
    }

    @Inject(method = "stopServer", at = @At("TAIL"))
    private void dragonbackupShutdownComplete(CallbackInfo info) {
        FabricHooks.onServerShutdownComplete((MinecraftServer) (Object) this);
    }
}
