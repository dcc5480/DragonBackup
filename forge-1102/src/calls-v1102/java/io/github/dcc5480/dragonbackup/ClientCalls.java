package io.github.dcc5480.dragonbackup;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.client.event.GuiOpenEvent;

/** Client calls whose names differ between the 1.8.9-1.12.2 builds (Minecraft 1.10.2). Only loaded on clients. */
final class ClientCalls {
    private ClientCalls() {
    }

    static FontRenderer font() {
        return Minecraft.getMinecraft().fontRendererObj;
    }

    /** The screen the game is about to show. */
    static GuiScreen opening(GuiOpenEvent event) {
        return event.getGui();
    }

    static void openInstead(GuiOpenEvent event, GuiScreen screen) {
        event.setGui(screen);
    }
}
