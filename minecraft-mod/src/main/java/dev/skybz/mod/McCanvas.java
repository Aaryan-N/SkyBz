package dev.skybz.mod;

import dev.skybz.client.ui.Canvas;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.item.ItemStack;

/**
 * {@link Canvas} over Minecraft 26.x's {@link GuiGraphicsExtractor} (the retained-mode successor of
 * GuiGraphics: {@code drawString -> text}, {@code renderItem -> item}). Coordinates are GUI pixels;
 * {@code scale} applies the SkyBz UI-scale setting on top of Minecraft's GUI scale.
 */
final class McCanvas implements Canvas {
    private static final Map<String, ItemStack> STACKS = new HashMap<>();

    private GuiGraphicsExtractor g;
    private Font font;
    private int width;
    private int height;
    private int clipDepth;

    McCanvas begin(GuiGraphicsExtractor graphics, Font font, int width, int height) {
        this.g = graphics;
        this.font = font;
        this.width = width;
        this.height = height;
        this.clipDepth = 0;
        return this;
    }

    /** Unwinds any clip left open by an exception mid-frame. */
    void end() {
        while (clipDepth > 0) {
            popClip();
        }
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public void fill(int x1, int y1, int x2, int y2, int argb) {
        if ((argb >>> 24) == 0 || x2 <= x1 || y2 <= y1) {
            return;
        }
        g.fill(x1, y1, x2, y2, argb);
    }

    @Override
    public void gradient(int x1, int y1, int x2, int y2, int topArgb, int bottomArgb) {
        g.fillGradient(x1, y1, x2, y2, topArgb, bottomArgb);
    }

    @Override
    public void text(String s, int x, int y, int argb, boolean shadow) {
        if ((argb >>> 24) == 0 || s.isEmpty()) {
            return;
        }
        g.text(font, s, x, y, argb, shadow);
    }

    @Override
    public int textWidth(String s) {
        return font.width(s);
    }

    /** Minecraft's font applies § codes in plain strings (colours, bold, italic, strikethrough, obfuscated). */
    @Override
    public boolean formatsCodes() {
        return true;
    }

    @Override
    public int lineHeight() {
        return font.lineHeight;
    }

    @Override
    public void item(String material, int x, int y) {
        ItemStack stack = STACKS.computeIfAbsent(material, McCompat::stack);
        g.item(stack, x, y);
    }

    @Override
    public void pushClip(int x1, int y1, int x2, int y2) {
        g.enableScissor(x1, y1, x2, y2);
        clipDepth++;
    }

    @Override
    public void popClip() {
        if (clipDepth > 0) {
            g.disableScissor();
            clipDepth--;
        }
    }

    @Override
    public void pushScale(float scale, int x, int y) {
        g.pose().pushMatrix();
        g.pose().translate(x, y);
        g.pose().scale(scale, scale);
        g.pose().translate(-x, -y);
    }

    @Override
    public void popScale() {
        g.pose().popMatrix();
    }
}
