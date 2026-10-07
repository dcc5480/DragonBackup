package io.github.dcc5480.dragonbackup;

import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.TickEvent;

/** Client tick events for NeoForge 20.2-20.4 (one event with a phase). Only loaded on clients. */
final class NeoForgeClientTicks {
    private NeoForgeClientTicks() {
    }

    static void afterClientTick(Runnable action) {
        NeoForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                action.run();
            }
        });
    }
}
