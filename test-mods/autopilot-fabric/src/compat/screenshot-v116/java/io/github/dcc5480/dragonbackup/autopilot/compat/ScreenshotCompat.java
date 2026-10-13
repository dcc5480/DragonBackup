package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.ScreenshotUtils;

/** Saves a screenshot to screenshots/, as F2 does: Minecraft 1.16. */
final class ScreenshotCompat {
    private ScreenshotCompat() {
    }

    static void take(MinecraftClient client) {
        ScreenshotUtils.saveScreenshot(client.runDirectory, client.getWindow().getFramebufferWidth(), client.getWindow().getFramebufferHeight(),
            client.getFramebuffer(), message -> { });
    }
}
