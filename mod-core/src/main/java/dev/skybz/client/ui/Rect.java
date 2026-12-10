package dev.skybz.client.ui;

/** Immutable rectangle in GUI pixels. */
public record Rect(int x, int y, int w, int h) {
    public int right() {
        return x + w;
    }

    public int bottom() {
        return y + h;
    }

    public boolean contains(double px, double py) {
        return px >= x && px < x + w && py >= y && py < y + h;
    }

    public Rect inset(int d) {
        return new Rect(x + d, y + d, Math.max(0, w - 2 * d), Math.max(0, h - 2 * d));
    }

    public Rect inset(int dx, int dy) {
        return new Rect(x + dx, y + dy, Math.max(0, w - 2 * dx), Math.max(0, h - 2 * dy));
    }

    public Rect row(int offsetY, int height) {
        return new Rect(x, y + offsetY, w, height);
    }

    public Rect left(int width) {
        return new Rect(x, y, Math.min(w, width), h);
    }

    public Rect rightPart(int width) {
        return new Rect(right() - Math.min(w, width), y, Math.min(w, width), h);
    }

    public Rect shrinkLeft(int d) {
        return new Rect(x + d, y, Math.max(0, w - d), h);
    }

    public Rect shrinkTop(int d) {
        return new Rect(x, y + d, w, Math.max(0, h - d));
    }

    /** Splits horizontally into {@code n} equal columns separated by {@code gap}. */
    public Rect[] columns(int n, int gap) {
        Rect[] out = new Rect[n];
        int cw = (w - gap * (n - 1)) / n;
        for (int i = 0; i < n; i++) {
            out[i] = new Rect(x + i * (cw + gap), y, i == n - 1 ? w - i * (cw + gap) : cw, h);
        }
        return out;
    }
}
