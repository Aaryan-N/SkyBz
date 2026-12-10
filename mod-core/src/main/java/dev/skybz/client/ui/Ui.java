package dev.skybz.client.ui;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Immediate-mode widget layer. Input events are queued between frames and consumed by widgets
 * during the next frame; widgets are functions that draw and return interaction results. Short,
 * interruptible animations are time-based and disabled by the reduced-motion setting.
 */
public final class Ui {
    /** Keys the UI understands (the platform maps its key codes onto these). */
    public enum Key {
        ESCAPE,
        ENTER,
        UP,
        DOWN,
        LEFT,
        RIGHT,
        TAB,
        PAGE_UP,
        PAGE_DOWN,
        HOME,
        END,
        SEARCH,
        OTHER
    }

    /** Hosts native text inputs (Minecraft EditBoxes) at the rectangles the UI requests each frame. */
    public interface TextHost {
        void field(String id, Rect r, String value, String placeholder, boolean requestFocus);
    }

    private record Click(double x, double y, int button) {}

    private record Scroll(double x, double y, double amount) {}

    /**
     * A text field the host draws. {@code clip} is the visible area it was drawn in (a scroll region), null when
     * unclipped: the host must clip the box to it, or a scrolled field's text draws over the content around it.
     */
    public record TextField(String id, Rect rect, String value, String placeholder, boolean requestFocus, Rect clip, int maxLength) {}

    /** Characters a text field takes unless asked for more. */
    public static final int DEFAULT_MAX_LENGTH = 200;

    public Canvas c;
    public Theme t;
    public double mouseX = -1;
    public double mouseY = -1;
    public boolean reducedMotion;
    public long now;

    private final ArrayDeque<Click> clicks = new ArrayDeque<>();
    private final ArrayDeque<Scroll> scrolls = new ArrayDeque<>();
    private final ArrayDeque<Key> keys = new ArrayDeque<>();
    private final Map<String, Double> scrollOffset = new HashMap<>();
    /** Content heights measured by the last {@link #endScroll} of each region (the real height, not the estimate). */
    private final Map<String, Integer> measuredHeight = new HashMap<>();
    /** Tall tooltips scroll with the wheel instead of running off the screen. */
    private final TooltipScroll tooltipScroll = new TooltipScroll();
    /** Whether the tooltip drawn last frame was too tall for the screen (the wheel then scrolls it). */
    private boolean tooltipOverflowed;
    private final Map<String, Float> anims = new HashMap<>();
    private final Map<String, String> texts = new HashMap<>();
    private final List<TextField> textFields = new ArrayList<>();
    private final ArrayDeque<int[]> clipStack = new ArrayDeque<>();
    private List<String> tooltip;
    private int tooltipColor;
    private boolean tooltipRich;
    private String pressedId;
    private boolean mouseDown;
    private long lastFrame;
    private float dt;
    private String focusRequest;
    private Runnable overlay;
    /** Area covered by last frame's overlay; clicks there are reserved for the overlay. */
    private Rect reserved;
    private Rect reservedNext;
    /** Regions (charts) whose wheel input zooms them: a scroll area around them leaves it alone. From last frame. */
    private List<Rect> wheelClaims = List.of();
    private final List<Rect> wheelClaimsNext = new ArrayList<>();
    /** Widget state that outlives a frame (a chart's zoom), by id. */
    private final Map<String, Object> state = new HashMap<>();
    private boolean inOverlay;

    // ------------------------------------------------------------------------------------------
    // Frame & input
    // ------------------------------------------------------------------------------------------

    public void begin(Canvas canvas, Theme theme, double mx, double my, long nowMs) {
        this.c = canvas;
        this.t = theme;
        this.mouseX = mx;
        this.mouseY = my;
        this.now = nowMs;
        // Never negative: a clock that steps back (NTP, sleep) must not make animations overshoot wildly.
        this.dt = lastFrame == 0 ? 0.016f : Math.max(0f, Math.min(0.1f, (nowMs - lastFrame) / 1000f));
        this.lastFrame = nowMs;
        this.tooltip = null;
        this.textFields.clear();
        this.overlay = null;
    }

    /** Draws deferred overlays (dropdowns, tooltips) and drops unconsumed input. */
    public void end() {
        if (overlay != null) {
            inOverlay = true;
            try {
                overlay.run();
            } finally {
                inOverlay = false;
            }
        }
        reserved = reservedNext;
        reservedNext = null;
        wheelClaims = List.copyOf(wheelClaimsNext);
        wheelClaimsNext.clear();
        tooltipOverflowed = false;
        if (tooltip != null && !tooltip.isEmpty()) {
            drawTooltip();
        }
        clicks.clear();
        scrolls.clear();
        keys.clear();
        focusRequest = null;
    }

    public void mouseClicked(double x, double y, int button) {
        clicks.add(new Click(x, y, button));
        mouseDown = true;
    }

    public void mouseReleased() {
        mouseDown = false;
        pressedId = null;
    }

    public void mouseScrolled(double x, double y, double amount) {
        // Over a tooltip too tall for the screen the wheel scrolls the tooltip, not the list behind it.
        if (tooltipOverflowed && tooltipScroll.scroll(amount, now)) {
            return;
        }
        scrolls.add(new Scroll(x, y, amount));
    }

    public void keyPressed(Key k) {
        keys.add(k);
    }

    public boolean key(Key k) {
        return keys.remove(k);
    }

    public boolean hasPendingClick() {
        return !clicks.isEmpty();
    }

    public List<TextField> textFields() {
        return textFields;
    }

    public void setText(String id, String value) {
        texts.put(id, value);
    }

    public String text(String id) {
        return texts.getOrDefault(id, "");
    }

    public void requestFocus(String id) {
        focusRequest = id;
    }

    public boolean hovered(Rect r) {
        return r.contains(mouseX, mouseY) && insideClip(mouseX, mouseY);
    }

    /** Consumes a left click inside r. */
    public boolean clicked(Rect r) {
        return clicked(r, 0);
    }

    public boolean clicked(Rect r, int button) {
        for (Click k : clicks) {
            if (!inOverlay && reserved != null && reserved.contains(k.x, k.y)) {
                continue;
            }
            if (k.button == button && r.contains(k.x, k.y) && insideClip(k.x, k.y)) {
                clicks.remove(k);
                return true;
            }
        }
        return false;
    }

    /** Consumes any click inside r (used to stop clicks falling through overlays). */
    public void swallowClicks(Rect r) {
        clicks.removeIf(k -> r.contains(k.x, k.y));
    }

    public double scrolled(Rect r) {
        double total = 0;
        for (var it = scrolls.iterator(); it.hasNext(); ) {
            Scroll s = it.next();
            // Over an open dropdown the wheel scrolls the dropdown, not what is behind it.
            if (reserved != null && !reserved.equals(r) && reserved.contains(s.x, s.y)) {
                continue;
            }
            if (claimedByOther(r, s)) {
                continue; // over a chart inside this area: the wheel zooms the chart
            }
            if (r.contains(s.x, s.y)) {
                total += s.amount;
                it.remove();
            }
        }
        return total;
    }

    private boolean claimedByOther(Rect r, Scroll s) {
        for (Rect c : wheelClaims) {
            if (!c.equals(r) && c.contains(s.x, s.y)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Takes the wheel inside {@code r} (visible, i.e. inside the current clip) from next frame on: a scroll area
     * that contains it no longer scrolls when the wheel turns over it. Returns this frame's wheel amount there.
     */
    public double claimWheel(Rect r) {
        int[] clipR = clipStack.peek();
        Rect visible = clipR == null ? r : intersect(r, new Rect(clipR[0], clipR[1], clipR[2] - clipR[0], clipR[3] - clipR[1]));
        if (visible.w() > 0 && visible.h() > 0) {
            wheelClaimsNext.add(visible);
        }
        double total = 0;
        for (var it = scrolls.iterator(); it.hasNext(); ) {
            Scroll s = it.next();
            if (visible.contains(s.x, s.y) && !(reserved != null && reserved.contains(s.x, s.y))) {
                total += s.amount;
                it.remove();
            }
        }
        return total;
    }

    private static Rect intersect(Rect a, Rect b) {
        int x = Math.max(a.x(), b.x());
        int y = Math.max(a.y(), b.y());
        return new Rect(x, y, Math.max(0, Math.min(a.right(), b.right()) - x), Math.max(0, Math.min(a.bottom(), b.bottom()) - y));
    }

    /** Whether a mouse button is held (for drags). */
    public boolean mouseDown() {
        return mouseDown;
    }

    /** State kept across frames for the widget {@code id}, made by {@code init} the first time. */
    @SuppressWarnings("unchecked")
    public <T> T state(String id, java.util.function.Supplier<T> init) {
        return (T) state.computeIfAbsent(id, k -> init.get());
    }

    // ------------------------------------------------------------------------------------------
    // Animation helpers
    // ------------------------------------------------------------------------------------------

    /** Exponential approach towards target (≈ 120 ms to settle); instant with reduced motion. */
    public float anim(String id, float target) {
        if (reducedMotion) {
            anims.put(id, target);
            return target;
        }
        float cur = anims.getOrDefault(id, target);
        float k = 1 - (float) Math.exp(-dt * 25);
        cur += (target - cur) * k;
        if (Math.abs(cur - target) < 0.002f) {
            cur = target;
        }
        anims.put(id, cur);
        return cur;
    }

    /** One-shot fade-in starting the first time an id is seen. */
    public float fadeIn(String id, long startMs, long durationMs) {
        if (reducedMotion) {
            return 1;
        }
        return Math.min(1, Math.max(0, (now - startMs) / (float) durationMs));
    }

    /** Smoothly counting number for headline stats. */
    public double countTo(String id, double target) {
        if (reducedMotion) {
            return target;
        }
        float cur = anims.getOrDefault("n:" + id, 0f);
        double next = cur + (target - cur) * (1 - Math.exp(-dt * 12));
        if (Math.abs(next - target) < Math.max(1, Math.abs(target) * 0.001)) {
            next = target;
        }
        anims.put("n:" + id, (float) next);
        return next;
    }

    // ------------------------------------------------------------------------------------------
    // Clipping
    // ------------------------------------------------------------------------------------------

    public void clip(Rect r) {
        int[] cur = new int[] {r.x(), r.y(), r.right(), r.bottom()};
        if (!clipStack.isEmpty()) {
            int[] p = clipStack.peek();
            cur = new int[] {Math.max(cur[0], p[0]), Math.max(cur[1], p[1]), Math.min(cur[2], p[2]), Math.min(cur[3], p[3])};
        }
        clipStack.push(cur);
        c.pushClip(cur[0], cur[1], Math.max(cur[0], cur[2]), Math.max(cur[1], cur[3]));
    }

    public void unclip() {
        clipStack.pop();
        c.popClip();
    }

    private boolean insideClip(double x, double y) {
        if (clipStack.isEmpty()) {
            return true;
        }
        int[] r = clipStack.peek();
        return x >= r[0] && x < r[2] && y >= r[1] && y < r[3];
    }

    // ------------------------------------------------------------------------------------------
    // Primitives
    // ------------------------------------------------------------------------------------------

    /** Rounded rectangle (2 px radius) with optional 1 px border. */
    public void panel(Rect r, int fill, int border) {
        int x1 = r.x();
        int y1 = r.y();
        int x2 = r.right();
        int y2 = r.bottom();
        if (r.w() < 4 || r.h() < 4) {
            c.fill(x1, y1, x2, y2, fill);
            return;
        }
        c.fill(x1 + 2, y1, x2 - 2, y2, fill);
        c.fill(x1, y1 + 2, x1 + 2, y2 - 2, fill);
        c.fill(x2 - 2, y1 + 2, x2, y2 - 2, fill);
        c.fill(x1 + 1, y1 + 1, x1 + 2, y1 + 2, fill);
        c.fill(x2 - 2, y1 + 1, x2 - 1, y1 + 2, fill);
        c.fill(x1 + 1, y2 - 2, x1 + 2, y2 - 1, fill);
        c.fill(x2 - 2, y2 - 2, x2 - 1, y2 - 1, fill);
        if (border != 0) {
            c.fill(x1 + 2, y1, x2 - 2, y1 + 1, border);
            c.fill(x1 + 2, y2 - 1, x2 - 2, y2, border);
            c.fill(x1, y1 + 2, x1 + 1, y2 - 2, border);
            c.fill(x2 - 1, y1 + 2, x2, y2 - 2, border);
            c.fill(x1 + 1, y1 + 1, x1 + 2, y1 + 2, border);
            c.fill(x2 - 2, y1 + 1, x2 - 1, y1 + 2, border);
            c.fill(x1 + 1, y2 - 2, x1 + 2, y2 - 1, border);
            c.fill(x2 - 2, y2 - 2, x2 - 1, y2 - 1, border);
        }
    }

    public void card(Rect r) {
        panel(r, t.surfaceRaised, t.border);
    }

    public void hline(int x1, int x2, int y, int color) {
        c.fill(x1, y, x2, y + 1, color);
    }

    public void text(String s, int x, int y, int color) {
        c.text(s, x, y, color, false);
    }

    public void textShadow(String s, int x, int y, int color) {
        c.text(s, x, y, color, true);
    }

    public void textRight(String s, int right, int y, int color) {
        c.text(s, right - c.textWidth(s), y, color, false);
    }

    public void textCenter(String s, int cx, int y, int color) {
        c.text(s, cx - c.textWidth(s) / 2, y, color, false);
    }

    /** Scaled text for headline numbers; returns drawn width. */
    public int bigText(String s, int x, int y, int color, float scale) {
        c.pushScale(scale, x, y);
        c.text(s, x, y, color, false);
        c.popScale();
        return Math.round(c.textWidth(s) * scale);
    }

    public int width(String s) {
        return c.textWidth(s);
    }

    public String fit(String s, int maxWidth) {
        if (s == null) {
            return "";
        }
        if (c.textWidth(s) <= maxWidth) {
            return s;
        }
        String ell = "...";
        int w = c.textWidth(ell);
        int end = s.length();
        while (end > 0 && c.textWidth(s.substring(0, end)) + w > maxWidth) {
            end--;
        }
        return s.substring(0, end) + ell;
    }

    /** Word-wraps text to the width; returns lines. */
    public List<String> wrap(String s, int maxWidth) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : s.split(" ")) {
            String candidate = line.isEmpty() ? word : line + " " + word;
            if (c.textWidth(candidate) > maxWidth && !line.isEmpty()) {
                lines.add(line.toString());
                line = new StringBuilder(word);
            } else {
                line = new StringBuilder(candidate);
            }
        }
        if (!line.isEmpty()) {
            lines.add(line.toString());
        }
        return lines;
    }

    public void badge(int x, int y, String label, int color) {
        int w = c.textWidth(label) + 6;
        panel(new Rect(x, y, w, 11), Theme.alpha(color, 0.18f), Theme.alpha(color, 0.7f));
        c.text(label, x + 3, y + 2, color, false);
    }

    public int badgeWidth(String label) {
        return c.textWidth(label) + 6;
    }

    /** Horizontal meter 0..1 with colour. */
    public void meter(Rect r, double value, int color) {
        c.fill(r.x(), r.y(), r.right(), r.bottom(), Theme.alpha(t.border, 0.9f));
        int w = (int) Math.round(r.w() * Math.max(0, Math.min(1, value)));
        if (w > 0) {
            c.fill(r.x(), r.y(), r.x() + w, r.bottom(), color);
        }
    }

    public void dot(int x, int y, int color) {
        c.fill(x, y + 1, x + 5, y + 4, color);
        c.fill(x + 1, y, x + 4, y + 5, color);
    }

    public void spinner(int cx, int cy, int color) {
        int phase = (int) ((now / 100) % 8);
        int[][] pts = {{0, -4}, {3, -3}, {4, 0}, {3, 3}, {0, 4}, {-3, 3}, {-4, 0}, {-3, -3}};
        for (int i = 0; i < 8; i++) {
            float a = reducedMotion ? 0.6f : ((i - phase + 8) % 8) / 8f;
            c.fill(cx + pts[i][0], cy + pts[i][1], cx + pts[i][0] + 2, cy + pts[i][1] + 2, Theme.alpha(color, 0.2f + 0.8f * a));
        }
    }

    /**
     * Text shortened to {@code maxWidth} with "...", like {@link #fit}, that shows the full text as a tooltip when
     * hovered: for table cells, where wrapping would break the rows.
     */
    public void textFit(String s, int x, int y, int maxWidth, int color) {
        String shown = fit(s, maxWidth);
        text(shown, x, y, color);
        if (!shown.equals(s) && hovered(new Rect(x, y - 1, maxWidth, 10))) {
            tooltip(wrap(s, Math.max(120, Math.min(260, c.width() / 2))));
        }
    }

    public void tooltip(List<String> lines) {
        tooltip = lines;
        tooltipColor = t.text;
        tooltipRich = false;
    }

    /** A tooltip drawn like Minecraft's: lines keep their § colour codes (an item's name and lore). */
    public void itemTooltip(List<String> lines) {
        tooltip = lines;
        tooltipColor = 0xFFAAAAAA;
        tooltipRich = true;
    }

    private static final int[] MC_COLORS = {0x000000, 0x0000AA, 0x00AA00, 0x00AAAA, 0xAA0000, 0xAA00AA, 0xFFAA00, 0xAAAAAA, 0x555555, 0x5555FF,
        0x55FF55, 0x55FFFF, 0xFF5555, 0xFF55FF, 0xFFFF55, 0xFFFFFF};

    /** Removes § formatting codes. */
    public static String stripFormatting(String s) {
        return s == null ? "" : s.replaceAll("§.", "");
    }

    /** Draws text with § colour codes (formatting codes like bold are ignored); returns the width drawn. */
    public int formattedText(String s, int x, int y, int defaultColor) {
        return formattedText(s, x, y, defaultColor, false);
    }

    /**
     * Draws text with Minecraft's § codes the way Minecraft does: colours, bold (drawn twice, 1 px apart),
     * strikethrough, underline and obfuscated (random glyphs); a colour code resets the formatting and §r resets
     * everything. Returns the width drawn.
     */
    public int formattedText(String s, int x, int y, int defaultColor, boolean shadow) {
        if (c.formatsCodes()) {
            c.text(s, x, y, defaultColor, shadow); // Minecraft's own font: exactly like the game's tooltips
            return c.textWidth(s);
        }
        int cx = x;
        for (FormattedRun r : FormattedRun.parse(s, defaultColor)) {
            String text = r.obfuscated() ? obfuscate(r.text()) : r.text();
            int w = runWidth(r);
            if (shadow) {
                int sc = (r.color() & 0xFF000000) | ((r.color() & 0xFCFCFC) >> 2);
                c.text(text, cx + 1, y + 1, sc, false);
                if (r.bold()) {
                    c.text(text, cx + 2, y + 1, sc, false); // approximate: the shadow of a bold run
                }
            }
            if (r.bold()) {
                // Like Minecraft: every glyph drawn twice, 1 px apart, and advanced 1 px further.
                int gx = cx;
                for (int i = 0; i < text.length(); ) {
                    int cp = text.codePointAt(i);
                    String g = new String(Character.toChars(cp));
                    c.text(g, gx, y, r.color(), false);
                    c.text(g, gx + 1, y, r.color(), false);
                    gx += c.textWidth(g) + 1;
                    i += Character.charCount(cp);
                }
            } else {
                c.text(text, cx, y, r.color(), false);
            }
            if (r.strikethrough()) {
                c.fill(cx, y + 3, cx + w, y + 4, r.color());
            }
            if (r.underline()) {
                c.fill(cx, y + 8, cx + w, y + 9, r.color());
            }
            cx += w;
        }
        return cx - x;
    }

    /** Width of text with § codes as {@link #formattedText} draws it (bold glyphs are 1 px wider). */
    public int formattedWidth(String s) {
        if (c.formatsCodes()) {
            return c.textWidth(s);
        }
        int w = 0;
        for (FormattedRun r : FormattedRun.parse(s, 0)) {
            w += runWidth(r);
        }
        return w;
    }

    private int runWidth(FormattedRun r) {
        if (!r.bold()) {
            return c.textWidth(r.text());
        }
        int w = 0;
        for (int i = 0; i < r.text().length(); ) {
            int cp = r.text().codePointAt(i);
            w += c.textWidth(new String(Character.toChars(cp))) + 1;
            i += Character.charCount(cp);
        }
        return w;
    }

    private static final String OBFUSCATED = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNOPQRSTUVWXYZ0123456789";

    private static String obfuscate(String s) {
        StringBuilder b = new StringBuilder(s.length());
        java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < s.length(); i++) {
            b.append(s.charAt(i) == ' ' ? ' ' : OBFUSCATED.charAt(rnd.nextInt(OBFUSCATED.length())));
        }
        return b.toString();
    }

    /** One run of text with a single colour and style, from a string with Minecraft § codes. */
    record FormattedRun(String text, int color, boolean bold, boolean strikethrough, boolean underline, boolean obfuscated) {
        static List<FormattedRun> parse(String s, int defaultColor) {
            List<FormattedRun> out = new java.util.ArrayList<>();
            if (s == null || s.isEmpty()) {
                return out;
            }
            int color = defaultColor;
            boolean bold = false;
            boolean strike = false;
            boolean under = false;
            boolean obf = false;
            StringBuilder run = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '§' && i + 1 < s.length()) {
                    char code = Character.toLowerCase(s.charAt(++i));
                    int digit = Character.digit(code, 16);
                    if (digit < 0 && "klmnor".indexOf(code) < 0) {
                        continue; // unknown code: dropped, like Minecraft
                    }
                    if (run.length() > 0) {
                        out.add(new FormattedRun(run.toString(), color, bold, strike, under, obf));
                        run.setLength(0);
                    }
                    if (digit >= 0) {
                        color = 0xFF000000 | MC_COLORS[digit];
                        bold = strike = under = obf = false; // a colour resets the formatting
                    } else {
                        switch (code) {
                            case 'k' -> obf = true;
                            case 'l' -> bold = true;
                            case 'm' -> strike = true;
                            case 'n' -> under = true;
                            case 'r' -> {
                                color = defaultColor;
                                bold = strike = under = obf = false;
                            }
                            default -> {} // italic: not drawn slanted
                        }
                    }
                    continue;
                }
                run.append(ch);
            }
            if (run.length() > 0) {
                out.add(new FormattedRun(run.toString(), color, bold, strike, under, obf));
            }
            return out;
        }
    }

    /** The tooltip's lines to draw: all of them, or a scrolled window when they do not fit on the screen. */
    private List<String> tooltipWindow(boolean rich) {
        int max = rich ? TooltipScroll.maxLines(c.height()) : Math.max(4, (c.height() - 10) / 10);
        List<String> shown = tooltipScroll.window(tooltip.get(0), tooltip, max, now,
                n -> (rich ? "§8" : "") + TooltipScroll.aboveLabel(n), n -> (rich ? "§8" : "") + TooltipScroll.belowLabel(n));
        tooltipOverflowed = shown != tooltip;
        return shown;
    }

    private void drawTooltip() {
        if (tooltipRich) {
            drawItemTooltip();
            return;
        }
        List<String> tooltip = tooltipWindow(false);
        int w = 0;
        for (String s : tooltip) {
            w = Math.max(w, c.textWidth(s));
        }
        int h = tooltip.size() * 10 + 6;
        int x = (int) mouseX + 10;
        int y = (int) mouseY + 10;
        if (x + w + 8 > c.width()) {
            x = (int) mouseX - w - 14;
        }
        if (y + h > c.height()) {
            y = c.height() - h - 2;
        }
        panel(new Rect(x, y, w + 8, h), t.overlay, t.borderStrong);
        int yy = y + 4;
        for (String s : tooltip) {
            c.text(s, x + 4, yy, tooltipColor, false);
            yy += 10;
        }
    }

    /** Vanilla tooltip colours: near-black purple background, purple gradient border. */
    static final int TOOLTIP_BG = 0xF0100010;
    static final int TOOLTIP_BORDER_TOP = 0x505000FF;
    static final int TOOLTIP_BORDER_BOTTOM = 0x5028007F;

    /** An item tooltip exactly like Minecraft's: placement, frame, shadowed text and the gap under the name. */
    private void drawItemTooltip() {
        List<String> tooltip = tooltipWindow(true);
        int w = 0;
        for (String s : tooltip) {
            w = Math.max(w, formattedWidth(s));
        }
        int n = tooltip.size();
        int h = n == 1 ? 8 : 10 * n;
        int x = (int) mouseX + 12;
        int y = (int) mouseY - 12;
        if (x + w > c.width()) {
            x = Math.max((int) mouseX - 24 - w, 4);
        }
        if (y + h + 3 > c.height()) {
            y = c.height() - h - 3;
        }
        y = Math.max(y, 4);
        c.fill(x - 3, y - 4, x + w + 3, y - 3, TOOLTIP_BG);
        c.fill(x - 3, y + h + 3, x + w + 3, y + h + 4, TOOLTIP_BG);
        c.fill(x - 3, y - 3, x + w + 3, y + h + 3, TOOLTIP_BG);
        c.fill(x - 4, y - 3, x - 3, y + h + 3, TOOLTIP_BG);
        c.fill(x + w + 3, y - 3, x + w + 4, y + h + 3, TOOLTIP_BG);
        c.gradient(x - 3, y - 2, x - 2, y + h + 2, TOOLTIP_BORDER_TOP, TOOLTIP_BORDER_BOTTOM);
        c.gradient(x + w + 2, y - 2, x + w + 3, y + h + 2, TOOLTIP_BORDER_TOP, TOOLTIP_BORDER_BOTTOM);
        c.fill(x - 3, y - 3, x + w + 3, y - 2, TOOLTIP_BORDER_TOP);
        c.fill(x - 3, y + h + 2, x + w + 3, y + h + 3, TOOLTIP_BORDER_BOTTOM);
        int yy = y;
        for (int i = 0; i < n; i++) {
            formattedText(tooltip.get(i), x, yy, tooltipColor, true);
            yy += i == 0 ? 12 : 10;
        }
    }

    public void overlay(Runnable r) {
        overlay = r;
    }

    // ------------------------------------------------------------------------------------------
    // Widgets
    // ------------------------------------------------------------------------------------------

    public enum Style {
        PRIMARY,
        SECONDARY,
        GHOST,
        DANGER
    }

    public boolean button(String id, Rect r, String label, Style style) {
        boolean hover = hovered(r);
        float h = anim("btn:" + id, hover ? 1 : 0);
        int base;
        int fg;
        int border;
        switch (style) {
            case PRIMARY -> {
                base = Theme.mix(t.accentDim, t.accent, 0.35f + 0.3f * h);
                fg = t.onAccent;
                border = t.accent;
            }
            case DANGER -> {
                base = Theme.alpha(t.negative, 0.25f + 0.2f * h);
                fg = t.text;
                border = t.negative;
            }
            case GHOST -> {
                base = Theme.alpha(t.surfaceHover, h);
                fg = hover ? t.text : t.textDim;
                border = 0;
            }
            default -> {
                base = Theme.mix(t.surfaceRaised, t.surfaceHover, h);
                fg = t.text;
                border = hover ? t.borderStrong : t.border;
            }
        }
        panel(r, base, border);
        String l = fit(label, r.w() - 6);
        c.text(l, r.x() + (r.w() - c.textWidth(l)) / 2, r.y() + (r.h() - 8) / 2, fg, false);
        return clicked(r);
    }

    public boolean chip(String id, Rect r, String label, boolean selected) {
        boolean hover = hovered(r);
        int fill = selected ? Theme.alpha(t.accent, 0.22f) : hover ? t.surfaceHover : t.surfaceRaised;
        int border = selected ? t.accent : hover ? t.borderStrong : t.border;
        panel(r, fill, border);
        String l = (selected ? "✔ " : "") + label;
        l = fit(l, r.w() - 6);
        c.text(l, r.x() + (r.w() - c.textWidth(l)) / 2, r.y() + (r.h() - 8) / 2, selected ? t.text : t.textDim, false);
        return clicked(r);
    }

    public int chipWidth(String label, boolean selected) {
        return c.textWidth((selected ? "✔ " : "") + label) + 10;
    }

    /** On/off switch; returns the new value. Also labelled ON/OFF for accessibility. */
    public boolean toggle(String id, Rect r, boolean value) {
        float k = anim("tog:" + id, value ? 1 : 0);
        Rect track = new Rect(r.x(), r.y() + (r.h() - 10) / 2, 20, 10);
        panel(track, Theme.mix(t.border, t.accentDim, k), value ? t.accent : t.borderStrong);
        int knobX = track.x() + 1 + Math.round(k * 10);
        c.fill(knobX, track.y() + 1, knobX + 8, track.bottom() - 1, value ? t.accent : t.textDim);
        c.text(value ? "ON" : "OFF", track.right() + 4, track.y() + 1, value ? t.text : t.textFaint, false);
        if (clicked(new Rect(r.x(), r.y(), Math.max(44, r.w()), r.h()))) {
            return !value;
        }
        return value;
    }

    /** Horizontal slider; drag or click to set. Returns new value. */
    public double slider(String id, Rect r, double value, double min, double max) {
        Rect track = new Rect(r.x(), r.y() + r.h() / 2 - 1, r.w(), 3);
        c.fill(track.x(), track.y(), track.right(), track.bottom(), t.border);
        double frac = (value - min) / (max - min);
        int fx = track.x() + (int) Math.round(frac * track.w());
        c.fill(track.x(), track.y(), fx, track.bottom(), t.accent);
        c.fill(fx - 2, r.y() + 2, fx + 2, r.bottom() - 2, hovered(r) || id.equals(pressedId) ? t.text : t.textDim);
        if (clicked(r)) {
            pressedId = id;
        }
        if (id.equals(pressedId) && mouseDown) {
            double f = (mouseX - track.x()) / track.w();
            return min + Math.max(0, Math.min(1, f)) * (max - min);
        }
        return value;
    }

    /**
     * Text input. Drawn by the UI; the platform overlays a native text box at the same rectangle.
     * Returns the current value.
     */
    public String textField(String id, Rect r, String placeholder) {
        return textField(id, r, placeholder, DEFAULT_MAX_LENGTH);
    }

    /** A text field that takes up to {@code maxLength} characters (e.g. a large paste). */
    public String textField(String id, Rect r, String placeholder, int maxLength) {
        boolean hover = hovered(r);
        panel(r, t.surface, hover ? t.borderStrong : t.border);
        String v = text(id);
        int[] cr = clipStack.peek();
        Rect clipRect = cr == null ? null : new Rect(cr[0], cr[1], Math.max(0, cr[2] - cr[0]), Math.max(0, cr[3] - cr[1]));
        textFields.add(new TextField(id, r.inset(4, 0), v, placeholder, id.equals(focusRequest), clipRect, maxLength));
        if (!hostedText) {
            String shown = v.isEmpty() ? placeholder : v;
            c.text(fit(shown, r.w() - 8), r.x() + 4, r.y() + (r.h() - 8) / 2, v.isEmpty() ? t.textFaint : t.text, false);
        }
        return v;
    }

    /** When true, text fields are rendered by the platform host (vanilla text boxes). */
    public boolean hostedText;

    /**
     * Scrollable region. Call {@link #beginScroll}, draw content offset by the returned value, then
     * {@link #endScroll}. Wheel, PageUp/PageDown and the scrollbar track all scroll.
     */
    public int beginScroll(String id, Rect r, int contentHeight) {
        // Pages that only know their height once drawn pass an estimate: the height measured last frame wins, so
        // the whole content can always be reached (and no empty space lies past its end).
        Integer measured = measuredHeight.get(id);
        if (measured != null) {
            contentHeight = measured;
        }
        double off = scrollOffset.getOrDefault(id, 0.0);
        double wheel = scrolled(r);
        off -= wheel * 24;
        if (r.contains(mouseX, mouseY)) {
            // Keyboard: Page Up / Page Down move a screenful, Home / End go to the top / bottom.
            if (key(Key.PAGE_DOWN)) {
                off += Math.max(24, r.h() - 24);
            }
            if (key(Key.PAGE_UP)) {
                off -= Math.max(24, r.h() - 24);
            }
            if (key(Key.HOME)) {
                off = 0;
            }
            if (key(Key.END)) {
                off = Double.MAX_VALUE;
            }
        }
        int max = Math.max(0, contentHeight - r.h());
        if (max > 0) {
            // The scrollbar: click anywhere on its track to jump there, or drag it. Tested before the content is drawn
            // so a full-width card cannot take the click.
            Rect track = scrollTrack(r);
            String bar = "sb:" + id;
            if (clicked(track)) {
                pressedId = bar;
            }
            if (bar.equals(pressedId) && mouseDown) {
                int barH = scrollBarHeight(r, contentHeight);
                double f = (mouseY - r.y() - barH / 2.0) / Math.max(1, r.h() - barH);
                off = Math.max(0, Math.min(1, f)) * max;
            }
        }
        off = Math.max(0, Math.min(max, off));
        scrollOffset.put(id, off);
        clip(r);
        return (int) Math.round(off);
    }

    private static Rect scrollTrack(Rect r) {
        return new Rect(r.right() - 6, r.y(), 6, r.h());
    }

    private static int scrollBarHeight(Rect r, int contentHeight) {
        return Math.max(12, r.h() * r.h() / Math.max(1, contentHeight));
    }

    public void endScroll(String id, Rect r, int contentHeight) {
        unclip();
        measuredHeight.put(id, Math.max(0, contentHeight));
        int max = Math.max(0, contentHeight - r.h());
        if (max > 0) {
            double off = scrollOffset.getOrDefault(id, 0.0);
            int barH = scrollBarHeight(r, contentHeight);
            int barY = r.y() + (int) ((r.h() - barH) * (off / max));
            Rect track = scrollTrack(r);
            boolean active = hovered(track) || ("sb:" + id).equals(pressedId);
            int w = active ? 4 : 3;
            c.fill(r.right() - w, r.y(), r.right(), r.bottom(), Theme.alpha(t.border, 0.6f));
            c.fill(r.right() - w, barY, r.right(), barY + barH, active ? t.textDim : t.textFaint);
        }
    }

    public void scrollTo(String id, double offset) {
        scrollOffset.put(id, Math.max(0, offset));
    }

    public double scrollOffset(String id) {
        return scrollOffset.getOrDefault(id, 0.0);
    }

    /** Cycling selector for enum-like choices; returns the new selection. */
    /** Closes any open dropdown; true when one was open (Escape closes the dropdown, not the screen). */
    public boolean closeDropdowns() {
        boolean any = false;
        for (Map.Entry<String, Float> e : anims.entrySet()) {
            if (e.getKey().startsWith("dd:") && e.getValue() > 0.5f) {
                e.setValue(0f);
                any = true;
            }
        }
        return any;
    }

    /** A choice among a few options; opens as a dropdown list (kept for existing call sites). */
    public String cycle(String id, Rect r, String current, List<String> options) {
        return dropdown(id, r, current, options);
    }

    /**
     * Searchable dropdown: shows the current value; when open, lists options (filtered by the
     * typed query) in an overlay. Returns the chosen value or {@code current}.
     */
    /**
     * A dropdown list: click to open, click an option to choose it. Long lists scroll with the wheel (a
     * scrollbar shows where you are) and get a search box; the list opens upwards when there is no room below.
     * Escape or a click elsewhere closes it.
     */
    public String dropdown(String id, Rect r, String current, List<String> options) {
        boolean open = anims.getOrDefault("dd:" + id, 0f) > 0.5f;
        boolean hover = hovered(r);
        panel(r, hover || open ? t.surfaceHover : t.surfaceRaised, open ? t.accent : hover ? t.borderStrong : t.border);
        c.text(fit(current, r.w() - 16), r.x() + 4, r.y() + (r.h() - 8) / 2, t.text, false);
        c.text(open ? "▴" : "▾", r.right() - 9, r.y() + (r.h() - 8) / 2, t.textDim, false);
        if (clicked(r)) {
            anims.put("dd:" + id, open ? 0f : 1f);
            scrollOffset.put("dd:" + id, 0.0);
            setText(id + ":q", "");
            return current;
        }
        if (!open) {
            return current;
        }
        if (keys.contains(Key.ESCAPE)) {
            keys.remove(Key.ESCAPE);
            anims.put("dd:" + id, 0f);
            return current;
        }
        boolean searchable = options.size() > 8;
        String query = searchable ? text(id + ":q").toLowerCase(java.util.Locale.ROOT) : "";
        List<String> shown = options.stream().filter(o -> query.isEmpty() || o.toLowerCase(java.util.Locale.ROOT).contains(query)).toList();
        int rowH = 12;
        int top = searchable ? 16 : 2;
        int visibleRows = Math.max(1, Math.min(10, shown.size()));
        int h = top + visibleRows * rowH + 4;
        int w = Math.max(r.w(), 110);
        int x = Math.min(r.x(), c.width() - w - 2);
        int y = r.bottom() + 1 + h <= c.height() - 2 ? r.bottom() + 1 : Math.max(2, r.y() - 1 - h);
        Rect box = new Rect(Math.max(2, x), y, w, h);
        String[] chosen = {null};
        reservedNext = box;
        overlay(() -> {
            panel(box, Theme.alpha(t.overlay | 0xFF000000, 0.965f), t.accent);
            if (searchable) {
                textField(id + ":q", new Rect(box.x() + 2, box.y() + 2, box.w() - 4, 12), "Search...");
            }
            int maxOff = Math.max(0, shown.size() - visibleRows);
            double off = scrollOffset.getOrDefault("dd:" + id, 0.0);
            double wheel = scrolled(box);
            if (wheel != 0) {
                off = Math.max(0, Math.min(maxOff, off - Math.signum(wheel) * Math.max(1, Math.round(Math.abs(wheel)))));
                scrollOffset.put("dd:" + id, off);
            }
            int first = (int) Math.min(maxOff, Math.round(off));
            int ry = box.y() + top;
            for (int i = first; i < Math.min(shown.size(), first + visibleRows); i++) {
                Rect row = new Rect(box.x() + 2, ry, box.w() - (maxOff > 0 ? 8 : 4), rowH);
                if (hovered(row)) {
                    c.fill(row.x(), row.y(), row.right(), row.bottom(), t.surfaceHover);
                }
                String o = shown.get(i);
                c.text(fit(o, row.w() - 4), row.x() + 3, row.y() + 2, o.equals(current) ? t.accent : t.text, false);
                if (clicked(row)) {
                    chosen[0] = o;
                }
                ry += rowH;
            }
            if (shown.isEmpty()) {
                c.text("No matches", box.x() + 5, box.y() + top + 2, t.textFaint, false);
            }
            if (maxOff > 0) {
                // Scrollbar: where the visible rows sit in the whole list.
                int trackY = box.y() + top;
                int trackH = visibleRows * rowH;
                int thumbH = Math.max(6, trackH * visibleRows / shown.size());
                int thumbY = trackY + (int) ((trackH - thumbH) * (first / (double) maxOff));
                c.fill(box.right() - 5, trackY, box.right() - 3, trackY + trackH, Theme.alpha(t.border, 0.6f));
                c.fill(box.right() - 5, thumbY, box.right() - 3, thumbY + thumbH, t.accent);
            }
            if (hasPendingClick()) {
                anims.put("dd:" + id, 0f);
            }
            swallowClicks(box);
        });
        // The overlay runs at end of frame; apply its result on the next frame.
        String pending = texts.remove(id + ":chosen");
        if (pending != null) {
            anims.put("dd:" + id, 0f);
            return pending;
        }
        Runnable prev = overlay;
        overlay = () -> {
            prev.run();
            if (chosen[0] != null) {
                texts.put(id + ":chosen", chosen[0]);
            }
        };
        return current;
    }
}
