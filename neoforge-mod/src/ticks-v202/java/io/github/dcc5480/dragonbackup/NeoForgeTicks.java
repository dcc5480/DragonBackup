package io.github.dcc5480.dragonbackup;

import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.TickEvent;

/** Server tick events for NeoForge 20.2-20.4 (one event with a phase). */
final class NeoForgeTicks {
    private NeoForgeTicks() {
    }

    static void afterServerTick(Consumer<MinecraftServer> action) {
        NeoForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                action.accept(event.getServer());
            }
        });
    }
}
