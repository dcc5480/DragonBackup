package io.github.dcc5480.dragonbackup;

import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiScreen;

import java.util.List;

/** A message and no buttons, while a singleplayer restore swaps the world in (see {@link SingleplayerRestoreFlow}). */
class RestoreScreen extends GuiScreen {
    private final String text;

    RestoreScreen(String text) {
        this.text = text;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        FontRenderer font = ClientCalls.font();  // the field's name differs between the 1.8.9-1.12.2 builds
        List<?> lines = font.listFormattedStringToWidth(text, width - 40);
        int y = height / 2 - lines.size() * (font.FONT_HEIGHT + 2) / 2;
        for (Object line : lines) {
            drawCenteredString(font, (String) line, width / 2, y, 0xFFFFFF);
            y += font.FONT_HEIGHT + 2;
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    @Override
    protected void keyTyped(char typed, int key) {
        // Escape would bring up the title screen: this one stays until the restore is done.
    }
}
