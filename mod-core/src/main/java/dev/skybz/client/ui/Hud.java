package dev.skybz.client.ui;

import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.bazaar.BazaarMenu;
import dev.skybz.client.bazaar.OrderWatch;
import dev.skybz.client.bazaar.Standing;
import dev.skybz.client.ExecView;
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
 *   <li><b>Normal:</b> adds purse, slots and money in orders, buy and sell progress bars, your own
 *       orders from Manage Orders, and warnings.
 *   <li><b>Detailed:</b> adds prices, cost and expected profit for every position, and the best opportunities.
 *   <li><b>Dock:</b> a full-height panel down one side of the screen (SkyBz runs on a flipping-only account): the
 *       account, every position with prices and queue, inventory and stash, your orders, the watchlist,
 *       the best opportunities and recent activity, trimmed from the bottom when the screen is short.
 * </ul>
 *
 * <ul>
 *   <li><b>Chips</b> (the default, SkyFlip's way): one line of small status chips in the corner (state, today, the
 *       daily limit, slots) and a chip for each thing that needs you (kill switch,
 *       fault, stale data, outbid orders, a full inventory). Everything else lives in the window.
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

    static final int[] WIDTHS = {180, 230, 280};
    /** Inner padding of the panels. */
    static final int PAD_X = 8;
    static final int PAD_Y = 7;

    /** True while a menu or other screen (not chat) is open: the HUD then draws nothing, so it never covers a menu. */
    private volatile boolean menuOpen;

    public void render(Canvas c, long now) {
        render(c, now, false);
    }

    /** Draws the HUD, or nothing while {@code menuOpen} (a menu, the Bazaar or any other screen but chat). */
    public void render(Canvas c, long now, boolean menuOpen) {
        this.menuOpen = menuOpen;
        if (menuOpen) {
            return;
        }
        // Asleep under SkyCoord: toasts only (fills, sales, outbids are still news), no panel.
        boolean panel = !ctx.dormant && ctx.config.hudEnabled && (ctx.config.hudWhenOffline || ctx.client.status == BackendClient.Status.ONLINE);
        List<ClientContext.Toast> toasts = ctx.toasts();
        if (!panel && toasts.isEmpty()) {
            return;
        }
        ui.begin(c, ctx.theme(), -1, -1, now);
        try {
            float s = ctx.hudScale();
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
        if (ctx.config.hudLayout == 3) {
            layoutDock(cw, ch, panel, toasts, now);
            return;
        }
        if (ctx.config.hudLayout == 4) {
            layoutChips(cw, ch, panel, toasts, now);
            return;
        }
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
            int h = toastHeight(t, w);
            Rect r = new Rect(x, bottom ? y - h : y, w, h);
            drawToast(r, t, now);
            y = bottom ? r.y() - 4 : r.bottom() + 4;
        }
    }

    /**
     * A status chip in SkyCoord's style (dark card, thin border): a dim label, the value in its colour, and a status dot
     * when {@code dot} is set (the dot takes the colour, the value stays plain text).
     */
    record Chip(String label, String text, int color, boolean dot) {
        Chip(String text, int color) {
            this("", text, color, false);
        }

        Chip(String label, String text, int color) {
            this(label, text, color, false);
        }
    }

    private int chipWidth(Chip c) {
        return ui.width(c.label() + c.text()) + 8 + (c.dot() ? 9 : 0);
    }

    private void drawChip(int x, int y, Chip c) {
        Theme t = ui.t;
        ui.panel(new Rect(x, y, chipWidth(c), 11), Theme.alpha(t.overlay, 0.8f), t.border);
        int tx = x + 4;
        if (c.dot()) {
            ui.dot(tx, y + 3, c.color());
            tx += 9;
        }
        if (!c.label().isEmpty()) {
            ui.text(c.label(), tx, y + 2, t.textDim);
            tx += ui.width(c.label());
        }
        ui.text(c.text(), tx, y + 2, c.dot() ? t.text : c.color());
    }

    /** SkyBz's mark: a small diamond in the accent colour, then the name. */
    private int drawBrand(int x, int y) {
        Theme t = ui.t;
        int w = ui.width("SkyBz") + 18;
        ui.panel(new Rect(x, y, w, 11), Theme.alpha(t.overlay, 0.8f), t.border);
        int cx = x + 7;
        int cy = y + 5;
        for (int i = 0; i <= 3; i++) {
            ui.c.fill(cx - i, cy - 3 + i, cx + i + 1, cy - 2 + i, t.accent);
            ui.c.fill(cx - i, cy + 3 - i, cx + i + 1, cy + 4 - i, t.accent);
        }
        ui.text("SkyBz", x + 14, y + 2, t.text);
        return w;
    }

    /**
     * Today's spend against the daily limit: "Spent today 3.2B / 15B" over a thin meter, accent-coloured, amber from
     * 90%. Returns its height (0 without a limit).
     */
    private int drawSpend(int x, int y, int w, long now) {
        Theme t = ui.t;
        double limit = ctx.config.dailyLimitCoins;
        if (limit <= 0) {
            return 0;
        }
        double used = ctx.dailyUsed(now);
        double share = used / limit;
        // SkyCoord's violet, whatever the palette (amber from 90%).
        int color = share >= 0.9 ? t.warning : 0xFFB57BFF;
        ui.panel(new Rect(x, y, w, 15), Theme.alpha(t.overlay, 0.8f), t.border);
        ui.text("Spent today", x + 4, y + 2, t.textDim);
        String v = Format.coins(used) + " / " + Format.coins(limit);
        ui.text(v, x + w - 4 - ui.width(v), y + 2, t.text);
        ui.meter(new Rect(x + 4, y + 11, w - 8, 2), share, color);
        return 15;
    }

    /** The chips in reading order: what SkyBz is doing, then today's numbers, then anything that needs you. */
    List<Chip> chips(long now) {
        Theme t = ui.t;
        List<Chip> out = new ArrayList<>();
        Api.Orders o = ctx.client.orders;
        if (ctx.client.status != BackendClient.Status.ONLINE || o == null) {
            out.add(new Chip(switch (ctx.client.status) {
                case NO_TOKEN -> "Set /skybz token";
                case UNAUTHORIZED -> "Token refused";
                case OFFLINE -> "Backend offline";
                default -> "Connecting";
            }, ctx.client.status == BackendClient.Status.CONNECTING ? t.textDim : t.negative));
            out.set(0, new Chip("", out.get(0).text(), out.get(0).color(), true));
            return out;
        }
        Api.Manager m = o.manager();
        Api.Control ctl = m.control();
        int stateColor = ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) || "liquidating".equals(ctl.mode()) ? t.warning
                : t.textDim;
        out.add(new Chip("", ctl.label().charAt(0) + ctl.label().substring(1).toLowerCase(Locale.ROOT), stateColor, true));
        Api.Window day = window("day");
        if (day != null) {
            out.add(new Chip("Today ", Format.signed(day.profit()), t.signed(day.profit())));
        }
        // This session: realised profit since the game launched (the engine's all-time total, from the first reading).
        Api.Window all = window("all");
        if (all != null) {
            if (ctx.sessionProfitBase == null) {
                ctx.sessionProfitBase = all.profit();
            }
            double session = all.profit() - ctx.sessionProfitBase;
            out.add(new Chip("Session ", Format.signed(session), t.signed(session)));
        }
        out.add(new Chip("Slots ", m.slotsUsed() + "/" + m.slots(), t.text));
        var x = ExecView.of(o);
        // What needs you.
        if (ctl.killed()) {
            out.add(new Chip("", "Kill switch on", t.negative, true));
        }
        if (x != null && x.freeSlots >= 0 && x.freeSlots < 4) {
            out.add(new Chip("", x.freeSlots + " free slots", t.warning, true));
        }
        int outbid = 0;
        for (Api.OpenFlip f : m.open()) {
            boolean buying = "buying".equals(f.state()) && f.buy() != null && f.buy().live();
            Standing st = standing(f, buying ? f.buy() : f.liveSell(), buying);
            if (st != null && st.state() == Standing.State.OUTBID) {
                outbid++;
            }
        }
        if (outbid > 0) {
            out.add(new Chip("", outbid + " outbid", t.warning, true));
        }
        Book b = ctx.client.book;
        if (b.lastUpdated > 0 && now - b.lastUpdated > 120_000) {
            out.add(new Chip("Data ", Format.duration(now - b.lastUpdated) + " old", t.warning));
        }
        return out;
    }

    /** SkyFlip's way: the brand, a wrapping line of chips, and the toasts under them. */
    private void layoutChips(int cw, int ch, boolean panel, List<ClientContext.Toast> toasts, long now) {
        Theme t = ui.t;
        int corner = ctx.config.hudCorner;
        boolean right = corner == 1 || corner == 3;
        boolean bottom = corner >= 2;
        int margin = 4;
        int maxW = Math.min(cw - 2 * margin, 320);
        List<List<Chip>> lines = new ArrayList<>();
        Chip brand = new Chip("", "SkyBz", t.accent);
        if (panel) {
            List<Chip> all = new ArrayList<>();
            all.add(brand);
            all.addAll(chips(now));
            List<Chip> line = new ArrayList<>();
            int lw = 0;
            for (Chip c : all) {
                int w = (c == brand ? ui.width("SkyBz") + 18 : chipWidth(c)) + 3;
                if (!line.isEmpty() && lw + w > maxW) {
                    lines.add(line);
                    line = new ArrayList<>();
                    lw = 0;
                }
                line.add(c);
                lw += w;
            }
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        int lineH = 13;
        int spendW = 150;
        boolean spend = panel && ctx.config.dailyLimitCoins > 0 && ctx.client.orders != null;
        int blockH = lines.size() * lineH + (spend ? 17 : 0);
        int y0 = (bottom ? ch - margin - blockH : right ? Math.max(margin, ctx.reservedTopRight + 4) : margin) + ctx.config.hudOffsetY;
        y0 = Math.max(0, Math.min(ch - blockH, y0));
        int y = y0;
        for (List<Chip> line : lines) {
            int lw = 0;
            for (Chip c : line) {
                lw += (c == brand ? ui.width("SkyBz") + 18 : chipWidth(c)) + 3;
            }
            int x = (right ? cw - margin - lw + 3 : margin) + ctx.config.hudOffsetX;
            x = Math.max(0, Math.min(cw - lw, x));
            for (Chip c : line) {
                if (c == brand) {
                    x += drawBrand(x, y) + 3;
                } else {
                    drawChip(x, y, c);
                    x += chipWidth(c) + 3;
                }
            }
            y += lineH;
        }
        if (spend) {
            int sx = (right ? cw - margin - spendW : margin) + ctx.config.hudOffsetX;
            sx = Math.max(0, Math.min(cw - spendW, sx));
            y += drawSpend(sx, y, spendW, now) + 2;
        }
        int tw = Math.min(220, cw - 2 * margin);
        int tx = right ? cw - margin - tw : margin;
        int ty = bottom ? y0 - 4 : y0 + blockH + (lines.isEmpty() ? 0 : 2);
        for (ClientContext.Toast toast : toasts) {
            int h = toastHeight(toast, tw);
            Rect r = new Rect(tx, bottom ? ty - h : ty, tw, h);
            if (r.y() < 0 || r.bottom() > ch) {
                break;
            }
            drawToast(r, toast, now);
            ty = bottom ? r.y() - 4 : r.bottom() + 4;
        }
    }

    private int toastHeight(ClientContext.Toast t, int w) {
        int lines = Math.max(1, ui.wrap(t.body() == null ? "" : t.body(), w - 2 * PAD_X).size());
        return 2 * PAD_Y + 12 + 10 * Math.min(3, lines);
    }

    /** The dock: full height, one side; sections are dropped from the least important up when they don't fit. */
    private void layoutDock(int cw, int ch, boolean panel, List<ClientContext.Toast> toasts, long now) {
        boolean right = ctx.config.hudCorner == 1 || ctx.config.hudCorner == 3;
        int w = Math.max(190, Math.min(cw / 2, cw * ctx.config.hudDockWidth / 100));
        int x = right ? cw - w : 0;
        if (panel && ctx.config.hudDockSplit) {
            // Two docks: the account and positions on the main side, the rest on the other. The other side either
            // takes over the scoreboard (shown at its top) or starts below the game's own.
            List<List<Row>> sections = dockSections(now);
            int split = Math.min(2, sections.size());
            List<List<Row>> second = new ArrayList<>();
            boolean replace = replacesScoreboard();
            if (replace) {
                second.add(scoreboardSection());
            }
            second.addAll(sections.subList(split, sections.size()));
            Theme t = ui.t;
            Rect main = new Rect(x, 0, w, ch);
            panel(main);
            drawRows(main, fit(sections.subList(0, split), ch - 2 * PAD_Y - 4), right ? -1 : 1);
            int ox = right ? 0 : cw - w;
            int top = replace ? 0 : belowScoreboard(ch);
            if (ch - top > 60) {
                Rect other = new Rect(ox, top, w, ch - top);
                panel(other);
                drawRows(other, fit(second, other.h() - 2 * PAD_Y - 4), right ? 1 : -1);
            }
        } else if (panel) {
            Rect r = new Rect(x, 0, w, ch);
            List<Row> rows = dockRows(now, ch - 2 * PAD_Y - 4, w);
            panel(r);
            drawRows(r, rows, right ? -1 : 1);
        }
        // Toasts stack beside the dock, at the top.
        int tw = Math.min(220, Math.max(160, cw - w - 12));
        int tx = right ? x - tw - 6 : x + w + 6;
        int y = 6;
        for (ClientContext.Toast t : toasts) {
            int h = toastHeight(t, tw);
            drawToast(new Rect(tx, y, tw, h), t, now);
            y += h + 4;
        }
    }

    /**
     * Where the game's scoreboard ends, in HUD units: vanilla centres it on the right edge, its bottom at half the
     * screen plus a third of its lines' height (9 px a line, in GUI pixels, unscaled by the HUD scale).
     */
    private int belowScoreboard(int ch) {
        ClientContext.Sidebar sb = ctx.sidebar;
        int n = sb == null ? 0 : Math.min(15, sb.lines().size());
        if (n == 0) {
            return 0;
        }
        float s = ctx.hudScale();
        int guiH = Math.round(ch * s);
        int bottom = guiH / 2 + n * 9 / 3 + 1;
        return Math.min(ch, Math.round((bottom + 6) / s));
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
            BARS,
            GAP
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
            addWatched(out, t, layout);
            return out;
        }
        Api.Manager m = o.manager();
        Api.Control ctl = m.control();
        out.add(new Row(Row.Kind.HEADER, "SkyBz", "", t.accent, 0, 0, 0, 0, 0));
        Api.Account p = o.account();
        double gain = p.equity() - p.startedWith();
        Api.Window day = window("day");
        out.add(kv(Format.coins(p.equity()), Format.signed(gain), t.text, t.signed(gain)));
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
        addWatched(out, t, layout);
        if (layout == 2 || ctx.config.hudShowOpportunities) {
            addOpportunities(out, t);
        }
        return out;
    }

    /** The dock's rows, sections in priority order, cut to {@code budget} pixels high. */
    List<Row> dockRows(long now, int budget, int width) {
        List<List<Row>> all = dockSections(now);
        return fit(all, budget);
    }

    /**
     * The dock's sections in priority order: account, positions, inventory, your orders, watchlist,
     * opportunities, activity. The split dock puts the first two on the main side and the rest on the other.
     */
    List<List<Row>> dockSections(long now) {
        Theme t = ui.t;
        List<List<Row>> sections = new ArrayList<>();
        List<Row> head = new ArrayList<>();
        Api.Orders o = ctx.client.orders;
        if (ctx.client.status != BackendClient.Status.ONLINE || o == null) {
            String st = switch (ctx.client.status) {
                case NO_TOKEN -> "set /skybz token";
                case UNAUTHORIZED -> "token refused";
                case OFFLINE -> "backend offline";
                default -> "connecting...";
            };
            head.add(new Row(Row.Kind.HEADER, "SkyBz", st, t.accent, ctx.client.status == BackendClient.Status.CONNECTING ? t.textDim : t.negative, 0, 0, 0,
                    0));
            sections.add(head);
        } else {
            Api.Manager m = o.manager();
            Api.Control ctl = m.control();
            Api.Account p = o.account();
            head.add(new Row(Row.Kind.HEADER, "SkyBz", "", t.accent, 0, 0, 0, 0, 0));
            double gain = p.equity() - p.startedWith();
            head.add(section("ACCOUNT"));
            head.add(kv("Equity " + Format.coins(p.equity()), Format.signed(gain), t.text, t.signed(gain)));
            Api.Window day = window("day");
            Api.Window hour = window("hour");
            head.add(kv(day == null ? "Today -" : "Today " + Format.signed(day.profit()), day == null ? "" : day.flips() + " sold · " + Math.round(
                    day.flips() == 0 ? 0 : 100.0 * day.wins() / day.flips()) + "% won", day == null ? t.textDim : t.signed(day.profit()), t.textDim));
            if (hour != null) {
                head.add(kv("Last hour " + Format.signed(hour.profit()), Format.coins(hour.volume()) + " traded", t.signed(hour.profit()), t.textFaint));
            }
            head.add(kv("Purse " + Format.coins(p.purse()), Format.coins(m.committed()) + " in play", t.textDim, t.textDim));
            head.add(kv("Slots " + m.slotsUsed() + "/" + m.slots(), "placed today " + Format.coins(m.placedToday()), t.textDim, t.textFaint));
            double used = ctx.dailyUsed(now);
            double limit = ctx.config.dailyLimitCoins;
            head.add(kv("Daily limit", Format.coins(used) + " / " + Format.coins(limit), t.textDim, used > limit * 0.9 ? t.warning : t.textFaint));
            head.add(new Row(Row.Kind.BARS, "", "", 0, 0, Math.min(1, used / limit), -1, used > limit * 0.9 ? t.warning : t.accent, 0));
            addWarnings(head, t, ctl, now);
            sections.add(head);

            List<Row> pos = new ArrayList<>();
            List<Api.OpenFlip> open = m.open();
            pos.add(section("POSITIONS (" + open.size() + ")"));
            if (open.isEmpty()) {
                pos.add(text(ctl.running() ? "Waiting for a flip that passes your rules." : "None. Start to trade.", t.textFaint));
            }
            int max = Math.max(1, ctx.config.hudRows == 0 ? open.size() : ctx.config.hudRows);
            for (Api.OpenFlip f : open.subList(0, Math.min(max, open.size()))) {
                addPosition(pos, t, f, 2, now);
                Api.Order b = f.buy();
                if (b != null && b.live() && "buying".equals(f.state())) {
                    long ahead = Standing.itemsAhead(BazaarMenu.Side.BUY, b.price(), b.amount() - b.filled(), ctx.client.book.get(f.productId()));
                    Book.Product bp = ctx.client.book.get(f.productId());
                    if (ahead >= 0 && bp != null) {
                        pos.add(text("  " + Format.coins(ahead) + " ahead · fills in ~" + hours(Standing.hoursFor(ahead + b.amount() - b.filled(),
                                bp.sellsPerHour())), t.textFaint));
                    }
                }
                pos.add(new Row(Row.Kind.GAP, "", "", 0, 0, 0, 0, 0, 0));
            }
            if (open.size() > max) {
                pos.add(text("+" + (open.size() - max) + " more on the Positions page", t.textFaint));
            }
            sections.add(pos);
        }
        List<Row> inv = new ArrayList<>();
        addInventory(inv, t);
        sections.add(inv);
        List<Row> watched = new ArrayList<>();
        addWatched(watched, t, 1);
        sections.add(watched);
        List<Row> wl = new ArrayList<>();
        addWatchlist(wl, t);
        sections.add(wl);
        List<Row> opps = new ArrayList<>();
        if (ctx.config.hudShowOpportunities) {
            addOpportunities(opps, t);
        }
        sections.add(opps);
        List<Row> act = new ArrayList<>();
        addActivity(act, t, now);
        sections.add(act);
        return sections;
    }

    /** Rows from the top while they fit in {@code budget} pixels; the last section that fits partly is cut. */
    static List<Row> fit(List<List<Row>> sections, int budget) {
        List<Row> out = new ArrayList<>();
        int used = 0;
        for (List<Row> sec : sections) {
            for (Row r : sec) {
                int h = dockHeight(r);
                if (used + h > budget) {
                    return out;
                }
                out.add(r);
                used += h;
            }
        }
        return out;
    }

    /** The SkyBlock sidebar as a section, for the split dock that stands in for the scoreboard. */
    List<Row> scoreboardSection() {
        Theme t = ui.t;
        ClientContext.Sidebar sb = ctx.sidebar;
        List<Row> out = new ArrayList<>();
        if (sb == null || sb.lines().isEmpty()) {
            return out;
        }
        String title = sb.title() == null || sb.title().isBlank() ? "SCOREBOARD" : clean(sb.title()).toUpperCase(Locale.ROOT);
        out.add(section(title));
        boolean gap = false;
        for (String raw : sb.lines()) {
            String line = clean(raw);
            String lower = line.toLowerCase(Locale.ROOT);
            if (line.isBlank()) {
                gap = !out.isEmpty();
                continue;
            }
            if (lower.contains("hypixel.net")) {
                continue;
            }
            if (gap) {
                out.add(new Row(Row.Kind.GAP, "", "", 0, 0, 0, 0, 0, 0));
                gap = false;
            }
            int colon = line.indexOf(':');
            int color = lower.startsWith("purse") || lower.startsWith("piggy") ? t.warning : lower.startsWith("bits") ? t.info : t.text;
            // "Purse: 648,967,262" splits into a label and a value; "6:00pm" does not.
            if (colon > 0 && colon < line.length() - 1 && colon < 16 && line.substring(0, colon).matches("[A-Za-z][A-Za-z ]*")) {
                out.add(kv(line.substring(0, colon).trim(), line.substring(colon + 1).trim(), t.textDim, color));
            } else {
                out.add(text(line, color == t.text ? t.textDim : color));
            }
        }
        return out;
    }

    /** Sidebar text without formatting codes or the invisible padding Hypixel puts in its lines. */
    static String clean(String s) {
        return s.replaceAll("\u00a7.", "").replaceAll("[\\p{Cf}\\p{Co}\\p{Cs}]", "").strip();
    }

    /** Whether the split dock is showing the scoreboard, so the game's own should be hidden. */
    public boolean replacesScoreboard() {
        ClientContext.Sidebar sb = ctx.sidebar;
        return !menuOpen && ctx.config.hudEnabled && ctx.config.hudLayout == 3 && ctx.config.hudDockSplit && ctx.config.hudReplaceScoreboard
                && (ctx.config.hudWhenOffline || ctx.client.status == BackendClient.Status.ONLINE) && sb != null && !sb.lines().isEmpty();
    }

    private static String hours(double h) {
        if (!Double.isFinite(h)) {
            return "never";
        }
        return h < 1 ? Math.max(1, Math.round(h * 60)) + " min" : String.format(Locale.ROOT, "%.1f h", h);
    }

    private void addInventory(List<Row> out, Theme t) {
        var x = ExecView.of(ctx.client.orders);
        if (!ctx.config.hudShowInventory || x == null) {
            return;
        }
        out.add(section("INVENTORY"));
        int free = x.freeSlots;
        out.add(kv(free < 0 ? "Free slots ?" : "Free slots " + free + "/36", x.stash == 0 ? "stash empty" : x.stash < 0 ? "items in stash"
                : x.stash + " in stash", free >= 0 && free < 6 ? t.warning : t.textDim, x.stash == 0 ? t.textFaint : t.warning));
        if (free >= 0) {
            out.add(new Row(Row.Kind.BARS, "", "", 0, 0, (36 - free) / 36.0, -1, free < 6 ? t.warning : t.accent, 0));
        }
        Api.Orders o = ctx.client.orders;
        if (o != null) {
            int held = 0;
            for (Api.OpenFlip f : o.manager().open()) {
                held += f.held();
            }
            if (held > 0) {
                out.add(text(held + " claimed items waiting to be listed", t.textDim));
            }
        }
    }

    private void addWatchlist(List<Row> out, Theme t) {
        if (!ctx.config.hudShowWatchlist || ctx.config.bookmarks.isEmpty()) {
            return;
        }
        out.add(section("WATCHLIST"));
        for (String id : ctx.config.bookmarks) {
            Book.Product p = ctx.client.book.get(id);
            String name = p != null ? p.displayName() : Format.product(id);
            String prices = p == null || p.bestBid() == null || p.bestAsk() == null ? "-" : Format.price(p.bestBid()) + " / " + Format.price(p.bestAsk());
            out.add(kv(name, prices, t.text, t.textDim));
        }
    }

    private void addActivity(List<Row> out, Theme t, long now) {
        List<Api.Notice> list = ctx.client.notices;
        if (!ctx.config.hudShowActivity || list == null || list.isEmpty()) {
            return;
        }
        out.add(section("ACTIVITY"));
        for (int i = list.size() - 1; i >= Math.max(0, list.size() - 12); i--) {
            Api.Notice n = list.get(i);
            int color = switch (n.kind() == null ? "" : n.kind()) {
                case "sold" -> n.coins() != null && n.coins() < 0 ? t.negative : t.positive;
                case "stopLoss", "error" -> t.negative;
                case "rejected" -> t.warning;
                default -> t.textDim;
            };
            out.add(kv(n.message() == null ? n.kind() : n.message(), Format.ago(n.at(), now).replace(" ago", ""), color, t.textFaint));
        }
    }

    private Api.Window window(String key) {
        Api.Profit pr = ctx.client.profit;
        return pr == null || pr.windows() == null ? null : pr.windows().get(key);
    }

    private void addWarnings(List<Row> out, Theme t, Api.Control ctl, long now) {
        if (ctl.killed()) {
            out.add(text("KILL SWITCH ON" + (ctl.killReason() == null ? "" : ": " + ctl.killReason()), t.negative));
        }
        Book b = ctx.client.book;
        if (b.lastUpdated > 0 && now - b.lastUpdated > 120_000) {
            out.add(text("Market data is " + Format.duration(now - b.lastUpdated) + " old.", t.warning));
        }
    }

    /** Where a SkyBz order stands against the real book. */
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
            case HEADER -> 15;
            case SECTION -> 15;
            case BARS -> 6;
            case GAP -> 3;
            default -> 11;
        };
    }

    /** The dock spaces rows a little wider. */
    static int dockHeight(Row r) {
        return switch (r.kind()) {
            case HEADER -> 16;
            case SECTION -> 18;
            case BARS -> 7;
            case GAP -> 4;
            default -> 12;
        };
    }

    int height(List<Row> rows) {
        int h = 2 * PAD_Y;
        for (Row r : rows) {
            h += rowHeight(r);
        }
        return h;
    }

    /** A HUD panel at the chosen opacity; the border fades less so the edge stays visible. */
    private void panel(Rect r) {
        int pct = ctx.config.hudOpacity;
        ui.panel(r, Theme.opacity(ui.t.overlay, pct), Theme.opacity(ui.t.border, Math.max(25, pct)));
    }

    private void draw(Rect r, List<Row> rows) {
        panel(r);
        drawRows(r, rows, 0);
    }

    /** Draws rows inside r; {@code dock} is 0 for a corner panel, else the dock's spacing. */
    private void drawRows(Rect r, List<Row> rows, int dock) {
        Theme t = ui.t;
        int x = r.x() + PAD_X;
        int right = r.right() - PAD_X;
        int y = r.y() + PAD_Y;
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
                    int top = dock != 0 ? y + 4 : y + 2;
                    ui.hline(r.x() + 4, r.right() - 4, top, t.border);
                    ui.text(row.left(), x, top + 3, dock != 0 ? t.accent : row.leftColor());
                }
                case GAP -> {}
                case KV, POSITION -> {
                    int rw = ui.width(row.right());
                    ui.text(ui.fit(row.left(), right - x - rw - 5), x, y, row.leftColor());
                    ui.textRight(row.right(), right, y, row.rightColor());
                }
                case TEXT -> ui.text(ui.fit(row.left(), right - x), x, y, row.leftColor());
                case BARS -> {
                    if (row.b() < 0) {
                        ui.meter(new Rect(x, y + 1, right - x, 2), row.a(), row.barA());
                    } else {
                        int half = (right - x - 6) / 2;
                        ui.meter(new Rect(x, y + 1, half, 2), row.a(), row.barA());
                        ui.meter(new Rect(x + half + 6, y + 1, half, 2), row.b(), row.barB());
                    }
                }
            }
            y += dock != 0 ? dockHeight(row) : rowHeight(row);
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
        String mode = ctl.label();
        bx -= ui.badgeWidth(mode);
        ui.badge(bx, y, mode, ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) || "liquidating".equals(ctl.mode()) ? t.warning : t.textDim);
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
        ui.panel(r, Theme.alpha(Theme.opacity(t.overlay, Math.max(60, ctx.config.hudOpacity)), a), Theme.alpha(color, a));
        ui.text(ui.fit(toast.title(), r.w() - 2 * PAD_X), r.x() + PAD_X, r.y() + PAD_Y, Theme.alpha(color, a));
        int y = r.y() + PAD_Y + 12;
        List<String> body = ui.wrap(toast.body() == null ? "" : toast.body(), r.w() - 2 * PAD_X);
        for (String line : body.subList(0, Math.min(3, body.size()))) {
            ui.text(line, r.x() + PAD_X, y, Theme.alpha(t.text, a));
            y += 10;
        }
    }
}
