package io.github.dcc5480.dragonbackup;

import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Server tick events for NeoForge 20.5+ (one event per phase). */
final class NeoForgeTicks {
    private NeoForgeTicks() {
    }

    static void afterServerTick(Consumer<MinecraftServer> action) {
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post event) -> action.accept(event.getServer()));
    }
}
