package dev.skybz.client.ui;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps Minecraft's item tooltips on top of SkyBz's panels beside Hypixel's menus. The panels are drawn after
 * the menu (tooltip included), so instead of covering it they leave a hole where the tooltip is: the area is
 * computed with vanilla's tooltip placement, and the panels are drawn clipped to the rest of the screen.
 */
public final class TooltipArea {
    private TooltipArea() {}

    /** Extra margin around the estimate: a few pixels of gap look fine, covering a tooltip's edge does not. */
    static final int MARGIN = 6;

    /**
     * Where vanilla draws an item tooltip (content box plus its background and border), for a tooltip of
     * {@code lines} text lines whose widest line is {@code contentW} pixels, at the mouse position.
     */
    public static Rect of(int mouseX, int mouseY, int contentW, int lines, int screenW, int screenH) {
        int n = Math.max(1, lines);
        // One line is 8 px tall; every further line adds 10, and the title is 2 px further from the rest.
        int h = n == 1 ? 8 : 10 * n;
        int w = Math.max(0, contentW);
        // Vanilla's default positioner: right of and above the mouse, flipped left / pushed up at the screen's edge.
        int x = mouseX + 12;
        int y = mouseY - 12;
        if (x + w > screenW) {
            x = Math.max(mouseX - 24 - w, 4);
        }
        if (y + h + 3 > screenH) {
            y = screenH - h - 3;
        }
        y = Math.max(y, 4);
        // Background extends 3 px and the border 1 px beyond the content.
        return new Rect(x - 4 - MARGIN, y - 4 - MARGIN, w + 8 + 2 * MARGIN, h + 8 + 2 * MARGIN);
    }

    /** The screen minus {@code hole}, as up to four rectangles (above, below, left, right). */
    public static List<Rect> around(Rect hole, int screenW, int screenH) {
        List<Rect> out = new ArrayList<>(4);
        int top = Math.max(0, hole.y());
        int bottom = Math.min(screenH, hole.bottom());
        add(out, 0, 0, screenW, top);
        add(out, 0, bottom, screenW, screenH - bottom);
        add(out, 0, top, Math.max(0, hole.x()), bottom - top);
        int right = Math.min(screenW, hole.right());
        add(out, right, top, screenW - right, bottom - top);
        return out;
    }

    private static void add(List<Rect> out, int x, int y, int w, int h) {
        if (w > 0 && h > 0) {
            out.add(new Rect(x, y, w, h));
        }
    }
}
