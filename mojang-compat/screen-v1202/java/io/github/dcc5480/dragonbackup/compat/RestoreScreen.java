package io.github.dcc5480.dragonbackup.compat;

import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;

/**
 * The restore screen (see {@link SingleplayerRestoreFlow}), Minecraft 1.20.2-1.21.11: what the
 * restore is doing, a progress bar and Cancel while it is prepared over the paused world;
 * then, out of the world while it is swapped in, the message alone. Escape does not close it.
 */
public final class RestoreScreen extends Screen {
    private Button cancel;

    public RestoreScreen() {
        super(ChatCompat.literal(SingleplayerRestoreFlow.title()));
    }

    @Override
    protected void init() {
        cancel = addRenderableWidget(Button.builder(ChatCompat.literal("Cancel"), button -> SingleplayerRestoreFlow.cancel())
            .bounds(width / 2 - 75, height / 2 + 24, 150, 20).build());
        tick();
    }

    @Override
    public void tick() {
        if (cancel != null) {
            cancel.visible = SingleplayerRestoreFlow.coversWorld();
            cancel.active = SingleplayerRestoreFlow.cancellable();
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        super.render(graphics, mouseX, mouseY, delta);  // the background too, from 1.20.2
        int middle = width / 2;
        graphics.drawCenteredString(font, SingleplayerRestoreFlow.title(), middle, height / 2 - 34, 0xFFFFFFFF);
        String detail = SingleplayerRestoreFlow.detail();
        if (!detail.isEmpty()) {
            graphics.drawCenteredString(font, detail, middle, height / 2 - 18, 0xFFA0A0A0);
        }
        double progress = SingleplayerRestoreFlow.progress();
        if (progress >= 0) {
            int barWidth = Math.min(240, width - 40);
            int left = middle - barWidth / 2;
            int top = height / 2 - 4;
            graphics.fill(left - 1, top - 1, left + barWidth + 1, top + 9, 0xFFFFFFFF);
            graphics.fill(left, top, left + barWidth, top + 8, 0xFF000000);
            graphics.fill(left + 1, top + 1, left + 1 + (int) Math.round((barWidth - 2) * Math.min(1.0, progress)), top + 7, 0xFFFFFFFF);
        }
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
