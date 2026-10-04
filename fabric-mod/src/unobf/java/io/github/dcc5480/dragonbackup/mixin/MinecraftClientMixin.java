package io.github.dcc5480.dragonbackup.mixin;

import io.github.dcc5480.dragonbackup.FabricClientHooks;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Drives singleplayer restores on the client thread (leave to title, reopen the world). */
@Mixin(Minecraft.class)
public class MinecraftClientMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void dragonbackupClientTick(CallbackInfo info) {
        FabricClientHooks.clientTick((Minecraft) (Object) this);
    }
}
