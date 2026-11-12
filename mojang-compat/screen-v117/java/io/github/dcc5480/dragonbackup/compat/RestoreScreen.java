package io.github.dcc5480.dragonbackup.compat;

import com.mojang.blaze3d.vertex.PoseStack;
import io.github.dcc5480.dragonbackup.SingleplayerRestoreFlow;
import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.util.function.Supplier;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * The restore screen (see {@link SingleplayerRestoreFlow}), Minecraft 1.17-1.19.4: what the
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
        cancel = addRenderableWidget(button(width / 2 - 75, height / 2 + 24, 150, 20, ChatCompat.literal("Cancel"),
            button -> SingleplayerRestoreFlow.cancel()));
        tick();
    }

    /**
     * Button's public constructor went in 1.19.3, which the 1.19.2 jar also runs: there, the
     * protected one that also takes how the button is narrated, given the default (its label).
     * Both are found by reflection, so this compiles against 1.19.4 too (the test autopilot).
     */
    private static Button button(int x, int y, int width, int height, Component label, Button.OnPress press) {
        try {
            Constructor<?> narrated = null;
            for (Constructor<?> constructor : Button.class.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length == 6 && types[4] == Component.class) {
                    return (Button) constructor.newInstance(x, y, width, height, label, press);
                }
                if (types.length == 7 && types[6].isInterface()) {
                    narrated = constructor;  // before 1.19.3 this is the tooltip one, but the public one is there
                }
            }
            if (narrated != null) {
                Class<?> narration = narrated.getParameterTypes()[6];
                Object byLabel = Proxy.newProxyInstance(narration.getClassLoader(), new Class<?>[] {narration},
                    (proxy, method, args) -> method.getDeclaringClass() == Object.class
                        ? (method.getName().equals("equals") ? Boolean.valueOf(proxy == args[0])
                            : method.getName().equals("hashCode") ? Integer.valueOf(System.identityHashCode(proxy)) : "narration")
                        : ((Supplier<?>) args[0]).get());
                narrated.setAccessible(true);
                return (Button) narrated.newInstance(x, y, width, height, label, press, byLabel);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("No way to make a button on this Minecraft version", e);
        }
        throw new IllegalStateException("No way to make a button on this Minecraft version");
    }

    @Override
    public void tick() {
        if (cancel != null) {
            cancel.visible = SingleplayerRestoreFlow.coversWorld();
            cancel.active = SingleplayerRestoreFlow.cancellable();
        }
    }

    @Override
    public void render(PoseStack pose, int mouseX, int mouseY, float delta) {
        renderBackground(pose);
        int middle = width / 2;
        drawCenteredString(pose, font, SingleplayerRestoreFlow.title(), middle, height / 2 - 34, 0xFFFFFF);
        String detail = SingleplayerRestoreFlow.detail();
        if (!detail.isEmpty()) {
            drawCenteredString(pose, font, detail, middle, height / 2 - 18, 0xA0A0A0);
        }
        double progress = SingleplayerRestoreFlow.progress();
        if (progress >= 0) {
            int barWidth = Math.min(240, width - 40);
            int left = middle - barWidth / 2;
            int top = height / 2 - 4;
            fill(pose, left - 1, top - 1, left + barWidth + 1, top + 9, 0xFFFFFFFF);
            fill(pose, left, top, left + barWidth, top + 8, 0xFF000000);
            fill(pose, left + 1, top + 1, left + 1 + (int) Math.round((barWidth - 2) * Math.min(1.0, progress)), top + 7, 0xFFFFFFFF);
        }
        super.render(pose, mouseX, mouseY, delta);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
