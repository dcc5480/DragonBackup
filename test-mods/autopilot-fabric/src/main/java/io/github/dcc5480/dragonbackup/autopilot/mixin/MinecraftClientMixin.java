package io.github.dcc5480.dragonbackup.autopilot.mixin;

import io.github.dcc5480.dragonbackup.autopilot.Autopilot;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftClient.class)
public class MinecraftClientMixin {
    @Inject(method = "tick", at = @At("TAIL"))
    private void dragonbackupAutopilotTick(CallbackInfo info) {
        Autopilot.tick((MinecraftClient) (Object) this);
    }
}
