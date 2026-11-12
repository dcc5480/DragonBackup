package io.github.dcc5480.dragonbackup.compat;

import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.util.math.MatrixStack;

/**
 * The restore screen (see {@link SingleplayerRestoreFlow}), Minecraft 1.17-1.18: what the
 * restore is doing, a progress bar and Cancel while it is prepared over the paused world;
 * then, out of the world while it is swapped in, the message alone. Escape does not close it.
 */
public final class RestoreScreen extends Screen {
    private ButtonWidget cancel;

    public RestoreScreen() {
        super(ChatCompat.literal(SingleplayerRestoreFlow.title()));
    }

    @Override
    protected void init() {
        cancel = addDrawableChild(new ButtonWidget(width / 2 - 75, height / 2 + 24, 150, 20, ChatCompat.literal("Cancel"),
            button -> SingleplayerRestoreFlow.cancel()));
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
    public void render(MatrixStack matrices, int mouseX, int mouseY, float delta) {
        renderBackground(matrices);
        int middle = width / 2;
        drawCenteredText(matrices, textRenderer, SingleplayerRestoreFlow.title(), middle, height / 2 - 34, 0xFFFFFF);
        String detail = SingleplayerRestoreFlow.detail();
        if (!detail.isEmpty()) {
            drawCenteredText(matrices, textRenderer, detail, middle, height / 2 - 18, 0xA0A0A0);
        }
        double progress = SingleplayerRestoreFlow.progress();
        if (progress >= 0) {
            int barWidth = Math.min(240, width - 40);
            int left = middle - barWidth / 2;
            int top = height / 2 - 4;
            fill(matrices, left - 1, top - 1, left + barWidth + 1, top + 9, 0xFFFFFFFF);
            fill(matrices, left, top, left + barWidth, top + 8, 0xFF000000);
            fill(matrices, left + 1, top + 1, left + 1 + (int) Math.round((barWidth - 2) * Math.min(1.0, progress)), top + 7, 0xFFFFFFFF);
        }
        super.render(matrices, mouseX, mouseY, delta);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
