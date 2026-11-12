package io.github.dcc5480.dragonbackup.compat;

import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.button.Button;

/**
 * The restore screen (see {@link SingleplayerRestoreFlow}), Minecraft 1.14.4-1.15.2, in Forge's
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
        cancel = addButton(new Button(width / 2 - 75, height / 2 + 24, 150, 20, "Cancel", button -> SingleplayerRestoreFlow.cancel()));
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
    public void render(int mouseX, int mouseY, float delta) {
        renderBackground();
        int middle = width / 2;
        drawCenteredString(font, SingleplayerRestoreFlow.title(), middle, height / 2 - 34, 0xFFFFFF);
        String detail = SingleplayerRestoreFlow.detail();
        if (!detail.isEmpty()) {
            drawCenteredString(font, detail, middle, height / 2 - 18, 0xA0A0A0);
        }
        double progress = SingleplayerRestoreFlow.progress();
        if (progress >= 0) {
            int barWidth = Math.min(240, width - 40);
            int left = middle - barWidth / 2;
            int top = height / 2 - 4;
            fill(left - 1, top - 1, left + barWidth + 1, top + 9, 0xFFFFFFFF);
            fill(left, top, left + barWidth, top + 8, 0xFF000000);
            fill(left + 1, top + 1, left + 1 + (int) Math.round((barWidth - 2) * Math.min(1.0, progress)), top + 7, 0xFFFFFFFF);
        }
        super.render(mouseX, mouseY, delta);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
