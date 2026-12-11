package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.ScreenshotUtils;

/** Saves a screenshot to screenshots/, as F2 does: Minecraft 1.14-1.15 (Yarn had not named the method yet). */
final class ScreenshotCompat {
    private ScreenshotCompat() {
    }

    static void take(MinecraftClient client) {
        ScreenshotUtils.method_1659(client.runDirectory, client.window.getFramebufferWidth(), client.window.getFramebufferHeight(),
            client.getFramebuffer(), message -> { });
    }
}
