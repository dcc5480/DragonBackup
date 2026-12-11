package io.github.dcc5480.dragonbackup.mixin.watchdog;

import io.github.dcc5480.dragonbackup.SaveKeepAlive;
import net.minecraft.server.dedicated.DedicatedServerWatchdog;
import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla's watchdog (max-tick-time) is shown the server's next tick time plus the time the
 * save before a backup has taken, while that save runs (SaveKeepAlive.nextTickTime), so a
 * long save is not taken for a hung server; outside it, and after SaveKeepAlive.MAX_MS, it
 * reads the real one.
 */
@Mixin(DedicatedServerWatchdog.class)
public class DedicatedServerWatchdogMixin {
    @Redirect(method = "run", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/dedicated/MinecraftDedicatedServer;getServerStartTime()J"))
    private long dragonbackupNextTickTime(MinecraftDedicatedServer server) {
        return SaveKeepAlive.nextTickTime(server.getServerStartTime());
    }
}
