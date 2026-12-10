package dev.skybz.client.preview;

import dev.skybz.client.ui.Canvas;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.ArrayDeque;

/**
 * Java2D implementation of {@link Canvas} for offline layout previews and UI tests. Text uses a
 * small sans-serif font sized like Minecraft's (about 6 px average advance, 9 px line height), so
 * layouts match closely but glyphs differ from the game.
 */
public class Java2DCanvas implements Canvas {
    private final BufferedImage image;
    private final Graphics2D g;
    private final int w;
    private final int h;
    private final ArrayDeque<Shape> clips = new ArrayDeque<>();
    private final ArrayDeque<AffineTransform> transforms = new ArrayDeque<>();
    private final Font font = new Font(Font.SANS_SERIF, Font.PLAIN, 8);
    private final FontMetrics fm;
    public int drawCalls;

    public Java2DCanvas(int logicalW, int logicalH, int scale) {
        this.w = logicalW;
        this.h = logicalH;
        this.image = new BufferedImage(logicalW * scale, logicalH * scale, BufferedImage.TYPE_INT_ARGB);
        this.g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.scale(scale, scale);
        g.setColor(new Color(0x2B3A2F));
        g.fillRect(0, 0, logicalW, logicalH);
        // A faint "world" background so translucency is visible.
        for (int y = 0; y < logicalH; y += 16) {
            for (int x = 0; x < logicalW; x += 16) {
                g.setColor(((x + y) / 16) % 2 == 0 ? new Color(0x3D5A45) : new Color(0x355040));
                g.fillRect(x, y, 16, 16);
            }
        }
        g.setFont(font);
        this.fm = g.getFontMetrics();
    }

    public BufferedImage image() {
        return image;
    }

    @Override
    public int width() {
        return w;
    }

    @Override
    public int height() {
        return h;
    }

    private static Color color(int argb) {
        return new Color(argb, true);
    }

    @Override
    public void fill(int x1, int y1, int x2, int y2, int argb) {
        drawCalls++;
        g.setComposite(AlphaComposite.SrcOver);
        g.setColor(color(argb));
        g.fillRect(Math.min(x1, x2), Math.min(y1, y2), Math.abs(x2 - x1), Math.abs(y2 - y1));
    }

    @Override
    public void gradient(int x1, int y1, int x2, int y2, int topArgb, int bottomArgb) {
        drawCalls++;
        g.setPaint(new GradientPaint(0, y1, color(topArgb), 0, y2, color(bottomArgb)));
        g.fillRect(x1, y1, x2 - x1, y2 - y1);
    }

    @Override
    public void text(String s, int x, int y, int argb, boolean shadow) {
        drawCalls++;
        if (shadow) {
            g.setColor(new Color(0, 0, 0, ((argb >>> 24) & 0xFF) / 2));
            g.drawString(s, x + 1, y + 8);
        }
        g.setColor(color(argb));
        g.drawString(s, x, y + 7);
    }

    @Override
    public int textWidth(String s) {
        return fm.stringWidth(s);
    }

    @Override
    public int lineHeight() {
        return 9;
    }

    @Override
    public void item(String material, int x, int y) {
        drawCalls++;
        int hash = material.hashCode();
        g.setColor(new Color(0x60 + (hash & 0x7F), 0x60 + ((hash >> 8) & 0x7F), 0x60 + ((hash >> 16) & 0x7F)));
        g.fillRect(x + 2, y + 2, 12, 12);
        g.setColor(Color.WHITE);
        g.drawString(material.substring(0, 1).toUpperCase(), x + 5, y + 11);
    }

    @Override
    public void pushClip(int x1, int y1, int x2, int y2) {
        clips.push(g.getClip() == null ? new java.awt.Rectangle(-10000, -10000, 20000, 20000) : g.getClip());
        g.setClip(x1, y1, Math.max(0, x2 - x1), Math.max(0, y2 - y1));
    }

    @Override
    public void popClip() {
        g.setClip(clips.pop());
    }

    @Override
    public void pushScale(float scale, int x, int y) {
        transforms.push(g.getTransform());
        g.translate(x, y);
        g.scale(scale, scale);
        g.translate(-x, -y);
    }

    @Override
    public void popScale() {
        g.setTransform(transforms.pop());
    }
}
