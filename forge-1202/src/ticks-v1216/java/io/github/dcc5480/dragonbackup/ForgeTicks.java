package io.github.dcc5480.dragonbackup;

import net.minecraftforge.event.TickEvent;

/** Tick events for Forge 56+ (Minecraft 1.21.6+): one event per phase, each with its own bus. */
final class ForgeTicks {
    private ForgeTicks() {
    }

    static void afterServerTick(Runnable action) {
        TickEvent.ServerTickEvent.Post.BUS.addListener(event -> action.run());
    }

    /** Only called on clients. */
    static void afterClientTick(Runnable action) {
        TickEvent.ClientTickEvent.Post.BUS.addListener(event -> action.run());
    }
}
