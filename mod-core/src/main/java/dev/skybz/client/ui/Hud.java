package dev.skybz.client.ui;

import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.bazaar.BazaarMenu;
import dev.skybz.client.bazaar.OrderWatch;
import dev.skybz.client.bazaar.Standing;
import dev.skybz.client.exec.BazaarExecutor;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import dev.skybz.client.net.Book;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The on-screen HUD, in a corner of the screen (moved by the offsets, scaled by the HUD scale), in three layouts:
 *
 * <ul>
 *   <li><b>Compact:</b> state, equity and today's profit, and one line per open position with where its order stands.
 *   <li><b>Normal:</b> adds purse, slots and money in orders, buy and sell progress bars, the executor's line, your own
 *       orders from Manage Orders, and warnings.
 *   <li><b>Detailed:</b> adds prices, cost and expected profit for every position, and the best opportunities.
 * </ul>
 *
 * Toasts for sales, fills, outbids, stop-losses, errors and kill switch changes stack beside it. Draws only.
 */
public final class Hud {
    private final ClientContext ctx;
    private final Ui ui = new Ui();

    public Hud(ClientContext ctx) {
        this.ctx = ctx;
    }

    static final int[] WIDTHS = {170, 220, 270};

    public void render(Canvas c, long now) {
        boolean panel = ctx.config.hudEnabled && (ctx.config.hudWhenOffline || ctx.client.status == BackendClient.Status.ONLINE);
        List<ClientContext.Toast> toasts = ctx.toasts();
        if (!panel && toasts.isEmpty()) {
            return;
        }
        ui.begin(c, Theme.of(ctx.config.theme, false, false), -1, -1, now);
        try {
            float s = ctx.config.hudScale;
            int cw = Math.round(c.width() / s);
            int ch = Math.round(c.height() / s);
            c.pushScale(s, 0, 0);
            try {
                layout(cw, ch, panel, toasts, now);
            } finally {
                c.popScale();
            }
        } finally {
            ui.end();
        }
    }

    private void layout(int cw, int ch, boolean panel, List<ClientContext.Toast> toasts, long now) {
        int corner = ctx.config.hudCorner;
        boolean right = corner == 1 || corner == 3;
        boolean bottom = corner >= 2;
        int w = WIDTHS[ctx.config.hudLayout];
        int x = (right ? cw - w - 4 : 4) + ctx.config.hudOffsetX;
        x = Math.max(0, Math.min(cw - w, x));
        int y = (bottom ? ch - 4 : 4) + ctx.config.hudOffsetY;
        if (panel) {
            List<Row> rows = rows(now);
            int h = height(rows);
            int top = Math.max(0, Math.min(ch - h, bottom ? y - h : y));
            Rect r = new Rect(x, top, w, h);
            draw(r, rows);
            y = bottom ? r.y() - 3 : r.bottom() + 3;
        }
        for (ClientContext.Toast t : toasts) {
            int lines = Math.max(1, ui.wrap(t.body() == null ? "" : t.body(), w - 10).size());
            int h = 14 + 10 * Math.min(3, lines);
            Rect r = new Rect(x, bottom ? y - h : y, w, h);
            drawToast(r, t, now);
            y = bottom ? r.y() - 3 : r.bottom() + 3;
        }
    }

    // --- content --------------------------------------------------------------------------------------------------

    /** One row of the HUD. */
    record Row(Kind kind, String left, String right, int leftColor, int rightColor, double a, double b, int barA, int barB) {
        enum Kind {
            HEADER,
            KV,
            TEXT,
            SECTION,
            POSITION,
            BARS
        }
    }

    private Row kv(String l, String r, int lc, int rc) {
        return new Row(Row.Kind.KV, l, r, lc, rc, 0, 0, 0, 0);
    }

    private Row text(String s, int c) {
        return new Row(Row.Kind.TEXT, s, "", c, 0, 0, 0, 0, 0);
    }

    private Row section(String s) {
        return new Row(Row.Kind.SECTION, s, "", ui.t.textFaint, 0, 0, 0, 0, 0);
    }

    List<Row> rows(long now) {
        Theme t = ui.t;
        int layout = ctx.config.hudLayout;
        List<Row> out = new ArrayList<>();
        Api.Orders o = ctx.client.orders;
        if (ctx.client.status != BackendClient.Status.ONLINE || o == null) {
            String s = switch (ctx.client.status) {
                case NO_TOKEN -> "set /skybz token";
                case UNAUTHORIZED -> "token refused";
                case OFFLINE -> "backend offline";
                default -> "connecting...";
            };
            out.add(new Row(Row.Kind.HEADER, "SkyBz", s, t.accent, ctx.client.status == BackendClient.Status.CONNECTING ? t.textDim : t.negative, 0, 0,
                    0, 0));
            addExecutor(out, t, layout);
            addWatched(out, t, layout);
            return out;
        }
        Api.Manager m = o.manager();
        Api.Control ctl = m.control();
        out.add(new Row(Row.Kind.HEADER, "SkyBz", "", t.accent, 0, 0, 0, 0, 0));
        Api.Paper p = o.paper();
        double gain = p.equity() - p.startedWith();
        Api.Window day = window("day");
        out.add(kv(Format.coins(p.equity()) + (ctl.dryRun() ? " paper" : ""), Format.signed(gain), t.text, t.signed(gain)));
        out.add(kv(day == null ? "Today -" : "Today " + Format.signed(day.profit()) + " · " + day.flips() + " sold", m.slotsUsed() + "/" + m.slots() + " slots",
                day == null ? t.textDim : t.signed(day.profit()), t.textDim));
        if (layout >= 1) {
            out.add(kv("Purse " + Format.coins(p.purse()), Format.coins(m.committed()) + " in play", t.textDim, t.textDim));
            Api.Window hour = window("hour");
            if (hour != null) {
                out.add(kv("Last hour " + Format.signed(hour.profit()), Format.coins(hour.volume()) + " traded", t.signed(hour.profit()), t.textFaint));
            }
        }
        addWarnings(out, t, ctl, now);
        List<Api.OpenFlip> open = m.open();
        int max = layout == 0 ? Math.min(ctx.config.hudRows, 6) : ctx.config.hudRows;
        if (!open.isEmpty() && max > 0) {
            out.add(section("POSITIONS (" + open.size() + ")"));
            for (Api.OpenFlip f : open.subList(0, Math.min(max, open.size()))) {
                addPosition(out, t, f, layout, now);
            }
            if (open.size() > max) {
                out.add(text("+" + (open.size() - max) + " more", t.textFaint));
            }
        } else if (open.isEmpty() && layout >= 1) {
            out.add(text(ctl.running() ? "No positions: waiting for a flip that passes your rules." : "No positions. Start to trade.", t.textFaint));
        }
        addExecutor(out, t, layout);
        addWatched(out, t, layout);
        if (layout == 2 || ctx.config.hudShowOpportunities) {
            addOpportunities(out, t);
        }
        return out;
    }

    private Api.Window window(String key) {
        Api.Profit pr = ctx.client.profit;
        return pr == null || pr.windows() == null ? null : pr.windows().get(key);
    }

    private void addWarnings(List<Row> out, Theme t, Api.Control ctl, long now) {
        if (ctl.killed()) {
            out.add(text("KILL SWITCH ON" + (ctl.killReason() == null ? "" : ": " + ctl.killReason()), t.negative));
        }
        var st = ctx.link == null ? null : ctx.link.status;
        if (st != null && st.fault() != null) {
            out.add(text("Executor fault: " + st.fault(), t.negative));
        }
        var x = ctx.executor;
        if (!ctl.dryRun() && x != null && x.mode() == BazaarExecutor.Mode.OFF && ctl.running()) {
            out.add(text("LIVE but the executor is off: nothing is placed.", t.warning));
        }
        if (x != null && x.mode() != BazaarExecutor.Mode.OFF && Boolean.FALSE.equals(x.cookie)) {
            out.add(text("No Cookie Buff: the executor can't open the Bazaar here.", t.warning));
        }
        Book b = ctx.client.book;
        if (b.lastUpdated > 0 && now - b.lastUpdated > 120_000) {
            out.add(text("Market data is " + Format.duration(now - b.lastUpdated) + " old.", t.warning));
        }
    }

    /** Where a SkyBz order stands against the real book (in paper mode: where it would stand). */
    private Standing standing(Api.OpenFlip f, Api.Order o, boolean buy) {
        if (o == null) {
            return null;
        }
        Book.Product p = ctx.client.book.get(f.productId());
        return Standing.of(buy ? BazaarMenu.Side.BUY : BazaarMenu.Side.SELL, o.price(), o.filled() >= o.amount(), p);
    }

    private void addPosition(List<Row> out, Theme t, Api.OpenFlip f, int layout, long now) {
        Book.Product bp = ctx.client.book.get(f.productId());
        String name = bp != null ? bp.displayName() : Format.product(f.productId());
        boolean buying = "buying".equals(f.state()) && f.buy() != null && f.buy().live();
        Api.Order live = buying ? f.buy() : f.liveSell();
        Standing st = standing(f, live, buying);
        String state = f.stopLoss() ? "STOP-LOSS" : live == null ? f.state().toUpperCase(Locale.ROOT)
                : (buying ? "BUY " : "SELL ") + (st == null ? "" : BazaarOverlay.label(st.state()));
        int color = f.stopLoss() ? t.negative : st == null ? t.textDim : BazaarOverlay.color(st.state(), t);
        out.add(new Row(Row.Kind.POSITION, name, state, f.stopLoss() ? t.negative : t.text, color, 0, 0, 0, 0));
        if (layout >= 1) {
            Api.Order b = f.buy();
            double bought = b == null || b.amount() == 0 ? 0 : b.filled() / (double) b.amount();
            double sold = f.boughtItems() == 0 ? 0 : f.sold() / (double) f.boughtItems();
            out.add(new Row(Row.Kind.BARS, "", "", 0, 0, bought, sold, t.accent, t.positive));
        }
        if (layout == 2) {
            Api.Order b = f.buy();
            String prices = (b == null ? "" : "B " + Format.price(b.price()) + " " + b.filled() + "/" + b.amount())
                    + (f.liveSell() != null ? "  S " + Format.price(f.liveSell().price()) + " " + f.sold() + "/" + f.boughtItems() : "");
            out.add(text(prices, t.textDim));
            String gap = st != null && st.state() == Standing.State.OUTBID ? "  behind " + Format.price(st.gap()) : "";
            out.add(kv("exp " + Format.signed(f.expectedProfit()) + gap, Format.duration(now - f.openedAt()), t.signed(f.expectedProfit()), t.textFaint));
        }
    }

    private void addExecutor(List<Row> out, Theme t, int layout) {
        var x = ctx.executor;
        if (x == null || !ctx.config.hudShowExecutor || (layout == 0 && x.mode() == BazaarExecutor.Mode.OFF)) {
            return;
        }
        out.add(section("EXECUTOR"));
        int mc = switch (x.mode()) {
            case OFF -> t.textDim;
            case ASSIST -> t.warning;
            case AUTO -> t.negative;
        };
        var st = ctx.link == null ? null : ctx.link.status;
        String q = st == null ? "backend ?" : Boolean.TRUE.equals(st.live()) ? (st.queued() == null ? 0 : st.queued()) + " queued" : "paper";
        out.add(kv(x.mode().name(), q, mc, t.textDim));
        if (x.mode() != BazaarExecutor.Mode.OFF || layout == 2) {
            out.add(text(x.activity(), t.textFaint));
        }
    }

    private void addWatched(List<Row> out, Theme t, int layout) {
        if (!ctx.config.hudShowWatched || layout == 0) {
            return;
        }
        List<OrderWatch.Watched> list = ctx.watch.all();
        if (list.isEmpty()) {
            return;
        }
        out.add(section("YOUR ORDERS (" + list.size() + ")"));
        int shown = 0;
        for (OrderWatch.Watched w : list) {
            if (shown++ >= (layout == 2 ? 10 : 5)) {
                out.add(text("+" + (list.size() - shown + 1) + " more in Manage Orders", t.textFaint));
                break;
            }
            Standing.State s = w.standing() == null ? Standing.State.UNKNOWN : w.standing().state();
            String right = s == Standing.State.OUTBID && w.standing() != null ? "-" + Format.price(w.standing().gap()) : BazaarOverlay.label(s);
            out.add(kv((w.side() == BazaarMenu.Side.BUY ? "B " : "S ") + w.name(), right, t.text, BazaarOverlay.color(s, t)));
        }
    }

    private void addOpportunities(List<Row> out, Theme t) {
        Api.Flips fl = ctx.client.flips;
        if (fl == null || fl.flips() == null || fl.flips().isEmpty()) {
            return;
        }
        out.add(section("BEST NOW"));
        for (Api.Candidate c : fl.flips().subList(0, Math.min(3, fl.flips().size()))) {
            Book.Product bp = ctx.client.book.get(c.productId());
            String name = bp != null ? bp.displayName() : Format.product(c.productId());
            out.add(kv(name, Format.coins(c.profitPerHour()) + "/h", t.text, t.positive));
        }
    }

    // --- drawing --------------------------------------------------------------------------------------------------

    static int rowHeight(Row r) {
        return switch (r.kind()) {
            case HEADER -> 13;
            case SECTION -> 12;
            case BARS -> 5;
            default -> 10;
        };
    }

    int height(List<Row> rows) {
        int h = 7;
        for (Row r : rows) {
            h += rowHeight(r);
        }
        return h;
    }

    private void draw(Rect r, List<Row> rows) {
        Theme t = ui.t;
        ui.panel(r, t.overlay, t.border);
        int x = r.x() + 5;
        int right = r.right() - 5;
        int y = r.y() + 4;
        for (Row row : rows) {
            switch (row.kind()) {
                case HEADER -> {
                    ui.text(row.left(), x, y, row.leftColor());
                    if (!row.right().isEmpty()) {
                        ui.text(row.right(), x + ui.width(row.left()) + 6, y, row.rightColor());
                    } else {
                        drawBadges(right, y - 1);
                    }
                }
                case SECTION -> {
                    ui.hline(r.x() + 3, r.right() - 3, y + 1, t.border);
                    ui.text(row.left(), x, y + 3, row.leftColor());
                }
                case KV, POSITION -> {
                    int rw = ui.width(row.right());
                    ui.text(ui.fit(row.left(), right - x - rw - 5), x, y, row.leftColor());
                    ui.textRight(row.right(), right, y, row.rightColor());
                }
                case TEXT -> ui.text(ui.fit(row.left(), right - x), x, y, row.leftColor());
                case BARS -> {
                    int half = (right - x - 4) / 2;
                    ui.meter(new Rect(x, y, half, 2), row.a(), row.barA());
                    ui.meter(new Rect(x + half + 4, y, half, 2), row.b(), row.barB());
                }
            }
            y += rowHeight(row);
        }
    }

    private void drawBadges(int right, int y) {
        Theme t = ui.t;
        Api.Orders o = ctx.client.orders;
        if (o == null) {
            return;
        }
        Api.Control ctl = o.manager().control();
        int bx = right;
        String paper = ctl.dryRun() ? "PAPER" : "LIVE";
        bx -= ui.badgeWidth(paper);
        ui.badge(bx, y, paper, ctl.dryRun() ? t.warning : t.negative);
        String mode = ctl.label();
        bx -= ui.badgeWidth(mode) + 3;
        ui.badge(bx, y, mode, ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) ? t.warning : t.textDim);
        var x = ctx.executor;
        if (x != null && x.mode() != BazaarExecutor.Mode.OFF) {
            String e = "EXEC " + x.mode();
            bx -= ui.badgeWidth(e) + 3;
            ui.badge(bx, y, e, x.mode() == BazaarExecutor.Mode.AUTO ? t.negative : t.warning);
        }
    }

    private void drawToast(Rect r, ClientContext.Toast toast, long now) {
        Theme t = ui.t;
        int color = switch (toast.tone()) {
            case GOOD -> t.positive;
            case BAD -> t.negative;
            case WARN -> t.warning;
            case INFO -> t.info;
        };
        // Fade out over the last half second.
        float a = Math.max(0f, Math.min(1f, (toast.until() - now) / 500f));
        ui.panel(r, Theme.alpha(t.overlay, a), Theme.alpha(color, a));
        ui.text(ui.fit(toast.title(), r.w() - 10), r.x() + 5, r.y() + 4, Theme.alpha(color, a));
        int y = r.y() + 14;
        List<String> body = ui.wrap(toast.body() == null ? "" : toast.body(), r.w() - 10);
        for (String line : body.subList(0, Math.min(3, body.size()))) {
            ui.text(line, r.x() + 5, y, Theme.alpha(t.text, a));
            y += 10;
        }
    }
}
