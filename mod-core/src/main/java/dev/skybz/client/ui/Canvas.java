package dev.skybz.client.ui;

/**
 * The only drawing surface the UI uses. Coordinates are in GUI pixels. The Fabric module
 * implements this over Minecraft's GuiGraphicsExtractor; tests implement it over Java2D.
 */
public interface Canvas {
    int width();

    int height();

    void fill(int x1, int y1, int x2, int y2, int argb);

    /** Vertical gradient from top to bottom colour. */
    void gradient(int x1, int y1, int x2, int y2, int topArgb, int bottomArgb);

    void text(String s, int x, int y, int argb, boolean shadow);

    int textWidth(String s);

    /**
     * True when {@link #text} and {@link #textWidth} understand Minecraft's § formatting codes themselves
     * (Minecraft's font does: colours, bold, italic, strikethrough, obfuscated), so formatted text is passed through.
     */
    default boolean formatsCodes() {
        return false;
    }

    /** Font line height in GUI pixels (9 for Minecraft's default font). */
    int lineHeight();

    /** Draws a 16x16 item icon for a Minecraft material id (e.g. "golden_sword"); falls back to a glyph. */
    void item(String material, int x, int y);

    void pushClip(int x1, int y1, int x2, int y2);

    void popClip();

    /** Scales subsequent drawing around (x, y). */
    void pushScale(float scale, int x, int y);

    void popScale();
}
