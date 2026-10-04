package io.github.dcc5480.dragonbackup;

import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

/** Server lifecycle events for Forge 37+ (Minecraft 1.17+). */
final class ForgeServerEvents {
    private ForgeServerEvents() {
    }

    static void register(Consumer<MinecraftServer> started, Consumer<MinecraftServer> stopped) {
        MinecraftForge.EVENT_BUS.addListener((ServerStartedEvent event) -> started.accept(event.getServer()));
        MinecraftForge.EVENT_BUS.addListener((ServerStoppedEvent event) -> stopped.accept(event.getServer()));
    }

    static MinecraftServer currentServer() {
        return ServerLifecycleHooks.getCurrentServer();
    }
}
