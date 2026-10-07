package io.github.dcc5480.dragonbackup;

import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Client tick events for NeoForge 20.5+ (one event per phase). Only loaded on clients. */
final class NeoForgeClientTicks {
    private NeoForgeClientTicks() {
    }

    static void afterClientTick(Runnable action) {
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post event) -> action.run());
    }
}
