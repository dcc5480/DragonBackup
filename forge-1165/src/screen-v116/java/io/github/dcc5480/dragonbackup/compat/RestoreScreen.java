package io.github.dcc5480.dragonbackup.compat;

import com.mojang.blaze3d.matrix.MatrixStack;
import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.button.Button;

/**
 * The restore screen (see {@link SingleplayerRestoreFlow}), Minecraft 1.16, in Forge's
 * names: what the restore is doing, a progress bar and Cancel while it is prepared over the
 * paused world; then, out of the world while it is swapped in, the message alone. Escape does
 * not close it.
 */
public final class RestoreScreen extends Screen {
    private Button cancel;

    public RestoreScreen() {
        super(ChatCompat.literal(SingleplayerRestoreFlow.title()));
    }

    @Override
    protected void init() {
        cancel = addButton(new Button(width / 2 - 75, height / 2 + 24, 150, 20, ChatCompat.literal("Cancel"), button -> SingleplayerRestoreFlow.cancel()));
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
        centered(matrices, SingleplayerRestoreFlow.title(), height / 2 - 34, 0xFFFFFF);
        String detail = SingleplayerRestoreFlow.detail();
        if (!detail.isEmpty()) {
            centered(matrices, detail, height / 2 - 18, 0xA0A0A0);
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

    /** drawCenteredString became static in 1.16.2, so a jar built for 1.16.5 cannot call it on 1.16.0/1.16.1. */
    private void centered(MatrixStack matrices, String text, int y, int color) {
        font.drawShadow(matrices, text, (width - font.width(text)) / 2f, y, color);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
