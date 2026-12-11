package dev.skybz.client.ui;

import java.util.List;

/**
 * Colours for the "market terminal" look: translucent dark surfaces, one accent, and restrained
 * semantic colours. Several named palettes are available (Settings → General → Appearance); the
 * high-contrast and colour-blind-safe options apply on top of any of them. Every meaning is also
 * conveyed by text or sign, never by colour alone.
 */
public final class Theme {
    public final String name;
    public final int backdrop;
    public final int surface;
    public final int surfaceRaised;
    public final int surfaceHover;
    public final int border;
    public final int borderStrong;
    public final int text;
    public final int textDim;
    public final int textFaint;
    public final int accent;
    public final int accentDim;
    public final int positive;
    public final int negative;
    public final int warning;
    public final int info;
    /** Near-opaque background of floating layers: tooltips, dropdowns, toasts, side panels. */
    public final int overlay;
    /** Text drawn on an accent-filled button. */
    public final int onAccent;
    public final boolean highContrast;

    /** A named colour scheme. */
    public record Palette(String name, int backdrop, int surface, int surfaceRaised, int surfaceHover, int border, int borderStrong, int text,
            int textDim, int textFaint, int accent, int accentDim, int positive, int negative, int warning, int info, int overlay,
            int onAccent) {}

    public static final String DEFAULT = "Midnight";

    /** The built-in palettes, in picker order. */
    public static final List<Palette> PALETTES = List.of(
            new Palette("Midnight", 0xC80A0D11, 0xE6111519, 0xEE171C21, 0xF01E252B, 0xFF252C33, 0xFF36414B, 0xFFE8ECEF, 0xFF9AA5AF,
                    0xFF66717B, 0xFF2EC4B6, 0xFF15564F, 0xFF3ECF8E, 0xFFFF5C6C, 0xFFF4B942, 0xFF6CB4F0, 0xF20B0E12, 0xFF06110F),
            new Palette("Graphite", 0xC80C0C0D, 0xE6161617, 0xEE1D1D1F, 0xF0262628, 0xFF2E2E31, 0xFF46464B, 0xFFEDEDED, 0xFFA1A1A6,
                    0xFF6E6E73, 0xFFF5A524, 0xFF6B4A12, 0xFF46C98A, 0xFFFF5F5F, 0xFFFFD166, 0xFF7AB8FF, 0xF3101011, 0xFF1A1206),
            new Palette("Ocean", 0xC8061019, 0xE60B1826, 0xEE10202F, 0xF0162A3C, 0xFF1C3347, 0xFF2B4A66, 0xFFE6F1FA, 0xFF94AFC4,
                    0xFF5E7A90, 0xFF38BDF8, 0xFF124A66, 0xFF34D399, 0xFFFB7185, 0xFFFBBF24, 0xFFA78BFA, 0xF2081420, 0xFF04121C),
            new Palette("Amethyst", 0xC80E0A16, 0xE615101F, 0xEE1C1528, 0xF0251C35, 0xFF2E2440, 0xFF45365F, 0xFFEEE9F7, 0xFFA89CC0,
                    0xFF72678A, 0xFFB48CFF, 0xFF4A3470, 0xFF4ADE9A, 0xFFFF6B8B, 0xFFF7C35C, 0xFF7CB7FF, 0xF2110C1A, 0xFF140B24),
            new Palette("Ember", 0xC8120B08, 0xE61A120E, 0xEE221813, 0xF02C1F18, 0xFF3A2A21, 0xFF574033, 0xFFF5ECE6, 0xFFB8A396,
                    0xFF806D61, 0xFFFF7A45, 0xFF6B2E16, 0xFF5CD68E, 0xFFFF5C5C, 0xFFFFC857, 0xFF7CB7F0, 0xF2150E0A, 0xFF1C0A03),
            new Palette("Forest", 0xC8080F0B, 0xE60E1812, 0xEE132019, 0xF01A2A21, 0xFF22372A, 0xFF34503E, 0xFFE7F2EA, 0xFF98B0A0,
                    0xFF63796B, 0xFF4ADE80, 0xFF1B5E36, 0xFF7EE0A0, 0xFFFF6B6B, 0xFFF2C94C, 0xFF6FB7E8, 0xF20A130E, 0xFF04140A),
            new Palette("Nord", 0xC8242933, 0xE62E3440, 0xEE353C4A, 0xF03E4655, 0xFF4C566A, 0xFF616E88, 0xFFECEFF4, 0xFFB4BCCB,
                    0xFF8390A6, 0xFF88C0D0, 0xFF3E5F6B, 0xFFA3BE8C, 0xFFBF616A, 0xFFEBCB8B, 0xFF81A1C1, 0xF4292E39, 0xFF1E2530),
            new Palette("Solarized", 0xC8001E26, 0xE6002B36, 0xEE073642, 0xF00B4150, 0xFF0F4B5A, 0xFF2A6270, 0xFFEEE8D5, 0xFF93A1A1,
                    0xFF657B83, 0xFF2AA198, 0xFF0E4F4A, 0xFF859900, 0xFFDC322F, 0xFFB58900, 0xFF268BD2, 0xF4002630, 0xFF002B36),
            new Palette("Rosé", 0xC8141220, 0xE6191724, 0xEE1F1D2E, 0xF026233A, 0xFF2E2A45, 0xFF44405F, 0xFFE0DEF4, 0xFF908CAA,
                    0xFF6E6A86, 0xFFEBBCBA, 0xFF5A3F4A, 0xFF8BD5A0, 0xFFEB6F92, 0xFFF6C177, 0xFF9CCFD8, 0xF417151F, 0xFF191724));

    private Theme(String name, int backdrop, int surface, int surfaceRaised, int surfaceHover, int border, int borderStrong, int text,
            int textDim, int textFaint, int accent, int accentDim, int positive, int negative, int warning, int info, int overlay, int onAccent,
            boolean highContrast) {
        this.name = name;
        this.backdrop = backdrop;
        this.surface = surface;
        this.surfaceRaised = surfaceRaised;
        this.surfaceHover = surfaceHover;
        this.border = border;
        this.borderStrong = borderStrong;
        this.text = text;
        this.textDim = textDim;
        this.textFaint = textFaint;
        this.accent = accent;
        this.accentDim = accentDim;
        this.positive = positive;
        this.negative = negative;
        this.warning = warning;
        this.info = info;
        this.overlay = overlay;
        this.onAccent = onAccent;
        this.highContrast = highContrast;
    }

    public static Theme of(boolean highContrast, boolean colorblind) {
        return of(DEFAULT, highContrast, colorblind);
    }

    /** The named palette (unknown names fall back to {@link #DEFAULT}) with the accessibility options applied. */
    public static Theme of(String name, boolean highContrast, boolean colorblind) {
        Palette p = palette(name);
        int pos = colorblind ? 0xFF4EA8FF : p.positive();
        int neg = colorblind ? 0xFFFF9F1C : p.negative();
        if (highContrast) {
            // Pure black surfaces and white text; the palette keeps only its accent.
            return new Theme(p.name(), 0xF0000000, 0xFF000000, 0xFF0D0D0D, 0xFF1C1C1C, 0xFF8A8A8A, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFE0E0E0,
                    0xFFB0B0B0, p.accent(), mix(p.accentDim(), p.accent(), 0.3f), colorblind ? pos : 0xFF3DF28E, colorblind ? neg : 0xFFFF5C6C,
                    0xFFFFD60A, 0xFF7CC4FF, 0xFA000000, p.onAccent(), true);
        }
        return new Theme(p.name(), p.backdrop(), p.surface(), p.surfaceRaised(), p.surfaceHover(), p.border(), p.borderStrong(), p.text(),
                p.textDim(), p.textFaint(), p.accent(), p.accentDim(), pos, neg, p.warning(), p.info(), p.overlay(), p.onAccent(), false);
    }

    public static Palette palette(String name) {
        for (Palette p : PALETTES) {
            if (p.name().equalsIgnoreCase(name)) {
                return p;
            }
        }
        return PALETTES.get(0);
    }

    public static List<String> names() {
        return PALETTES.stream().map(Palette::name).toList();
    }

    /** Colour for a manipulation-risk share (0..1): low, medium, high. */
    public int risk(double r) {
        return r < 0.15 ? positive : r < 0.3 ? warning : negative;
    }

    public int signed(double v) {
        return v > 0 ? positive : v < 0 ? negative : textDim;
    }

    /** The colour with its opacity set to {@code percent} of full (0 to 100), whatever it was. */
    public static int opacity(int argb, int percent) {
        int na = Math.max(0, Math.min(255, Math.round(255 * percent / 100f)));
        return (na << 24) | (argb & 0x00FFFFFF);
    }

    public static int alpha(int argb, float a) {
        int base = (argb >>> 24) & 0xFF;
        int na = Math.max(0, Math.min(255, Math.round(base * a)));
        return (na << 24) | (argb & 0x00FFFFFF);
    }

    public static int mix(int a, int b, float t) {
        int ar = (a >> 16) & 0xFF;
        int ag = (a >> 8) & 0xFF;
        int ab = a & 0xFF;
        int aa = (a >>> 24) & 0xFF;
        int br = (b >> 16) & 0xFF;
        int bg = (b >> 8) & 0xFF;
        int bb = b & 0xFF;
        int ba = (b >>> 24) & 0xFF;
        return ((int) (aa + (ba - aa) * t) << 24) | ((int) (ar + (br - ar) * t) << 16) | ((int) (ag + (bg - ag) * t) << 8)
                | (int) (ab + (bb - ab) * t);
    }
}
