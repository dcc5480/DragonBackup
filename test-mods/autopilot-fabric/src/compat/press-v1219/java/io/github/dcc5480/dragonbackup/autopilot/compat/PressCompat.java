package io.github.dcc5480.dragonbackup.autopilot.compat;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Element;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.input.KeyInput;

/** Pressing a button on the current screen, Minecraft 1.21.9+ (a press comes from an input: Enter here). */
public final class PressCompat {
    private PressCompat() {
    }

    /** Presses the active button labelled {@code label}; false if the screen has none. */
    public static boolean press(MinecraftClient client, String label) {
        if (client.currentScreen == null) {
            return false;
        }
        for (Element element : client.currentScreen.children()) {
            if (element instanceof ButtonWidget && ((ButtonWidget) element).active && label.equals(((ButtonWidget) element).getMessage().getString())) {
                ((ButtonWidget) element).onPress(new KeyInput(257, 0, 0));
                return true;
            }
        }
        return false;
    }
}
