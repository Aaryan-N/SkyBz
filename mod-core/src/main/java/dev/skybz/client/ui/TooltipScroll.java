package dev.skybz.client.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * Scrollable tooltips. Minecraft 26.3 cuts off a tooltip taller than the screen (Hypixel's lore often is), so a tall
 * tooltip is shown as a window: the item's name stays on top, the lore scrolls under it with the mouse wheel, and a
 * line above and below says how much is hidden. Tooltips that fit are left exactly as they are.
 *
 * <p>One instance follows one tooltip at a time, identified by a key (the hovered slot and item name): hovering
 * something else starts again at the top. The wheel is taken only while an overflowing tooltip is on screen, so
 * lists and menus scroll as usual everywhere else.
 */
public final class TooltipScroll {
    /** A tooltip not drawn for this long is gone: the wheel goes back to whatever is under the mouse. */
    static final long SHOWN_MS = 250;
    /** Lines moved per wheel notch. */
    static final int LINES_PER_NOTCH = 2;

    private Object key;
    private int offset;
    private int maxOffset;
    private long shownAt = Long.MIN_VALUE / 2;

    /**
     * The most tooltip lines that fit on a screen {@code screenH} pixels tall: 10 px a line, plus the tooltip's frame
     * and the gap under the name.
     */
    public static int maxLines(int screenH) {
        return Math.max(4, (screenH - 14) / 10);
    }

    /**
     * The lines to draw for a tooltip. When all of {@code lines} fit in {@code maxLines} they are returned unchanged;
     * otherwise the first line (the name) is kept and the rest is windowed at the current scroll position, with
     * {@code above.apply(n)} / {@code below.apply(n)} standing for the n lines scrolled out of view.
     */
    public synchronized <T> List<T> window(Object key, List<T> lines, int maxLines, long now, IntFunction<T> above, IntFunction<T> below) {
        if (!Objects.equals(key, this.key)) {
            this.key = key;
            offset = 0;
        }
        shownAt = now;
        if (lines.size() <= maxLines || lines.size() < 2) {
            maxOffset = 0;
            offset = 0;
            return lines;
        }
        // The name, then the lore with a marker line kept free above and below it.
        int room = Math.max(1, maxLines - 3);
        int body = lines.size() - 1;
        maxOffset = Math.max(0, body - room);
        offset = Math.max(0, Math.min(maxOffset, offset));
        List<T> out = new ArrayList<>(maxLines);
        out.add(lines.get(0));
        if (offset > 0) {
            out.add(above.apply(offset));
        }
        int end = Math.min(body, offset + room);
        out.addAll(lines.subList(1 + offset, 1 + end));
        if (end < body) {
            out.add(below.apply(body - end));
        }
        return out;
    }

    /** Whether the last tooltip shown is still on screen and taller than the screen. */
    public synchronized boolean active(long now) {
        return maxOffset > 0 && now - shownAt <= SHOWN_MS;
    }

    /**
     * Scrolls the tooltip on screen by a wheel {@code amount} (positive is up). Returns true when the wheel was used
     * for the tooltip (and should not also scroll what is behind it).
     */
    public synchronized boolean scroll(double amount, long now) {
        if (amount == 0 || !active(now)) {
            return false;
        }
        int notches = (int) Math.max(1, Math.round(Math.abs(amount)));
        int step = notches * LINES_PER_NOTCH;
        offset = Math.max(0, Math.min(maxOffset, offset + (amount > 0 ? -step : step)));
        return true;
    }

    /** Jumps to the top or the bottom (Home / End); true when an overflowing tooltip is on screen. */
    public synchronized boolean jump(boolean toEnd, long now) {
        if (!active(now)) {
            return false;
        }
        offset = toEnd ? maxOffset : 0;
        return true;
    }

    /** The current scroll position in lines (for tests). */
    synchronized int offset() {
        return offset;
    }

    /** "▲ 3 more lines" and "▼ 12 more lines (scroll)" markers as plain strings. */
    public static String aboveLabel(int n) {
        return "▲ " + n + " more line" + (n == 1 ? "" : "s");
    }

    public static String belowLabel(int n) {
        return "▼ " + n + " more line" + (n == 1 ? "" : "s") + " (scroll)";
    }
}
