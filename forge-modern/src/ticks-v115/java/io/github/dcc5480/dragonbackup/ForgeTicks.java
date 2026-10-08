package io.github.dcc5480.dragonbackup;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

/** Tick events with a phase, on Forge's main event bus (Forge 31-55, Minecraft 1.15-1.21.5). */
final class ForgeTicks {
    private ForgeTicks() {
    }

    static void afterServerTick(Runnable action) {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                action.run();
            }
        });
    }

    /** Only called on clients. */
    static void afterClientTick(Runnable action) {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (event.phase == TickEvent.Phase.END) {
                action.run();
            }
        });
    }
}
