package dev.skybz.client.ui;

import java.util.List;

/**
 * Lays out a settings page as rows: a label column, the control, and its hint beside it (or under it when the page is
 * narrow). Every row has the same height and spacing, sections are separated by a heading and a rule, and the page
 * tracks its own height so the scroll region around it always reaches the end.
 */
final class Form {
    static final int ROW = 22;
    static final int CONTROL_H = 16;
    /** Narrowest the hint beside a control may be before it moves under it. */
    static final int HINT_MIN = 150;

    private final Ui ui;
    private final int x;
    private final int w;
    private final int labelW;
    private final int top;
    private int y;

    Form(Ui ui, Rect area, int startY, int labelW) {
        this.ui = ui;
        this.x = area.x();
        this.w = area.w() - 10;
        this.labelW = Math.min(labelW, Math.max(90, w / 2 - 10));
        this.top = startY;
        this.y = startY;
    }

    int y() {
        return y;
    }

    int x() {
        return x;
    }

    int width() {
        return w;
    }

    /** Height used so far, for the scroll region. */
    int height() {
        return y - top;
    }

    void gap(int px) {
        y += px;
    }

    /** A heading with a rule, and an optional line of help under it. */
    void section(String title, String help) {
        if (y > top) {
            y += 12;
        }
        Theme t = ui.t;
        ui.text(title, x, y, t.accent);
        ui.hline(x + ui.width(title) + 8, x + w, y + 4, t.border);
        y += 15;
        if (help != null && !help.isEmpty()) {
            for (String line : ui.wrap(help, w)) {
                ui.text(line, x, y, t.textFaint);
                y += 10;
            }
            y += 5;
        }
    }

    /** Wrapped text in the page's flow. */
    void note(String text, int color) {
        for (String line : ui.wrap(text, w)) {
            ui.text(line, x, y, color);
            y += 10;
        }
        y += 4;
    }

    /** A label and a free line (for read-only values). */
    void value(String label, String value, int color) {
        ui.text(ui.fit(label, labelW - 8), x, y + 4, ui.t.textDim);
        ui.textFit(value, x + labelW, y + 4, w - labelW, color);
        y += 16;
    }

    /**
     * Places one row: draws the label and hint and returns where the control goes. {@code controlW} is the control's
     * width; {@code after} is room kept right of it for a unit or marker.
     */
    Rect row(String label, String hint, int controlW, int after) {
        Theme t = ui.t;
        ui.text(ui.fit(label, labelW - 8), x, y + 4, t.textDim);
        int cw = Math.min(controlW, w - labelW);
        Rect c = new Rect(x + labelW, y, cw, CONTROL_H);
        int hx = c.right() + after + 10;
        int room = x + w - hx;
        int extra = 0;
        if (hint != null && !hint.isEmpty()) {
            if (room >= HINT_MIN) {
                List<String> lines = ui.wrap(hint, room);
                int hy = y + 4;
                for (String l : lines.subList(0, Math.min(2, lines.size()))) {
                    ui.text(l, hx, hy, t.textFaint);
                    hy += 10;
                }
                extra = Math.max(0, (lines.size() > 1 ? 2 : 1) * 10 - 12);
            } else {
                int hy = y + CONTROL_H + 3;
                for (String l : ui.wrap(hint, w - labelW)) {
                    ui.text(l, x + labelW, hy, t.textFaint);
                    hy += 10;
                }
                extra = hy - (y + CONTROL_H + 3) + 2;
            }
        }
        y += ROW + extra;
        return c;
    }

    boolean toggle(String id, String label, boolean value, String hint) {
        return ui.toggle(id, row(label, hint, 60, 0), value);
    }

    String choice(String id, String label, String current, List<String> options, String hint) {
        return ui.cycle(id, row(label, hint, 160, 0), current, options);
    }

    String text(String id, String label, String placeholder, String hint, int width) {
        return ui.textField(id, row(label, hint, width, 0), placeholder);
    }
}
