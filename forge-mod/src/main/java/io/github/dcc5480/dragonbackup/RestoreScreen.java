package io.github.dcc5480.dragonbackup;

import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;

import java.util.List;

/**
 * The restore screen (see {@link SingleplayerRestoreFlow}): what the restore is doing, a
 * progress bar and Cancel while it is prepared over the world, then the message alone while
 * it is swapped in. While a restore is prepared it pauses the game once the integrated server
 * runs only the restore's tasks (ServerHold): before 1.14 a paused server runs none of them.
 */
class RestoreScreen extends GuiScreen {
    private GuiButton cancel;

    RestoreScreen() {
    }

    @Override
    @SuppressWarnings("unchecked")
    public void initGui() {
        buttonList.clear();
        cancel = new GuiButton(0, width / 2 - 75, height / 2 + 24, 150, 20, "Cancel");
        if (SingleplayerRestoreFlow.coversWorld()) {
            buttonList.add(cancel);
        }
        updateScreen();
    }

    @Override
    public void updateScreen() {
        if (cancel != null) {
            cancel.enabled = SingleplayerRestoreFlow.cancellable();
            if (!SingleplayerRestoreFlow.coversWorld()) {
                buttonList.remove(cancel);
            }
        }
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button == cancel) {
            SingleplayerRestoreFlow.cancel();
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        FontRenderer font = fontRendererObj;
        int middle = width / 2;
        List<?> lines = font.listFormattedStringToWidth(SingleplayerRestoreFlow.title(), width - 40);
        int y = height / 2 - 34 - (lines.size() - 1) * (font.FONT_HEIGHT + 2);
        for (Object line : lines) {
            drawCenteredString(font, (String) line, middle, y, 0xFFFFFF);
            y += font.FONT_HEIGHT + 2;
        }
        String detail = SingleplayerRestoreFlow.detail();
        if (!detail.isEmpty()) {
            drawCenteredString(font, detail, middle, height / 2 - 18, 0xA0A0A0);
        }
        double progress = SingleplayerRestoreFlow.progress();
        if (progress >= 0) {
            int barWidth = Math.min(240, width - 40);
            int left = middle - barWidth / 2;
            int top = height / 2 - 4;
            drawRect(left - 1, top - 1, left + barWidth + 1, top + 9, 0xFFFFFFFF);
            drawRect(left, top, left + barWidth, top + 8, 0xFF000000);
            drawRect(left + 1, top + 1, left + 1 + (int) Math.round((barWidth - 2) * Math.min(1.0, progress)), top + 7, 0xFFFFFFFF);
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    /**
     * While a restore is prepared, once the server runs only its tasks (ServerHold): the world
     * stands still. Then once the world is to close: the integrated server then skips its ticks,
     * and a server behind (a large pack) ends its run of ticks to catch up at once; it looks for
     * the request to stop only between those runs, which in a lagging pack can take tens of
     * seconds of ticks.
     */
    @Override
    public boolean doesGuiPauseGame() {
        return ServerHold.held() || SingleplayerRestoreFlow.waiting();
    }

    @Override
    protected void keyTyped(char typed, int key) {
        // Escape would close it: it stays until the restore is done.
    }
}
