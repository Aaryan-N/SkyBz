package dev.skybz.mod;

import dev.skybz.client.ui.Rect;
import dev.skybz.client.ui.SkyBzUi;
import dev.skybz.client.ui.Ui;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * The SkyBz window. Drawing and layout are done by {@link SkyBzUi} (Minecraft-independent);
 * this class forwards input and hosts vanilla {@link EditBox}es wherever the UI asks for a text
 * field, so typing, IME and clipboard behave exactly like the rest of the game.
 */
final class SkyBzScreen extends Screen {
    private final SkyBzUi app;
    private final McCanvas canvas = new McCanvas();
    private final Map<String, EditBox> boxes = new HashMap<>();
    /** Each box's visible area in screen pixels (the scroll region it sits in); absent when unclipped. */
    private final Map<String, int[]> boxClips = new HashMap<>();

    SkyBzScreen(SkyBzUi app) {
        super(Component.translatable("skybz.screen.title"));
        this.app = app;
    }

    private float scale() {
        return SkyBzUi.autoScale(app.ctx.config.uiScale, this.width, this.height);
    }

    @Override
    protected void init() {
        // Text boxes are (re)created lazily as the UI requests them.
        boxes.clear();
        boxClips.clear();
        app.ui.hostedText = true;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        float s = scale();
        int w = Math.round(this.width / s);
        int h = Math.round(this.height / s);
        lastMouseX = mouseX / (double) s;
        lastMouseY = mouseY / (double) s;
        graphics.pose().pushMatrix();
        graphics.pose().scale(s, s);
        try {
            app.render(canvas.begin(graphics, this.font, w, h), mouseX / s, mouseY / s, System.currentTimeMillis());
        } finally {
            canvas.end();
            graphics.pose().popMatrix();
        }
        syncTextBoxes(s);
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        // The boxes are not screen renderables: each is drawn here inside the scroll region it belongs to, so a
        // scrolled field never draws over the anchored header or the content around the region.
        for (Map.Entry<String, EditBox> e : boxes.entrySet()) {
            EditBox box = e.getValue();
            if (!box.visible) {
                continue;
            }
            int[] clip = boxClips.get(e.getKey());
            if (clip != null) {
                graphics.enableScissor(clip[0], clip[1], clip[2], clip[3]);
            }
            box.extractRenderState(graphics, mouseX, mouseY, partialTick);
            if (clip != null) {
                graphics.disableScissor();
            }
        }
    }

    /** Creates, moves, updates and removes vanilla text boxes to match the UI's text fields. */
    private void syncTextBoxes(float s) {
        Set<String> seen = new HashSet<>();
        for (Ui.TextField tf : app.ui.textFields()) {
            seen.add(tf.id());
            Rect r = tf.rect();
            int x = Math.round(r.x() * s);
            int y = Math.round((r.y() + (r.h() - 8) / 2.0f) * s);
            int w = Math.max(10, Math.round(r.w() * s));
            int h = Math.max(9, Math.round(9 * s));
            EditBox box = boxes.get(tf.id());
            // setValue() puts the cursor at the end and scrolls the view so the cursor is visible *at the box's
            // current width*. The box must therefore have its real size before any value is set: a value set while
            // the box was still tiny (or narrower) scrolled "125m" so far right that only "m" stayed visible, and
            // widening the box afterwards does not scroll back. Size first, then set the value; a box whose width
            // changed while not being edited re-applies its value so the view is recalculated for the new width.
            if (box == null) {
                box = new EditBox(this.font, x, y, w, h, Component.literal(tf.placeholder()));
                box.setBordered(false);
                box.setMaxLength(tf.maxLength());
                box.setHint(Component.literal(tf.placeholder()));
                box.setValue(tf.value());
                String id = tf.id();
                box.setResponder(v -> app.ui.setText(id, v));
                boxes.put(tf.id(), addWidget(box));
            } else {
                boolean resized = box.getWidth() != w;
                box.setX(x);
                box.setY(y);
                box.setWidth(w);
                box.setHeight(h);
                if (!box.isFocused() && (resized || !box.getValue().equals(tf.value()))) {
                    box.setValue(tf.value());
                }
            }
            int[] clip = null;
            if (tf.clip() != null) {
                Rect c = tf.clip();
                clip = new int[] {Math.round(c.x() * s), Math.round(c.y() * s), Math.round(c.right() * s), Math.round(c.bottom() * s)};
                boxClips.put(tf.id(), clip);
            } else {
                boxClips.remove(tf.id());
            }
            // Scrolled fully out of its region: hidden, so it can be neither seen nor clicked.
            box.visible = clip == null || (y + h > clip[1] && y < clip[3] && x + w > clip[0] && x < clip[2]);
            if (tf.requestFocus()) {
                setFocused(box);
            }
        }
        for (Iterator<Map.Entry<String, EditBox>> it = boxes.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, EditBox> e = it.next();
            if (!seen.contains(e.getKey())) {
                if (getFocused() == e.getValue()) {
                    setFocused(null);
                }
                removeWidget(e.getValue());
                boxClips.remove(e.getKey());
                it.remove();
            }
        }
    }

    private boolean textBoxFocused() {
        return getFocused() instanceof EditBox eb && eb.isFocused();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        // A box partly scrolled out of its region takes clicks only on its visible part (the rest lies under the
        // header or the content around the region). Visibility is recomputed next frame.
        for (Map.Entry<String, EditBox> e : boxes.entrySet()) {
            int[] clip = boxClips.get(e.getKey());
            if (clip != null && e.getValue().visible) {
                e.getValue().visible = event.x() >= clip[0] && event.x() < clip[2] && event.y() >= clip[1] && event.y() < clip[3];
            }
        }
        boolean handled = super.mouseClicked(event, doubleClick);
        if (!handled && textBoxFocused()) {
            setFocused(null);
        }
        float s = scale();
        app.ui.mouseClicked(event.x() / s, event.y() / s, McCompat.button(event.button()));
        return true;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        app.ui.mouseReleased();
        return super.mouseReleased(event);
    }

    /** Where the pointer was at the last frame, in UI units (what hover and clicks are tested against). */
    private double lastMouseX = -1;
    private double lastMouseY = -1;

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        // The wheel scrolls whatever is under the pointer as last drawn. The event's own coordinates are not used:
        // with 26.3's SDL input they need not be in the same (GUI-scaled) space, which made the wheel miss every
        // scrollable list. A horizontal-only wheel (some touchpads) scrolls vertically too.
        double amount = scrollY != 0 ? scrollY : scrollX;
        if (amount != 0) {
            float s = scale();
            app.ui.mouseScrolled(lastMouseX >= 0 ? lastMouseX : x / s, lastMouseY >= 0 ? lastMouseY : y / s, amount);
        }
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        Ui.Key k = McCompat.key(event.key());
        if (textBoxFocused()) {
            if (k == Ui.Key.ESCAPE || k == Ui.Key.ENTER || k == Ui.Key.TAB) {
                setFocused(null);
                if (k == Ui.Key.ENTER) {
                    app.ui.keyPressed(Ui.Key.ENTER);
                }
                return true;
            }
            return super.keyPressed(event);
        }
        if (k == Ui.Key.ESCAPE) {
            if (app.handleEscape()) {
                return true;
            }
            onClose();
            return true;
        }
        if (k != Ui.Key.OTHER) {
            app.ui.keyPressed(k);
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        return textBoxFocused() && super.charTyped(event);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        app.ui.mouseReleased();
        app.onClosed();
        McCompat.setScreen(null);
    }

    /** True when this screen is the one currently displayed. */
    static boolean isOpen() {
        return McCompat.currentScreen() instanceof SkyBzScreen;
    }

    static Minecraft mc() {
        return Minecraft.getInstance();
    }
}
