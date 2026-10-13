package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.ScreenshotRecorder;

/** Saves a screenshot to screenshots/, as F2 does: Minecraft 1.17 and later. */
final class ScreenshotCompat {
    private ScreenshotCompat() {
    }

    static void take(MinecraftClient client) {
        ScreenshotRecorder.saveScreenshot(client.runDirectory, client.getFramebuffer(), message -> { });
    }
}
