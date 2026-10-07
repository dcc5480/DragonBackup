package io.github.dcc5480.dragonbackup.autopilot;

import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Client tick events for NeoForge 20.5+ (one event per phase). */
final class AutopilotTicks {
    private AutopilotTicks() {
    }

    static void afterClientTick(Runnable action) {
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post event) -> action.run());
    }
}
