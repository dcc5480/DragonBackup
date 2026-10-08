package io.github.dcc5480.dragonbackup.autopilot;

import net.minecraftforge.event.TickEvent;

/** Client ticks for Forge 56+ (Minecraft 1.21.6+): one event per phase, each with its own bus. */
final class AutopilotTicks {
    private AutopilotTicks() {
    }

    static void afterClientTick(Runnable action) {
        TickEvent.ClientTickEvent.Post.BUS.addListener(event -> action.run());
    }
}
