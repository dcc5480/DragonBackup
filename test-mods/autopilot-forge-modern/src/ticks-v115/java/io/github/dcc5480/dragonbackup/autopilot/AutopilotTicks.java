package io.github.dcc5480.dragonbackup.autopilot;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

/** Client ticks with a phase, on Forge's main event bus (Forge 28-55, Minecraft 1.14.4-1.21.5). */
final class AutopilotTicks {
    private AutopilotTicks() {
    }

    static void afterClientTick(Runnable action) {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                action.run();
            }
        });
    }
}
