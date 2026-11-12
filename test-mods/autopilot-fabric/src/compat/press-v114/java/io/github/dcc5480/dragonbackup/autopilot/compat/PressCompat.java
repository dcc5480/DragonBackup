package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Element;
import net.minecraft.client.gui.widget.ButtonWidget;

/** Pressing a button on the current screen, Minecraft 1.14-1.15 (labels are strings). */
public final class PressCompat {
    private PressCompat() {
    }

    /** Presses the active button labelled {@code label}; false if the screen has none. */
    public static boolean press(MinecraftClient client, String label) {
        if (client.currentScreen == null) {
            return false;
        }
        for (Element element : client.currentScreen.children()) {
            if (element instanceof ButtonWidget && ((ButtonWidget) element).active && label.equals(((ButtonWidget) element).getMessage())) {
                ((ButtonWidget) element).onPress();
                return true;
            }
        }
        return false;
    }
}
