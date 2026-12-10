package dev.skybz.client.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.Hotkeys;
import dev.skybz.client.bazaar.BazaarMenu;
import dev.skybz.client.bazaar.OrderWatch;
import dev.skybz.client.bazaar.Standing;
import dev.skybz.client.exec.BazaarExecutor;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import dev.skybz.client.net.Book;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The SkyBz window (Right Control). It fills most of the screen (its scale follows the screen unless set in Settings)
 * and has a page for each job:
 *
 * <ul>
 *   <li><b>Overview:</b> start / pause / stop / kill, money tiles, and the open positions.
 *   <li><b>Positions:</b> every open position with its buy and sell orders, where each stands, and Stop buying.
 *   <li><b>Market:</b> SkyBz's ranked opportunities, sortable and searchable, with the full scoring of the one picked.
 *   <li><b>My orders:</b> your own orders from Manage Orders, top / matched / outbid.
 *   <li><b>Activity:</b> what the backend did.
 *   <li><b>Executor:</b> mode, what it sees, its limits and pacing, and going live.
 *   <li><b>Strategy:</b> the backend's risk settings (budget, slots, margins, timings), edited and saved.
 *   <li><b>Settings:</b> connection, window, HUD, Bazaar overlays, alerts, tax, and the keys.
 * </ul>
 *
 * Immediate-mode over {@link Ui}; reads only the client's latest snapshots, so drawing never waits on the network.
 */
public final class SkyBzUi {
    public enum Page {
        OVERVIEW("Overview"),
        POSITIONS("Positions"),
        MARKET("Market"),
        MY_ORDERS("My orders"),
        ACTIVITY("Activity"),
        EXECUTOR("Executor"),
        STRATEGY("Strategy"),
        SETTINGS("Settings");

        final String label;

        Page(String label) {
            this.label = label;
        }
    }

    public final ClientContext ctx;
    public final Ui ui = new Ui();
    public Page page = Page.OVERVIEW;
    /** The kill switch confirmation is showing. */
    public boolean confirmKill;
    /** Asking before AUTO mode ("auto") or going live ("live"). */
    public String confirmExec;
    /** Result of the last command, shown in the footer. */
    volatile String message;
    volatile long messageAt;
    private boolean settingsLoaded;
    private boolean strategyLoaded;
    /** The product picked on the Market page. */
    String picked;
    String marketSort = "Profit/h";

    public SkyBzUi(ClientContext ctx) {
        this.ctx = ctx;
    }

    public void open(String pageName) {
        if (pageName != null) {
            String n = pageName.toUpperCase(Locale.ROOT).replace(' ', '_');
            // Old names from commands and links.
            n = switch (n) {
                case "ORDERS" -> "POSITIONS";
                case "FLIPS" -> "MARKET";
                case "RISK" -> "STRATEGY";
                case "MYORDERS" -> "MY_ORDERS";
                default -> n;
            };
            for (Page p : Page.values()) {
                if (p.name().equals(n)) {
                    page = p;
                }
            }
        }
        confirmKill = false;
        confirmExec = null;
        settingsLoaded = false;
        strategyLoaded = false;
    }

    /** Escape closes the confirmation first; true when it was handled here. */
    public boolean handleEscape() {
        if (confirmKill || confirmExec != null) {
            confirmKill = false;
            confirmExec = null;
            return true;
        }
        return ui.closeDropdowns();
    }

    public void onClosed() {
        confirmKill = false;
    }

    private void say(String msg) {
        message = msg;
        messageAt = System.currentTimeMillis();
    }

    private void command(String action, String reason) {
        say("Sending " + action + "...");
        ctx.client.control(action, reason).thenAccept(this::say);
    }

    /** The window's scale for a screen {@code width} GUI pixels wide: the setting, or one that fits the screen. */
    public static float autoScale(float setting, int width, int height) {
        if (setting > 0) {
            return setting;
        }
        // Lay out at least 700×400 units; on big screens (GUI scale 1) grow so text stays readable.
        float fit = Math.min(width / 700f, height / 400f);
        if (fit < 1) {
            return Math.max(0.5f, fit);
        }
        return Math.min(2f, Math.max(1f, Math.min(width / 1000f, height / 560f)));
    }

    // --- frame ----------------------------------------------------------------------------------------------------

    public void render(Canvas c, double mx, double my, long now) {
        ui.begin(c, Theme.of(ctx.config.theme, false, false), mx, my, now);
        try {
            draw(c, now);
        } finally {
            ui.end();
        }
    }

    private void draw(Canvas c, long now) {
        Theme t = ui.t;
        c.fill(0, 0, c.width(), c.height(), t.backdrop);
        int w = Math.min(960, c.width() - 16);
        int h = Math.min(560, c.height() - 16);
        Rect win = new Rect((c.width() - w) / 2, (c.height() - h) / 2, w, h);
        ui.panel(win, t.surface, t.border);

        // Header: name, connection and mode.
        Rect head = win.row(0, 22);
        ui.text("SkyBz", head.x() + 8, head.y() + 7, t.accent);
        int x = head.x() + 8 + ui.width("SkyBz") + 8;
        ui.text("/ " + page.label, x, head.y() + 7, t.textDim);
        int right = head.right() - 8;
        Api.Orders o = ctx.client.orders;
        if (o != null) {
            Api.Control ctl = o.manager().control();
            String paper = ctl.dryRun() ? "PAPER" : "LIVE";
            right -= ui.badgeWidth(paper);
            ui.badge(right, head.y() + 6, paper, ctl.dryRun() ? t.warning : t.negative);
            right -= 4;
            String mode = ctl.label();
            right -= ui.badgeWidth(mode);
            ui.badge(right, head.y() + 6, mode, ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) ? t.warning
                    : t.textDim);
            right -= 4;
        }
        var exec = ctx.executor;
        if (exec != null && exec.mode() != BazaarExecutor.Mode.OFF) {
            String e = "EXEC " + exec.mode();
            right -= ui.badgeWidth(e);
            ui.badge(right, head.y() + 6, e, exec.mode() == BazaarExecutor.Mode.AUTO ? t.negative : t.warning);
            right -= 4;
        }
        String conn = connLabel();
        right -= ui.badgeWidth(conn);
        ui.badge(right, head.y() + 6, conn, ctx.client.status == BackendClient.Status.ONLINE ? t.positive : t.negative);
        ui.hline(win.x(), win.right(), head.bottom(), t.border);

        // Sidebar.
        Rect side = new Rect(win.x(), head.bottom() + 1, 96, win.h() - 23 - 16);
        int y = side.y() + 6;
        for (Page p : Page.values()) {
            Rect r = new Rect(side.x() + 4, y, side.w() - 8, 18);
            boolean sel = p == page;
            if (sel) {
                ui.panel(r, Theme.alpha(t.accent, 0.18f), t.accentDim);
            } else if (ui.hovered(r)) {
                ui.panel(r, t.surfaceHover, 0);
            }
            ui.text(p.label, r.x() + 6, r.y() + 5, sel ? t.text : t.textDim);
            String count = sideCount(p, o);
            if (count != null) {
                ui.textRight(count, r.right() - 5, r.y() + 5, t.accent);
            }
            if (ui.clicked(r) && !confirmKill) {
                page = p;
                settingsLoaded = false;
                strategyLoaded = false;
            }
            y += 20;
        }
        c.fill(side.right(), side.y(), side.right() + 1, side.bottom(), t.border);

        // Footer: last command result, else data age.
        Rect foot = new Rect(win.x(), win.bottom() - 16, win.w(), 16);
        ui.hline(win.x(), win.right(), foot.y(), t.border);
        String m = message;
        String left = m != null && now - messageAt < 8000 ? m : footerText(now);
        ui.text(ui.fit(left, foot.w() - 16), foot.x() + 8, foot.y() + 5, t.textDim);

        Rect body = new Rect(side.right() + 1, side.y(), win.right() - side.right() - 1, foot.y() - side.y()).inset(10, 8);
        if (confirmKill) {
            drawKillConfirm(body);
            return;
        }
        String problem = problem();
        if (problem != null && page != Page.SETTINGS && page != Page.EXECUTOR && page != Page.MY_ORDERS) {
            drawProblem(body, problem);
            return;
        }
        switch (page) {
            case OVERVIEW -> drawOverview(body, now);
            case POSITIONS -> drawPositions(body, now);
            case MARKET -> drawMarket(body);
            case MY_ORDERS -> drawMyOrders(body, now);
            case ACTIVITY -> drawActivity(body, now);
            case EXECUTOR -> drawExecutor(body, now);
            case STRATEGY -> drawStrategy(body);
            case SETTINGS -> drawSettings(body);
        }
    }

    private String sideCount(Page p, Api.Orders o) {
        return switch (p) {
            case POSITIONS -> o == null || o.manager().open().isEmpty() ? null : String.valueOf(o.manager().open().size());
            case MY_ORDERS -> ctx.watch.size() == 0 ? null : String.valueOf(ctx.watch.size());
            default -> null;
        };
    }

    private String connLabel() {
        return switch (ctx.client.status) {
            case ONLINE -> "CONNECTED";
            case CONNECTING -> "CONNECTING";
            case NO_TOKEN -> "NO TOKEN";
            case UNAUTHORIZED -> "TOKEN REFUSED";
            case OFFLINE -> "OFFLINE";
        };
    }

    private String footerText(long now) {
        Api.Health hl = ctx.client.health;
        if (ctx.client.status != BackendClient.Status.ONLINE || hl == null) {
            return ctx.config.backendUrl;
        }
        String market = hl.marketAgeMs() == null ? "no market data yet" : "market data " + Format.duration(hl.marketAgeMs()) + " old";
        return "backend " + hl.status() + " · " + market + " · " + ctx.client.book.size() + " products · updated " + Format.ago(ctx.client.lastOk, now);
    }

    /** What stops the pages from showing data, or null. */
    String problem() {
        return switch (ctx.client.status) {
            case NO_TOKEN -> "No admin token yet.";
            case UNAUTHORIZED -> "The backend refused the admin token.";
            case OFFLINE -> "Can't reach the backend at " + ctx.config.backendUrl + ".";
            case CONNECTING -> ctx.client.orders == null ? "Connecting to " + ctx.config.backendUrl + "..." : null;
            case ONLINE -> ctx.client.orders == null ? "Waiting for data..." : null;
        };
    }

    private void drawProblem(Rect r, String problem) {
        Theme t = ui.t;
        ui.text(problem, r.x(), r.y() + 4, t.text);
        int y = r.y() + 20;
        for (String line : List.of("Start the SkyBz backend, then set its address and the ADMIN_TOKEN from its .env",
                "in Settings, or with /skybz url <url> and /skybz token <token>.")) {
            ui.text(ui.fit(line, r.w()), r.x(), y, t.textDim);
            y += 11;
        }
        if (ctx.client.lastError != null && ctx.client.status != BackendClient.Status.NO_TOKEN) {
            ui.text(ui.fit("Last error: " + ctx.client.lastError, r.w()), r.x(), y + 4, t.textFaint);
        }
        if (ui.button("goSettings", new Rect(r.x(), y + 20, 90, 16), "Open Settings", Ui.Style.PRIMARY)) {
            page = Page.SETTINGS;
        }
    }

    // --- overview -------------------------------------------------------------------------------------------------

    private void drawOverview(Rect r, long now) {
        Theme t = ui.t;
        Api.Orders o = ctx.client.orders;
        Api.Manager m = o.manager();
        Api.Control ctl = m.control();
        Api.Paper p = o.paper();

        // Control banner.
        Rect banner = r.row(0, 26);
        ui.panel(banner, ctl.killed() ? Theme.alpha(t.negative, 0.15f) : t.surfaceRaised, ctl.killed() ? t.negative : t.border);
        String state = ctl.killed() ? "KILL SWITCH ON" : switch (ctl.mode()) {
            case "running" -> "Running";
            case "paused" -> "Paused: selling only";
            default -> "Stopped";
        };
        ui.dot(banner.x() + 7, banner.y() + 10, ctl.killed() ? t.negative : ctl.running() ? t.positive : t.warning);
        ui.text(ui.fit(state + (ctl.dryRun() ? " · paper" : " · LIVE") + (ctl.killed() && ctl.killReason() != null ? ": " + ctl.killReason() : ""),
                banner.w() - 240), banner.x() + 16, banner.y() + 9, t.text);
        int bx = banner.right() - 4;
        bx -= 58;
        if (ui.button("kill", new Rect(bx, banner.y() + 4, 58, 18), "Kill", Ui.Style.DANGER) && !ctl.killed()) {
            confirmKill = true;
        }
        if (ctl.killed()) {
            bx -= 88;
            if (ui.button("reset", new Rect(bx, banner.y() + 4, 84, 18), "Reset kill", Ui.Style.PRIMARY)) {
                command("resetKill", null);
            }
        } else {
            for (String[] b : new String[][] {{"stop", "Stop"}, {"pause", "Pause"}, {"start", "Start"}}) {
                bx -= 50;
                boolean current = b[0].equals(ctl.mode()) || b[0].equals("start") && ctl.running();
                Ui.Style style = b[0].equals("start") && !current ? Ui.Style.PRIMARY : Ui.Style.SECONDARY;
                if (ui.button(b[0], new Rect(bx, banner.y() + 4, 46, 18), b[1], style) && !current) {
                    command(b[0], null);
                }
            }
        }

        // Tiles.
        Rect[] tiles = r.row(32, 36).columns(6, 6);
        double gain = p.equity() - p.startedWith();
        Api.Window day = window("day");
        Api.Window hour = window("hour");
        tile(tiles[0], "Equity", Format.coins(p.equity()), Format.signed(gain) + " since start", t.signed(gain));
        tile(tiles[1], "Purse", Format.coins(p.purse()), Format.coins(p.locked()) + " in buy orders", t.textDim);
        tile(tiles[2], "In play", Format.coins(m.committed()), "of " + Format.coins(m.risk().budgetCap()), t.textDim);
        tile(tiles[3], "Today", day == null ? "-" : Format.signed(day.profit()), day == null ? "" : day.flips() + " sold", day == null ? t.textDim
                : t.signed(day.profit()));
        tile(tiles[4], "Last hour", hour == null ? "-" : Format.signed(hour.profit()), hour == null ? "" : hour.flips() + " sold", hour == null
                ? t.textDim : t.signed(hour.profit()));
        var x = ctx.executor;
        tile(tiles[5], "Executor", x == null ? "-" : x.mode().name(), x == null ? "" : ui.fit(x.activity(), tiles[5].w() - 10), x == null
                || x.mode() == BazaarExecutor.Mode.OFF ? t.textDim : t.warning);

        int y = r.y() + 76;
        ui.text("Positions (" + m.open().size() + ", " + m.slotsUsed() + "/" + m.slots() + " slots)", r.x(), y, t.textDim);
        ui.textRight("Placed today " + Format.coins(m.placedToday()) + " of " + Format.coins(m.risk().dailyBuyCap()), r.right(), y, t.textFaint);
        y += 12;
        drawPositionRows(new Rect(r.x(), y, r.w(), r.bottom() - y), m.open(), "ovOpen", false, now);
    }

    private void tile(Rect r, String k, String v, String sub, int subColor) {
        Theme t = ui.t;
        ui.card(r);
        ui.text(k.toUpperCase(Locale.ROOT), r.x() + 5, r.y() + 4, t.textFaint);
        ui.text(ui.fit(v, r.w() - 10), r.x() + 5, r.y() + 14, t.text);
        ui.text(ui.fit(sub, r.w() - 10), r.x() + 5, r.y() + 25, subColor);
    }

    private Api.Window window(String key) {
        Api.Profit pr = ctx.client.profit;
        return pr == null || pr.windows() == null ? null : pr.windows().get(key);
    }

    private void drawKillConfirm(Rect r) {
        Theme t = ui.t;
        Rect box = new Rect(r.x() + (r.w() - 280) / 2, r.y() + 30, 280, 84);
        ui.panel(box, Theme.alpha(t.negative, 0.12f), t.negative);
        ui.text("Kill switch", box.x() + 8, box.y() + 8, t.negative);
        int y = box.y() + 22;
        for (String line : ui.wrap("Cancels every open order, claims what filled, and blocks all trading until reset.", box.w() - 16)) {
            ui.text(line, box.x() + 8, y, t.text);
            y += 10;
        }
        if (ui.button("killNo", new Rect(box.right() - 168, box.bottom() - 24, 64, 18), "Cancel", Ui.Style.SECONDARY)) {
            confirmKill = false;
        }
        if (ui.button("killYes", new Rect(box.right() - 98, box.bottom() - 24, 90, 18), "Kill everything", Ui.Style.DANGER)) {
            confirmKill = false;
            command("kill", "kill switch from Minecraft");
        }
    }

    // --- positions ------------------------------------------------------------------------------------------------

    private void drawPositions(Rect r, long now) {
        Api.Manager m = ctx.client.orders.manager();
        ui.text(m.open().size() + " open · " + m.slotsUsed() + "/" + m.slots() + " slots · " + Format.coins(m.committed()) + " in play · Green: top of the book,"
                + " yellow: matched, red: outbid", r.x(), r.y(), ui.t.textDim);
        drawPositionRows(new Rect(r.x(), r.y() + 14, r.w(), r.h() - 14), m.open(), "positions", true, now);
    }

    private String name(String productId) {
        Book.Product p = ctx.client.book.get(productId);
        return p != null ? p.displayName() : Format.product(productId);
    }

    private Standing standing(String productId, Api.Order o, boolean buy) {
        if (o == null) {
            return null;
        }
        return Standing.of(buy ? BazaarMenu.Side.BUY : BazaarMenu.Side.SELL, o.price(), o.filled() >= o.amount(), ctx.client.book.get(productId));
    }

    /** One row per open position: product, state, buy and sell orders with where each stands; Stop buying when {@code actions}. */
    private void drawPositionRows(Rect r, List<Api.OpenFlip> list, String id, boolean actions, long now) {
        Theme t = ui.t;
        if (list.isEmpty()) {
            Api.Control ctl = ctx.client.orders.manager().control();
            ui.text(ctl.running() ? "None yet: waiting for a flip that passes your Strategy rules." : "None. Press Start to begin trading.", r.x(),
                    r.y() + 4, t.textFaint);
            return;
        }
        int rowH = 26;
        int off = ui.beginScroll(id, r, list.size() * rowH);
        int y = r.y() - off;
        int nameW = Math.max(100, r.w() * 24 / 100);
        int actW = actions ? 76 : 8;
        int col = (r.w() - nameW - actW - 70) / 2;
        for (Api.OpenFlip f : list) {
            Rect row = new Rect(r.x(), y, r.w() - 8, rowH - 2);
            if (row.bottom() >= r.y() && row.y() <= r.bottom()) {
                if (ui.hovered(row)) {
                    ui.panel(row, t.surfaceHover, 0);
                }
                ui.text(ui.fit(name(f.productId()), nameW - 6), row.x() + 3, row.y() + 3, t.text);
                String st = f.stopLoss() ? "stop-loss" : f.stopBuying() ? "buying stopped" : f.state();
                ui.text(st + " · " + Format.duration(now - f.openedAt()), row.x() + 3, row.y() + 13, f.stopLoss() ? t.negative : t.textFaint);
                int cx = row.x() + nameW;
                Api.Order b = f.buy();
                Standing bs = b != null && b.live() ? standing(f.productId(), b, true) : null;
                ui.text(ui.fit("Buy " + Format.price(b.price()) + "  " + b.filled() + "/" + b.amount(), col - 50), cx, row.y() + 3, t.textDim);
                if (bs != null) {
                    ui.textRight(BazaarOverlay.label(bs.state()), cx + col - 8, row.y() + 3, BazaarOverlay.color(bs.state(), t));
                }
                ui.meter(new Rect(cx, row.y() + 15, col - 10, 3), b.amount() == 0 ? 0 : b.filled() / (double) b.amount(), t.accent);
                cx += col;
                Api.Order s = f.liveSell();
                Standing ss = s != null ? standing(f.productId(), s, false) : null;
                String sellText = s != null ? "Sell " + Format.price(s.price()) + "  " + f.sold() + "/" + f.boughtItems()
                        : f.boughtItems() > 0 ? "Sold " + f.sold() + "/" + f.boughtItems() : "Sell -";
                ui.text(ui.fit(sellText, col - 50), cx, row.y() + 3, t.textDim);
                if (ss != null) {
                    ui.textRight(BazaarOverlay.label(ss.state()), cx + col - 8, row.y() + 3, BazaarOverlay.color(ss.state(), t));
                }
                ui.meter(new Rect(cx, row.y() + 15, col - 10, 3), f.boughtItems() == 0 ? 0 : f.sold() / (double) f.boughtItems(), t.positive);
                cx += col;
                ui.textRight(Format.signed(f.expectedProfit()), cx + 66, row.y() + 3, t.signed(f.expectedProfit()));
                ui.textRight("expected", cx + 66, row.y() + 13, t.textFaint);
                if (actions && "buying".equals(f.state()) && !f.stopBuying()) {
                    if (ui.button("stop:" + f.id(), new Rect(row.right() - 70, row.y() + 4, 68, 16), "Stop buying", Ui.Style.SECONDARY)) {
                        say("Stopping " + name(f.productId()) + "...");
                        ctx.client.cancelFlip(f.id(), name(f.productId())).thenAccept(this::say);
                    }
                }
                if (ui.hovered(row) && !(actions && ui.hovered(new Rect(row.right() - 70, row.y(), 70, rowH)))) {
                    List<String> tip = new ArrayList<>();
                    tip.add(name(f.productId()) + (f.paper() ? " (paper)" : ""));
                    tip.add("Open for " + Format.duration(now - f.openedAt()));
                    tip.add("Expected profit " + Format.signed(f.expectedProfit()));
                    tip.add(f.boughtItems() > 0 ? "Bought " + f.boughtItems() + " at " + Format.price(f.avgCost()) : "Nothing bought yet");
                    tip.add(f.soldItems() > 0 ? "Realized so far " + Format.signed(f.realized()) : "Nothing sold yet");
                    if (bs != null && bs.state() == Standing.State.OUTBID) {
                        tip.add("Buy order behind the best by " + Format.price(bs.gap()));
                    }
                    if (ss != null && ss.state() == Standing.State.OUTBID) {
                        tip.add("Sell offer behind the best by " + Format.price(ss.gap()));
                    }
                    ui.tooltip(tip);
                }
            }
            y += rowH;
        }
        ui.endScroll(id, r, list.size() * rowH);
    }

    // --- market ---------------------------------------------------------------------------------------------------

    static final List<String> SORTS = List.of("Profit/h", "Margin", "Flow", "Risk", "Score");

    private void drawMarket(Rect r) {
        Theme t = ui.t;
        Api.Flips fl = ctx.client.flips;
        if (fl == null || fl.flips() == null) {
            ui.text("Loading opportunities...", r.x(), r.y() + 4, t.textFaint);
            return;
        }
        // Toolbar: search and sort.
        ui.text("Search", r.x(), r.y() + 4, t.textDim);
        String q = ui.textField("mSearch", new Rect(r.x() + 40, r.y(), 140, 16), "product name").trim().toLowerCase(Locale.ROOT);
        int sx = r.x() + 190;
        ui.text("Sort", sx, r.y() + 4, t.textDim);
        sx += 26;
        for (String s : SORTS) {
            int cw = ui.chipWidth(s, s.equals(marketSort));
            if (ui.chip("sort" + s, new Rect(sx, r.y(), cw, 16), s, s.equals(marketSort))) {
                marketSort = s;
            }
            sx += cw + 3;
        }
        List<Api.Candidate> list = new ArrayList<>();
        for (Api.Candidate c : fl.flips()) {
            if (q.isEmpty() || name(c.productId()).toLowerCase(Locale.ROOT).contains(q) || c.productId().toLowerCase(Locale.ROOT).contains(q)) {
                list.add(c);
            }
        }
        Comparator<Api.Candidate> cmp = switch (marketSort) {
            case "Margin" -> Comparator.comparingDouble(Api.Candidate::margin).reversed();
            case "Flow" -> Comparator.comparingDouble((Api.Candidate c) -> Math.min(c.instaSellsPerHour(), c.instaBuysPerHour())).reversed();
            case "Risk" -> Comparator.comparingDouble(Api.Candidate::risk);
            case "Score" -> Comparator.comparingDouble(Api.Candidate::score).reversed();
            default -> Comparator.comparingDouble(Api.Candidate::profitPerHour).reversed();
        };
        list.sort(cmp);

        int detailW = Math.min(250, r.w() * 38 / 100);
        Rect table = new Rect(r.x(), r.y() + 22, r.w() - detailW - 8, r.h() - 22);
        Rect detail = new Rect(table.right() + 8, r.y() + 22, detailW, r.h() - 22);
        java.util.Set<String> trading = new java.util.HashSet<>();
        ctx.client.orders.manager().open().forEach(f -> trading.add(f.productId()));
        int[] colW = {0, 54, 54, 44, 56, 46, 30};
        String[] head = {"Product", "Buy at", "Sell at", "Margin", "Profit/h", "Flow/h", "Risk"};
        int fixed = 0;
        for (int i = 1; i < colW.length; i++) {
            fixed += colW[i];
        }
        colW[0] = table.w() - 8 - fixed;
        int x = table.x();
        for (int i = 0; i < head.length; i++) {
            if (i == 0) {
                ui.text(head[i], x + 2, table.y(), t.textFaint);
            } else {
                ui.textRight(head[i], x + colW[i] - 2, table.y(), t.textFaint);
            }
            x += colW[i];
        }
        Rect area = new Rect(table.x(), table.y() + 12, table.w(), table.h() - 12);
        int rowH = 13;
        int off = ui.beginScroll("market", area, list.size() * rowH);
        int y = area.y() - off;
        for (Api.Candidate f : list) {
            Rect row = new Rect(area.x(), y, area.w() - 8, rowH);
            if (row.bottom() >= area.y() && row.y() <= area.bottom()) {
                boolean sel = f.productId().equals(picked);
                if (sel) {
                    ui.panel(row, Theme.alpha(t.accent, 0.18f), 0);
                } else if (ui.hovered(row)) {
                    ui.panel(row, t.surfaceHover, 0);
                }
                if (ui.clicked(row)) {
                    picked = f.productId();
                    ctx.client.requestProduct(f.productId());
                }
                x = row.x();
                String nm = name(f.productId()) + (trading.contains(f.productId()) ? " *" : "");
                ui.text(ui.fit(nm, colW[0] - 4), x + 2, y + 3, trading.contains(f.productId()) ? t.accent : t.text);
                x += colW[0];
                String[] cells = {Format.price(f.buyAt()), Format.price(f.sellAt()), Format.pct(f.margin()), Format.coins(f.profitPerHour()),
                        Format.coins(Math.min(f.instaSellsPerHour(), f.instaBuysPerHour())), Math.round(f.risk() * 100) + "%"};
                for (int i = 0; i < cells.length; i++) {
                    int color = i == 5 ? t.risk(f.risk()) : i == 3 ? t.positive : t.textDim;
                    ui.textRight(cells[i], x + colW[i + 1] - 2, y + 3, color);
                    x += colW[i + 1];
                }
            }
            y += rowH;
        }
        ui.endScroll("market", area, list.size() * rowH);
        drawMarketDetail(detail, fl);
    }

    private void drawMarketDetail(Rect r, Api.Flips fl) {
        Theme t = ui.t;
        ui.card(r);
        Api.Candidate c = null;
        if (picked != null) {
            for (Api.Candidate x : fl.flips()) {
                if (x.productId().equals(picked)) {
                    c = x;
                }
            }
        }
        int x = r.x() + 6;
        int right = r.right() - 6;
        int y = r.y() + 6;
        if (c == null) {
            for (String line : ui.wrap("Pick a product to see how SkyBz scored it: prices, fill times, competition and warnings.", r.w() - 12)) {
                ui.text(line, x, y, t.textFaint);
                y += 10;
            }
            return;
        }
        ui.text(ui.fit(name(c.productId()), r.w() - 12), x, y, t.accent);
        y += 14;
        String[][] rows = {
            {"Best buy / sell", Format.price(c.bestBid()) + " / " + Format.price(c.bestAsk())},
            {"SkyBz buys at", Format.price(c.buyAt())},
            {"SkyBz sells at", Format.price(c.sellAt())},
            {"Per item after tax", Format.signed(c.netPerItem()) + " (" + Format.pct(c.margin()) + ")"},
            {"Order size", c.quantity() + " (" + Format.coins(c.capital()) + ")"},
            {"Profit per cycle", Format.signed(c.profitPerCycle())},
            {"Profit per hour", Format.coins(c.profitPerHour())},
            {"Fill time buy", hours(c.buyHours())},
            {"Fill time sell", hours(c.sellHours())},
            {"Sold / bought per h", Format.coins(c.instaSellsPerHour()) + " / " + Format.coins(c.instaBuysPerHour())},
            {"Competing orders", c.bidCompetitors() + " buy, " + c.askCompetitors() + " sell"},
            {"Confidence", Math.round(c.confidence() * 100) + "%"},
            {"Risk", Math.round(c.risk() * 100) + "%"},
        };
        for (String[] row : rows) {
            ui.text(row[0], x, y, t.textDim);
            ui.textRight(row[1], right, y, t.text);
            y += 10;
        }
        y += 4;
        if (c.rejected() != null) {
            for (String s : c.rejected()) {
                for (String line : ui.wrap("× " + s, r.w() - 12)) {
                    ui.text(line, x, y, t.warning);
                    y += 10;
                }
            }
        }
        if (c.flags() != null) {
            for (Api.Flag f : c.flags()) {
                for (String line : ui.wrap("! " + f.reason(), r.w() - 12)) {
                    ui.text(line, x, y, t.risk(f.risk()));
                    y += 10;
                }
            }
        }
        Api.ProductDetail d = ctx.client.product;
        if (d != null && c.productId().equals(d.productId()) && d.history() != null) {
            y += 4;
            if (d.history().medianMid7d() != null) {
                ui.text("7-day median", x, y, t.textDim);
                ui.textRight(Format.price(d.history().medianMid7d()), right, y, t.text);
                y += 10;
            }
            if (d.history().medianSpread24h() != null) {
                ui.text("Usual spread (24h)", x, y, t.textDim);
                ui.textRight(Format.pct(d.history().medianSpread24h()), right, y, t.text);
            }
        }
    }

    private static String hours(double h) {
        if (!Double.isFinite(h)) {
            return "never";
        }
        return h < 1 ? Math.max(1, Math.round(h * 60)) + " min" : String.format(Locale.ROOT, "%.1f h", h);
    }

    // --- my orders ------------------------------------------------------------------------------------------------

    private void drawMyOrders(Rect r, long now) {
        Theme t = ui.t;
        List<OrderWatch.Watched> list = ctx.watch.all();
        ui.text("Your own Bazaar orders, read when you open Manage Orders and kept up to date from chat. Checked against the market every"
                + " update.", r.x(), r.y(), t.textDim);
        if (list.isEmpty()) {
            ui.text("None yet: open Manage Orders in game (" + "/managebazaarorders" + ") once.", r.x(), r.y() + 18, t.textFaint);
            return;
        }
        int[] colW = {0, 44, 70, 70, 70, 80};
        String[] head = {"Product", "Side", "Price", "Filled", "Best now", "Standing"};
        int fixed = 0;
        for (int i = 1; i < colW.length; i++) {
            fixed += colW[i];
        }
        colW[0] = r.w() - 8 - fixed;
        int y = r.y() + 16;
        int x = r.x();
        for (int i = 0; i < head.length; i++) {
            if (i == 0) {
                ui.text(head[i], x + 2, y, t.textFaint);
            } else {
                ui.textRight(head[i], x + colW[i] - 2, y, t.textFaint);
            }
            x += colW[i];
        }
        Rect area = new Rect(r.x(), y + 12, r.w(), r.bottom() - y - 12);
        int rowH = 13;
        int off = ui.beginScroll("myorders", area, list.size() * rowH);
        int ry = area.y() - off;
        for (OrderWatch.Watched w : list) {
            Standing st = w.standing();
            Standing.State s = st == null ? Standing.State.UNKNOWN : st.state();
            x = area.x();
            ui.text(ui.fit(w.name(), colW[0] - 4), x + 2, ry + 3, t.text);
            x += colW[0];
            String[] cells = {w.side() == BazaarMenu.Side.BUY ? "Buy" : "Sell", Format.price(w.price()), w.filled() + "/" + w.amount(),
                    st == null || Double.isNaN(st.best()) ? "-" : Format.price(st.best()),
                    s == Standing.State.OUTBID ? "OUTBID -" + Format.price(st.gap()) : BazaarOverlay.label(s)};
            for (int i = 0; i < cells.length; i++) {
                ui.textRight(cells[i], x + colW[i + 1] - 2, ry + 3, i == 4 ? BazaarOverlay.color(s, t) : t.textDim);
                x += colW[i + 1];
            }
            ry += rowH;
        }
        ui.endScroll("myorders", area, list.size() * rowH);
    }

    // --- activity -------------------------------------------------------------------------------------------------

    private void drawActivity(Rect r, long now) {
        Theme t = ui.t;
        List<Api.Notice> list = ctx.client.notices;
        if (list.isEmpty()) {
            ui.text("Nothing yet. Openings, fills, sales and control changes appear here.", r.x(), r.y() + 4, t.textFaint);
            return;
        }
        int rowH = 12;
        int off = ui.beginScroll("activity", r, list.size() * rowH);
        int y = r.y() - off;
        for (int i = list.size() - 1; i >= 0; i--) {
            Api.Notice n = list.get(i);
            if (y + rowH >= r.y() && y <= r.bottom()) {
                int color = switch (n.kind() == null ? "" : n.kind()) {
                    case "sold" -> n.coins() != null && n.coins() < 0 ? t.negative : t.positive;
                    case "stopLoss", "error" -> t.negative;
                    case "rejected" -> t.warning;
                    case "control" -> t.info;
                    default -> t.textDim;
                };
                ui.text(Format.ago(n.at(), now), r.x(), y, t.textFaint);
                ui.textFit(n.message() == null ? n.kind() : n.message(), r.x() + 56, y, r.w() - 64, color);
            }
            y += rowH;
        }
        ui.endScroll("activity", r, list.size() * rowH);
    }

    // --- executor -------------------------------------------------------------------------------------------------

    static final List<Double> MAX_ORDER = List.of(1e6, 2e6, 5e6, 10e6, 25e6, 50e6, 100e6);
    static final List<Double> RESERVE = List.of(0.0, 1e6, 5e6, 10e6, 25e6, 50e6);
    static final List<String> PER_HOUR = List.of("60", "120", "200", "400", "800");
    /** Pace presets: click delay +/- variance, then the pause between commands +/- variance (all ms). */
    static final List<String> PACE = List.of("Quick (400 +/-150 ms)", "Human (650 +/-250 ms)", "Careful (1000 +/-400 ms)", "Slow (1500 +/-600 ms)");
    static final int[][] PACE_MS = {{400, 150, 2_000, 1_200}, {650, 250, 4_000, 2_500}, {1_000, 400, 8_000, 5_000}, {1_500, 600, 15_000, 8_000}};
    static final List<String> STEP = List.of("4 s", "6 s", "10 s", "15 s");
    static final List<String> ASSIST_WAIT = List.of("30 s", "60 s", "90 s", "180 s", "300 s");
    static final List<String> FAILS = List.of("Never", "1", "3", "5", "10");

    private void drawExecutor(Rect r, long now) {
        Theme t = ui.t;
        var x = ctx.executor;
        if (x == null) {
            ui.text("The executor is not available here.", r.x(), r.y() + 4, t.textDim);
            return;
        }
        var cfg = ctx.config;
        var st = ctx.link == null ? null : ctx.link.status;
        int labelW = 110;
        int half = (r.w() - 12) / 2;
        Rect leftCol = new Rect(r.x(), r.y(), half, r.h());
        Rect rightCol = new Rect(r.x() + half + 12, r.y(), half, r.h());

        // Left: mode and what it sees.
        int y = leftCol.y();
        ui.text("Mode", leftCol.x(), y + 5, t.textDim);
        int bx = leftCol.x() + 44;
        for (var m : BazaarExecutor.Mode.values()) {
            String label = m.name().charAt(0) + m.name().substring(1).toLowerCase(Locale.ROOT);
            Ui.Style style = x.mode() == m ? (m == BazaarExecutor.Mode.AUTO ? Ui.Style.DANGER : Ui.Style.PRIMARY) : Ui.Style.SECONDARY;
            if (ui.button("mode" + m, new Rect(bx, y, 56, 18), label, style) && x.mode() != m) {
                if (m == BazaarExecutor.Mode.AUTO) {
                    confirmExec = "auto";
                } else {
                    x.setMode(m);
                    confirmExec = null;
                    say("Executor " + m);
                }
            }
            bx += 60;
        }
        y += 22;
        for (String line : ui.wrap("Off does nothing. Assist opens the menus and fills in each order; you click every final confirm. Auto clicks"
                + " it too. The stop key (F10) switches it off anywhere, even in menus.", leftCol.w())) {
            ui.text(line, leftCol.x(), y, t.textFaint);
            y += 10;
        }
        y += 6;
        y = row(leftCol, y, "Doing", x.activity(), t.text);
        y = row(leftCol, y, "In SkyBlock", x.skyblock ? "yes" : "no", x.skyblock ? t.positive : t.negative);
        y = row(leftCol, y, "Cookie Buff", x.cookie == null ? "can't read the tab list" : x.cookie ? "active" : "not active",
                Boolean.TRUE.equals(x.cookie) ? t.positive : Boolean.FALSE.equals(x.cookie) ? t.negative : t.textDim);
        y = row(leftCol, y, "Purse", x.purse == null ? "not shown in the sidebar" : Format.coins(x.purse), t.text);
        y = row(leftCol, y, "Failures in a row", String.valueOf(x.failuresInRow()), x.failuresInRow() > 0 ? t.warning : t.textDim);
        String linkError = ctx.link == null ? null : ctx.link.lastError;
        String backend = st == null ? "not reachable" + (linkError == null ? "" : ": " + linkError)
                : Boolean.TRUE.equals(st.live()) ? "LIVE (" + (st.queued() == null ? 0 : st.queued()) + " queued)" : "paper: sends nothing";
        y = row(leftCol, y, "Backend", backend, st != null && Boolean.TRUE.equals(st.live()) ? t.negative : t.textDim);
        if (st != null && st.fault() != null) {
            ui.text("Fault", leftCol.x(), y + 3, t.negative);
            ui.textFit(st.fault(), leftCol.x() + labelW, y + 3, leftCol.w() - labelW - 74, t.negative);
            if (ui.button("resume", new Rect(leftCol.right() - 70, y, 70, 16), "Resume", Ui.Style.SECONDARY)) {
                say("Clearing the fault...");
                ctx.client.control("resumeExecutor", null, null).thenAccept(this::say);
            }
            y += 20;
        }
        y += 6;
        ui.hline(leftCol.x(), leftCol.right(), y, t.border);
        y += 8;
        Api.Orders o = ctx.client.orders;
        boolean live = o != null && !o.manager().control().dryRun();
        ui.text("Trading", leftCol.x(), y + 5, t.textDim);
        if (ui.button("live", new Rect(leftCol.x() + labelW, y, 100, 18), live ? "Back to paper" : "Go live...", live ? Ui.Style.SECONDARY
                : Ui.Style.DANGER)) {
            if (live) {
                say("Switching to paper...");
                ctx.client.control("dryRun", null, true).thenAccept(this::say);
            } else {
                confirmExec = "live";
            }
        }
        y += 22;
        for (String line : ui.wrap(live ? "Real coins. Stop the order manager and let open flips finish before switching back."
                : "Going live needs: SkyBz stopped, no open flips, the executor in Assist or Auto, and you in SkyBlock.", leftCol.w())) {
            ui.text(line, leftCol.x(), y, t.textFaint);
            y += 10;
        }

        // Right: the player's limits and pacing.
        y = rightCol.y();
        for (String line : ui.wrap("Your limits: checked in game before every click; the backend can't raise them.", rightCol.w())) {
            ui.text(line, rightCol.x(), y, t.textDim);
            y += 10;
        }
        y += 6;
        String max = ui.cycle("maxOrder", new Rect(rightCol.x() + labelW, y, 110, 15), Format.coins(cfg.execMaxOrderCoins), coinChoices(MAX_ORDER,
                cfg.execMaxOrderCoins));
        ui.text("Most per order", rightCol.x(), y + 4, t.textDim);
        y += 19;
        String reserve = ui.cycle("reserve", new Rect(rightCol.x() + labelW, y, 110, 15), Format.coins(cfg.execPurseReserve), coinChoices(RESERVE,
                cfg.execPurseReserve));
        ui.text("Purse reserve", rightCol.x(), y + 4, t.textDim);
        y += 19;
        if (!max.equals(Format.coins(cfg.execMaxOrderCoins)) || !reserve.equals(Format.coins(cfg.execPurseReserve))) {
            Double maxV = Format.parseCoins(max);
            Double resV = Format.parseCoins(reserve);
            if (maxV != null && !max.equals(Format.coins(cfg.execMaxOrderCoins))) {
                cfg.execMaxOrderCoins = maxV;
            }
            if (resV != null && !reserve.equals(Format.coins(cfg.execPurseReserve))) {
                cfg.execPurseReserve = resV;
            }
            ctx.save();
        }
        String perHour = ui.cycle("perHour", new Rect(rightCol.x() + labelW, y, 110, 15), String.valueOf(cfg.execMaxCommandsPerHour),
                withCurrent(PER_HOUR, String.valueOf(cfg.execMaxCommandsPerHour)));
        ui.text("Commands per hour", rightCol.x(), y + 4, t.textDim);
        y += 19;
        int paceIdx = paceIndex(cfg);
        String pace = ui.cycle("pace", new Rect(rightCol.x() + labelW, y, 150, 15), paceIdx < 0 ? cfg.execClickDelayMs + " +/-" + cfg.execClickDelayVarianceMs
                + " ms" : PACE.get(paceIdx), PACE);
        ui.text("Click pace", rightCol.x(), y + 4, t.textDim);
        y += 19;
        String step = ui.cycle("step", new Rect(rightCol.x() + labelW, y, 110, 15), cfg.execStepTimeoutSeconds + " s", withCurrent(STEP,
                cfg.execStepTimeoutSeconds + " s"));
        ui.text("Menu step timeout", rightCol.x(), y + 4, t.textDim);
        y += 19;
        String assist = ui.cycle("assistWait", new Rect(rightCol.x() + labelW, y, 110, 15), cfg.execAssistTimeoutSeconds + " s", withCurrent(
                ASSIST_WAIT, cfg.execAssistTimeoutSeconds + " s"));
        ui.text("Assist waits for you", rightCol.x(), y + 4, t.textDim);
        y += 19;
        String fails = ui.cycle("fails", new Rect(rightCol.x() + labelW, y, 110, 15), cfg.execStopAfterFailures == 0 ? "Never"
                : String.valueOf(cfg.execStopAfterFailures), withCurrent(FAILS, String.valueOf(cfg.execStopAfterFailures)));
        ui.text("Off after failures", rightCol.x(), y + 4, t.textDim);
        y += 19;
        boolean ping = ui.toggle("assistSound", new Rect(rightCol.x() + labelW, y, 60, 15), cfg.execAssistSound);
        ui.text("Ping in Assist", rightCol.x(), y + 4, t.textDim);
        y += 19;
        boolean rec = ui.toggle("record", new Rect(rightCol.x() + labelW, y, 60, 15), x.journal().recording());
        ui.text("Record menus", rightCol.x(), y + 4, t.textDim);
        ui.textFit("config/skybz/menus.log", rightCol.x() + labelW + 50, y + 4, rightCol.w() - labelW - 50, t.textFaint);
        if (rec != x.journal().recording()) {
            x.journal().setRecording(rec);
        }
        int newPerHour = parseInt(perHour, cfg.execMaxCommandsPerHour);
        int newPace = PACE.indexOf(pace);
        int newStep = parseInt(step.replace(" s", ""), cfg.execStepTimeoutSeconds);
        int newAssist = parseInt(assist.replace(" s", ""), cfg.execAssistTimeoutSeconds);
        int newFails = "Never".equals(fails) ? 0 : parseInt(fails, cfg.execStopAfterFailures);
        boolean changed = newPerHour != cfg.execMaxCommandsPerHour || (newPace >= 0 && newPace != paceIdx) || newStep != cfg.execStepTimeoutSeconds
                || newAssist != cfg.execAssistTimeoutSeconds || newFails != cfg.execStopAfterFailures || ping != cfg.execAssistSound;
        if (changed) {
            cfg.execMaxCommandsPerHour = newPerHour;
            if (newPace >= 0 && newPace != paceIdx) {
                cfg.execClickDelayMs = PACE_MS[newPace][0];
                cfg.execClickDelayVarianceMs = PACE_MS[newPace][1];
                cfg.execCommandDelayMs = PACE_MS[newPace][2];
                cfg.execCommandDelayVarianceMs = PACE_MS[newPace][3];
                cfg.normalized();
            }
            cfg.execStepTimeoutSeconds = newStep;
            cfg.execAssistTimeoutSeconds = newAssist;
            cfg.execStopAfterFailures = newFails;
            cfg.execAssistSound = ping;
            ctx.save();
        }

        if (confirmExec != null) {
            Rect box = new Rect(r.x(), r.bottom() - 50, r.w(), 48);
            ui.panel(box, t.surfaceRaised, t.negative);
            String what = confirmExec.equals("auto")
                    ? "AUTO clicks the final confirm itself, with real coins. Hypixel counts this as macroing: ban or wipe risk."
                    : "LIVE trading spends real coins, with the live Strategy limits (start small).";
            ui.textFit(what, box.x() + 8, box.y() + 8, box.w() - 16, t.text);
            if (ui.button("confirmExec", new Rect(box.x() + 8, box.y() + 24, 130, 18), confirmExec.equals("auto") ? "Turn on AUTO" : "Switch to LIVE",
                    Ui.Style.DANGER)) {
                if (confirmExec.equals("auto")) {
                    x.setMode(BazaarExecutor.Mode.AUTO);
                    say("Executor AUTO. F10 stops it.");
                } else {
                    say("Switching to live...");
                    ctx.client.control("dryRun", "switched from Minecraft", false).thenAccept(this::say);
                }
                confirmExec = null;
            }
            if (ui.button("cancelExec", new Rect(box.x() + 144, box.y() + 24, 70, 18), "Cancel", Ui.Style.SECONDARY)) {
                confirmExec = null;
            }
        }
    }

    private static int paceIndex(dev.skybz.client.config.ClientConfig c) {
        for (int i = 0; i < PACE_MS.length; i++) {
            if (PACE_MS[i][0] == c.execClickDelayMs && PACE_MS[i][1] == c.execClickDelayVarianceMs && PACE_MS[i][2] == c.execCommandDelayMs
                    && PACE_MS[i][3] == c.execCommandDelayVarianceMs) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> withCurrent(List<String> base, String current) {
        if (base.contains(current) || "0".equals(current)) {
            return base;
        }
        List<String> out = new ArrayList<>(base);
        out.add(current);
        return out;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int row(Rect r, int y, String label, String value, int color) {
        ui.text(label, r.x(), y + 3, ui.t.textDim);
        ui.textFit(value, r.x() + 110, y + 3, r.w() - 114, color);
        return y + 13;
    }

    private static List<String> coinChoices(List<Double> base, double current) {
        java.util.TreeSet<Double> v = new java.util.TreeSet<>(base);
        v.add(current);
        return v.stream().map(Format::coins).toList();
    }

    // --- strategy -------------------------------------------------------------------------------------------------

    enum Kind {
        COINS,
        PCT,
        INT,
        NUM,
        BOOL,
        LIST
    }

    record Field(String key, String label, Kind kind, String hint) {}

    static final List<Field> STRATEGY = List.of(
            new Field("budgetCap", "Budget in play", Kind.COINS, "Coins tied up at once: buy orders plus unsold items"),
            new Field("perItemCap", "Most per product", Kind.COINS, "Coins in any one product"),
            new Field("dailyBuyCap", "Most bought per day", Kind.COINS, "Hypixel's own limit is 15B a day"),
            new Field("maxOpenOrders", "Order slots", Kind.INT, "Bazaar allows 14, 21 or 28 with Bazaar Flipper"),
            new Field("maxNewPerUpdate", "New flips per update", Kind.INT, "How fast it opens positions (an update is ~20 s)"),
            new Field("minOrderCoins", "Smallest order", Kind.COINS, "Skip orders worth less than this"),
            new Field("minMargin", "Min margin %", Kind.PCT, "After tax, at the prices it would trade at"),
            new Field("minItemsPerHour", "Min items per hour", Kind.NUM, "On the slower side: low volume means slow fills"),
            new Field("maxRisk", "Max risk %", Kind.PCT, "From the manipulation and trap detectors"),
            new Field("stopLossPct", "Stop-loss %", Kind.PCT, "Sell instantly when the best price falls this far below cost"),
            new Field("maxBuyHours", "Give up buying after h", Kind.NUM, "Cancel a buy order that hasn't filled by then"),
            new Field("maxSellHours", "Cut the price after h", Kind.NUM, "Then the sell offer may go down to the stop-loss price"),
            new Field("repriceIntervalSeconds", "Re-bid at most every s", Kind.NUM, "How soon it answers being outbid"),
            new Field("maxReprices", "Max re-bids per order", Kind.INT, "0: no cap, re-bid while the margin holds"),
            new Field("useFlipOrder", "Use Flip Order", Kind.BOOL, "on: filled buy orders become sell offers, no claiming"),
            new Field("maxPerProduct", "Batches per product", Kind.INT, "Buy again while earlier batches still sell"),
            new Field("maxOrderItems", "Largest order (items)", Kind.NUM, "Part-filled cancels are claimed (~2,240 fit)"),
            new Field("lossCooldownMinutes", "Cool-down after a loss min", Kind.NUM, "Before trading that product again"),
            new Field("productCooldownMinutes", "Cool-down after a flip min", Kind.NUM, "Before the same product again"),
            new Field("whitelist", "Only these products", Kind.LIST, "Product ids, comma separated (empty: all)"),
            new Field("blacklist", "Never these products", Kind.LIST, "Product ids, comma separated"));

    static String show(JsonElement v, Kind kind) {
        if (v == null || v.isJsonNull()) {
            return "";
        }
        return switch (kind) {
            case COINS -> Format.coins(v.getAsDouble());
            case PCT -> trim(v.getAsDouble() * 100);
            case INT -> String.valueOf(v.getAsLong());
            case NUM -> trim(v.getAsDouble());
            case BOOL -> v.getAsBoolean() ? "on" : "off";
            case LIST -> {
                List<String> out = new ArrayList<>();
                if (v.isJsonArray()) {
                    for (JsonElement e : v.getAsJsonArray()) {
                        out.add(e.getAsString());
                    }
                }
                yield String.join(", ", out);
            }
        };
    }

    private static String trim(double d) {
        String s = String.format(Locale.ROOT, "%.3f", d);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    /** The JSON value typed into a field, or null when it does not parse. */
    static JsonElement parse(String text, Kind kind) {
        String s = text.trim();
        try {
            return switch (kind) {
                case COINS -> {
                    Double d = Format.parseCoins(s);
                    yield d == null ? null : new JsonPrimitive(d);
                }
                case PCT -> new JsonPrimitive(Double.parseDouble(s.replace("%", "")) / 100.0);
                case INT -> new JsonPrimitive(Long.parseLong(s));
                case NUM -> new JsonPrimitive(Double.parseDouble(s));
                case BOOL -> switch (s.toLowerCase(Locale.ROOT)) {
                    case "on", "true", "yes", "1" -> new JsonPrimitive(true);
                    case "off", "false", "no", "0" -> new JsonPrimitive(false);
                    default -> null;
                };
                case LIST -> {
                    JsonArray a = new JsonArray();
                    for (String part : s.split(",")) {
                        String p = part.trim().toUpperCase(Locale.ROOT).replace(' ', '_');
                        if (!p.isEmpty()) {
                            a.add(p);
                        }
                    }
                    yield a;
                }
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void loadStrategy(JsonObject risk) {
        for (Field f : STRATEGY) {
            ui.setText("rk:" + f.key(), show(risk.get(f.key()), f.kind()));
        }
        strategyLoaded = true;
    }

    private void drawStrategy(Rect r) {
        Theme t = ui.t;
        JsonObject risk = ctx.client.risk;
        if (risk == null) {
            ui.text("Loading the backend's settings...", r.x(), r.y() + 4, t.textFaint);
            return;
        }
        if (!strategyLoaded) {
            loadStrategy(risk);
        }
        Api.Orders o = ctx.client.orders;
        boolean live = o != null && !o.manager().control().dryRun();
        ui.text("How SkyBz trades. These are the " + (live ? "LIVE" : "paper") + " settings: paper and live each keep their own.", r.x(), r.y(),
                live ? t.negative : t.textDim);
        Rect bar = new Rect(r.x(), r.bottom() - 18, r.w(), 18);
        Rect area = new Rect(r.x(), r.y() + 14, r.w(), r.h() - 14 - 24);
        int labelW = 140;
        int fieldW = 110;
        int rowH = 20;
        int content = STRATEGY.size() * rowH;
        int off = ui.beginScroll("strategy", area, content);
        int y = area.y() - off;
        List<String> bad = new ArrayList<>();
        for (Field f : STRATEGY) {
            ui.text(f.label(), area.x(), y + 5, t.textDim);
            int fw = f.kind() == Kind.LIST ? Math.min(260, area.w() - labelW - 12) : fieldW;
            String v = ui.textField("rk:" + f.key(), new Rect(area.x() + labelW, y, fw, 16), "");
            if (parse(v, f.kind()) == null) {
                bad.add(f.label());
                ui.text("?", area.x() + labelW + fw + 4, y + 5, t.negative);
            }
            if (f.kind() != Kind.LIST) {
                ui.textFit(f.hint(), area.x() + labelW + fw + 12, y + 5, area.w() - labelW - fw - 20, t.textFaint);
            }
            y += rowH;
        }
        ui.endScroll("strategy", area, content);
        if (ui.button("saveRisk", new Rect(bar.x(), bar.y(), 70, 18), "Save", Ui.Style.PRIMARY)) {
            if (!bad.isEmpty()) {
                say("Fix: " + String.join(", ", bad));
            } else {
                JsonObject changes = new JsonObject();
                for (Field f : STRATEGY) {
                    changes.add(f.key(), parse(ui.text("rk:" + f.key()), f.kind()));
                }
                say("Saving...");
                ctx.client.putRisk(changes).thenAccept(m -> {
                    say(m);
                    strategyLoaded = false;
                });
            }
        }
        if (ui.button("reloadRisk", new Rect(bar.x() + 76, bar.y(), 70, 18), "Undo edits", Ui.Style.SECONDARY)) {
            loadStrategy(risk);
        }
        ui.textFit("Coins: 10m, 2.5m, 500k. Percent: 4 means 4%. Saved on the backend; refused values are explained in the footer.",
                bar.x() + 154, bar.y() + 5, bar.w() - 154, t.textFaint);
    }

    // --- settings -------------------------------------------------------------------------------------------------

    static final List<String> CORNERS = List.of("Top left", "Top right", "Bottom left", "Bottom right");
    static final List<String> ROWS = List.of("0", "2", "4", "6", "8", "10");
    static final List<String> LAYOUTS = List.of("Compact", "Normal", "Detailed");
    static final List<String> SCALES = List.of("Auto", "0.75", "1", "1.25", "1.5", "2");
    static final List<String> HUD_SCALES = List.of("0.5", "0.75", "1", "1.25", "1.5", "2");
    static final List<String> SIDES = List.of("Automatic", "Left of the menu", "Right of the menu");
    static final List<String> TAXES = List.of("1.25% (no upgrade)", "1.125% (Flipper I)", "1% (Flipper II)");
    static final List<String> OFFSETS = List.of("-200", "-100", "-50", "-20", "0", "20", "50", "100", "200");

    private static String scaleText(float f) {
        return f == 0 ? "Auto" : trim(f);
    }

    private void drawSettings(Rect r) {
        Theme t = ui.t;
        var cfg = ctx.config;
        if (!settingsLoaded) {
            ui.setText("url", cfg.backendUrl);
            ui.setText("token", "");
            ui.setText("operator", cfg.operator);
            settingsLoaded = true;
        }
        int labelW = 120;
        int half = (r.w() - 14 - 8) / 2;
        int off = ui.beginScroll("settings", r, 760);
        Rect a = new Rect(r.x(), r.y() - off, half, r.h());
        Rect b = new Rect(r.x() + half + 14, r.y() - off, half, r.h());

        // Left column: connection, window, HUD.
        int y = a.y();
        y = section(a, y, "CONNECTION");
        int fieldW = Math.min(200, a.w() - labelW - 4);
        ui.text("Backend address", a.x(), y + 5, t.textDim);
        ui.textField("url", new Rect(a.x() + labelW, y, fieldW, 16), dev.skybz.client.config.ClientConfig.DEFAULT_URL);
        y += 20;
        ui.text("Admin token", a.x(), y + 5, t.textDim);
        ui.textField("token", new Rect(a.x() + labelW, y, fieldW, 16), cfg.token.isEmpty() ? "paste ADMIN_TOKEN" : "set (type to replace)", 200);
        y += 20;
        ui.text("Audit name", a.x(), y + 5, t.textDim);
        ui.textField("operator", new Rect(a.x() + labelW, y, fieldW, 16), "your player name");
        y += 20;
        if (ui.button("saveConn", new Rect(a.x() + labelW, y, 70, 16), "Save", Ui.Style.PRIMARY) || ui.key(Ui.Key.ENTER)) {
            String url = ui.text("url").trim();
            cfg.backendUrl = url.isEmpty() ? dev.skybz.client.config.ClientConfig.DEFAULT_URL : url;
            String tok = ui.text("token").trim();
            if (!tok.isEmpty()) {
                cfg.token = tok;
                ui.setText("token", "");
            }
            cfg.operator = ui.text("operator").trim();
            ctx.save();
            ctx.client.reset();
            say("Saved. Connecting to " + cfg.backendUrl + "...");
        }
        y += 24;
        y = section(a, y, "WINDOW");
        String scale = choice(a, y, labelW, "Window scale", "uiScale", scaleText(cfg.uiScale), SCALES);
        y += 19;
        String theme = choice(a, y, labelW, "Theme", "theme", Theme.palette(cfg.theme).name(), Theme.names());
        y += 23;
        y = section(a, y, "HUD");
        boolean hud = toggle(a, y, labelW, "Show the HUD", "hud", cfg.hudEnabled);
        y += 19;
        String layout = choice(a, y, labelW, "Layout", "hudLayout", LAYOUTS.get(cfg.hudLayout), LAYOUTS);
        y += 19;
        String hudScale = choice(a, y, labelW, "HUD scale", "hudScale", trim(cfg.hudScale), withCurrent(HUD_SCALES, trim(cfg.hudScale)));
        y += 19;
        String corner = choice(a, y, labelW, "Corner", "corner", CORNERS.get(cfg.hudCorner), CORNERS);
        y += 19;
        String offX = choice(a, y, labelW, "Move right / left", "offX", String.valueOf(cfg.hudOffsetX), withCurrent(OFFSETS, String.valueOf(cfg.hudOffsetX)));
        y += 19;
        String offY = choice(a, y, labelW, "Move down / up", "offY", String.valueOf(cfg.hudOffsetY), withCurrent(OFFSETS, String.valueOf(cfg.hudOffsetY)));
        y += 19;
        String rows = choice(a, y, labelW, "Positions listed", "rows", String.valueOf(cfg.hudRows), withCurrent(ROWS, String.valueOf(cfg.hudRows)));
        y += 19;
        boolean showExec = toggle(a, y, labelW, "Executor section", "hudExec", cfg.hudShowExecutor);
        y += 19;
        boolean showWatched = toggle(a, y, labelW, "Your orders section", "hudWatched", cfg.hudShowWatched);
        y += 19;
        boolean showOpps = toggle(a, y, labelW, "Best opportunities", "hudOpps", cfg.hudShowOpportunities);
        int leftEnd = y + 19;

        // Right column: overlays, alerts, tax, keys.
        y = b.y();
        y = section(b, y, "BAZAAR MENU OVERLAYS");
        boolean overlays = toggle(b, y, labelW, "Overlays", "overlays", cfg.overlays);
        y += 19;
        boolean panel = toggle(b, y, labelW, "Side panel", "overlayPanel", cfg.overlayPanel);
        y += 19;
        boolean highlight = toggle(b, y, labelW, "Colour your orders", "overlayHighlight", cfg.overlayHighlight);
        y += 19;
        boolean tips = toggle(b, y, labelW, "Tooltip lines", "overlayTooltips", cfg.overlayTooltips);
        y += 19;
        String sideC = choice(b, y, labelW, "Panel side", "overlaySide", SIDES.get(cfg.overlaySide), SIDES);
        y += 19;
        String oScale = choice(b, y, labelW, "Panel scale", "overlayScale", trim(cfg.overlayScale), withCurrent(HUD_SCALES, trim(cfg.overlayScale)));
        y += 23;
        y = section(b, y, "ALERTS AND TOASTS");
        boolean outChat = toggle(b, y, labelW, "Outbid in chat", "outChat", cfg.alertOutbidChat);
        y += 19;
        boolean outSound = toggle(b, y, labelW, "Outbid sound", "outSound", cfg.alertOutbidSound);
        y += 19;
        boolean fillSound = toggle(b, y, labelW, "Filled sound", "fillSound", cfg.alertFilledSound);
        y += 19;
        boolean toasts = toggle(b, y, labelW, "Toasts", "toasts", cfg.toasts);
        y += 19;
        boolean fills = toggle(b, y, labelW, "Toast every fill", "fills", cfg.toastFills);
        y += 19;
        String tax = choice(b, y, labelW, "Your Bazaar tax", "tax", TAXES.get(taxIndex(cfg.taxPercent)), TAXES);
        y += 23;
        y = drawProtections(b, y, labelW) + 8;
        y = section(b, y, "KEYS (Options > Controls > SkyBz)");
        ui.text("Open this window: Right Control · Executor off: F10", b.x(), y, t.textDim);
        y += 11;
        for (String line : ui.wrap("Also: " + String.join(" · ", java.util.Arrays.stream(Hotkeys.Action.values()).map(k -> k.description).toList()),
                b.w())) {
            ui.text(line, b.x(), y, t.textFaint);
            y += 10;
        }
        ui.endScroll("settings", r, Math.max(y, leftEnd) - (r.y() - off) + 6);

        boolean changed = hud != cfg.hudEnabled || !layout.equals(LAYOUTS.get(cfg.hudLayout)) || !hudScale.equals(trim(cfg.hudScale))
                || CORNERS.indexOf(corner) != cfg.hudCorner || !offX.equals(String.valueOf(cfg.hudOffsetX)) || !offY.equals(String.valueOf(cfg.hudOffsetY))
                || !rows.equals(String.valueOf(cfg.hudRows)) || showExec != cfg.hudShowExecutor || showWatched != cfg.hudShowWatched
                || showOpps != cfg.hudShowOpportunities || overlays != cfg.overlays || panel != cfg.overlayPanel || highlight != cfg.overlayHighlight
                || tips != cfg.overlayTooltips || SIDES.indexOf(sideC) != cfg.overlaySide || !oScale.equals(trim(cfg.overlayScale))
                || outChat != cfg.alertOutbidChat || outSound != cfg.alertOutbidSound || fillSound != cfg.alertFilledSound || toasts != cfg.toasts
                || fills != cfg.toastFills || TAXES.indexOf(tax) != taxIndex(cfg.taxPercent) || !theme.equals(cfg.theme)
                || !scale.equals(scaleText(cfg.uiScale));
        if (changed) {
            cfg.hudEnabled = hud;
            cfg.hudLayout = Math.max(0, LAYOUTS.indexOf(layout));
            cfg.hudScale = parseFloat(hudScale, cfg.hudScale);
            cfg.hudCorner = Math.max(0, CORNERS.indexOf(corner));
            cfg.hudOffsetX = parseInt(offX, cfg.hudOffsetX);
            cfg.hudOffsetY = parseInt(offY, cfg.hudOffsetY);
            cfg.hudRows = parseInt(rows, cfg.hudRows);
            cfg.hudShowExecutor = showExec;
            cfg.hudShowWatched = showWatched;
            cfg.hudShowOpportunities = showOpps;
            cfg.overlays = overlays;
            cfg.overlayPanel = panel;
            cfg.overlayHighlight = highlight;
            cfg.overlayTooltips = tips;
            cfg.overlaySide = Math.max(0, SIDES.indexOf(sideC));
            cfg.overlayScale = parseFloat(oScale, cfg.overlayScale);
            cfg.alertOutbidChat = outChat;
            cfg.alertOutbidSound = outSound;
            cfg.alertFilledSound = fillSound;
            cfg.toasts = toasts;
            cfg.toastFills = fills;
            cfg.taxPercent = new double[] {1.25, 1.125, 1.0}[Math.max(0, TAXES.indexOf(tax))];
            cfg.theme = theme;
            cfg.uiScale = "Auto".equals(scale) ? 0f : parseFloat(scale, cfg.uiScale);
            ctx.save();
        }
    }

    static final List<String> CLICK_MS = List.of("300", "400", "500", "650", "800", "1000", "1500", "2000");
    static final List<String> CLICK_VAR_MS = List.of("0", "100", "150", "250", "400", "600");
    static final List<String> COMMAND_S = List.of("1", "2", "4", "8", "15", "30");
    static final List<String> COMMAND_VAR_S = List.of("0", "1", "2.5", "5", "8", "15");
    static final List<String> RUN_MIN = List.of("30", "60", "120", "180", "240", "360");
    static final List<String> RUN_VAR_MIN = List.of("0", "10", "20", "30", "60");
    static final List<String> BREAK_MIN = List.of("10", "20", "30", "60", "120");
    static final List<String> BREAK_VAR_MIN = List.of("0", "5", "10", "20", "30");

    /**
     * The executor's pacing (SkyFlip AutoBuy's delays: base +/- uniform variance, fresh for every action), its staff
     * checks and its rest cycle. Returns where the section ends.
     */
    private int drawProtections(Rect a, int y, int labelW) {
        Theme t = ui.t;
        var cfg = ctx.config;
        y = section(a, y, "EXECUTOR PACING (from SkyFlip AutoBuy)");
        String click = choice(a, y, labelW, "Wait before a click, ms", "clickMs", String.valueOf(cfg.execClickDelayMs), withCurrent(CLICK_MS,
                String.valueOf(cfg.execClickDelayMs)));
        y += 19;
        String clickVar = choice(a, y, labelW, "   +/- random, ms", "clickVar", String.valueOf(cfg.execClickDelayVarianceMs), withCurrent(CLICK_VAR_MS,
                String.valueOf(cfg.execClickDelayVarianceMs)));
        y += 19;
        String cmd = choice(a, y, labelW, "Between commands, s", "cmdS", trim(cfg.execCommandDelayMs / 1000f), withCurrent(COMMAND_S,
                trim(cfg.execCommandDelayMs / 1000f)));
        y += 19;
        String cmdVar = choice(a, y, labelW, "   +/- random, s", "cmdVar", trim(cfg.execCommandDelayVarianceMs / 1000f), withCurrent(COMMAND_VAR_S,
                trim(cfg.execCommandDelayVarianceMs / 1000f)));
        y += 19;
        for (String line : ui.wrap("Each click waits from the moment its menu appears, as a player reads it first.", a.w())) {
            ui.text(line, a.x(), y, t.textFaint);
            y += 10;
        }
        y += 4;
        y = section(a, y, "STAFF CHECKS (executor stops at once)");
        boolean rot = toggle(a, y, labelW, "Camera turned", "scRot", cfg.staffCheckRotation);
        y += 19;
        boolean blocks = toggle(a, y, labelW, "Block placed next to you", "scBlocks", cfg.staffCheckBlocks);
        y += 19;
        boolean cage = toggle(a, y, labelW, "Caged", "scCage", cfg.staffCheckCage);
        y += 19;
        boolean hotbar = toggle(a, y, labelW, "Hotbar / menu changed", "scHotbar", cfg.staffCheckHotbarMenu);
        y += 19;
        boolean tp = toggle(a, y, labelW, "Teleported", "scTp", cfg.staffCheckTeleport);
        y += 19;
        var guard = ctx.guard;
        String last = guard == null ? null : guard.lastStaffCheck();
        ui.textFit(last == null ? "None seen this session." : "Last seen: " + last, a.x(), y, a.w(), last == null ? t.textFaint : t.negative);
        y += 14;
        y = section(a, y, "REST CYCLE (log out for breaks)");
        boolean restOn = toggle(a, y, labelW, "Take breaks", "restOn", cfg.restCycle);
        y += 19;
        String run = choice(a, y, labelW, "Run for, min", "restRun", String.valueOf(cfg.restFlipMinutes), withCurrent(RUN_MIN,
                String.valueOf(cfg.restFlipMinutes)));
        y += 19;
        String runVar = choice(a, y, labelW, "   +/- random, min", "restRunVar", String.valueOf(cfg.restFlipVarianceMinutes), withCurrent(RUN_VAR_MIN,
                String.valueOf(cfg.restFlipVarianceMinutes)));
        y += 19;
        String brk = choice(a, y, labelW, "Break for, min", "restBreak", String.valueOf(cfg.restBreakMinutes), withCurrent(BREAK_MIN,
                String.valueOf(cfg.restBreakMinutes)));
        y += 19;
        String brkVar = choice(a, y, labelW, "   +/- random, min", "restBreakVar", String.valueOf(cfg.restBreakVarianceMinutes), withCurrent(
                BREAK_VAR_MIN, String.valueOf(cfg.restBreakVarianceMinutes)));
        y += 19;
        ui.textFit(guard == null ? "" : "Now: " + guard.restStatus(System.currentTimeMillis()), a.x(), y, a.w(), t.textDim);
        y += 12;

        int newClick = parseInt(click, cfg.execClickDelayMs);
        int newClickVar = parseInt(clickVar, cfg.execClickDelayVarianceMs);
        int newCmd = Math.round(parseFloat(cmd, cfg.execCommandDelayMs / 1000f) * 1000);
        int newCmdVar = Math.round(parseFloat(cmdVar, cfg.execCommandDelayVarianceMs / 1000f) * 1000);
        long newRun = parseInt(run, (int) cfg.restFlipMinutes);
        long newRunVar = parseInt(runVar, (int) cfg.restFlipVarianceMinutes);
        long newBrk = parseInt(brk, (int) cfg.restBreakMinutes);
        long newBrkVar = parseInt(brkVar, (int) cfg.restBreakVarianceMinutes);
        boolean changed = newClick != cfg.execClickDelayMs || newClickVar != cfg.execClickDelayVarianceMs || newCmd != cfg.execCommandDelayMs
                || newCmdVar != cfg.execCommandDelayVarianceMs || rot != cfg.staffCheckRotation || blocks != cfg.staffCheckBlocks
                || cage != cfg.staffCheckCage || hotbar != cfg.staffCheckHotbarMenu || tp != cfg.staffCheckTeleport || restOn != cfg.restCycle
                || newRun != cfg.restFlipMinutes || newRunVar != cfg.restFlipVarianceMinutes || newBrk != cfg.restBreakMinutes
                || newBrkVar != cfg.restBreakVarianceMinutes;
        if (changed) {
            cfg.execClickDelayMs = newClick;
            cfg.execClickDelayVarianceMs = newClickVar;
            cfg.execCommandDelayMs = newCmd;
            cfg.execCommandDelayVarianceMs = newCmdVar;
            cfg.staffCheckRotation = rot;
            cfg.staffCheckBlocks = blocks;
            cfg.staffCheckCage = cage;
            cfg.staffCheckHotbarMenu = hotbar;
            cfg.staffCheckTeleport = tp;
            cfg.restCycle = restOn;
            cfg.restFlipMinutes = newRun;
            cfg.restFlipVarianceMinutes = newRunVar;
            cfg.restBreakMinutes = newBrk;
            cfg.restBreakVarianceMinutes = newBrkVar;
            cfg.normalized();
            ctx.save();
        }
        return y;
    }

    private static int taxIndex(double tax) {
        if (Math.abs(tax - 1.0) < 1e-6) {
            return 2;
        }
        return Math.abs(tax - 1.125) < 1e-6 ? 1 : 0;
    }

    private static float parseFloat(String s, float fallback) {
        try {
            return Float.parseFloat(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int section(Rect r, int y, String title) {
        ui.text(title, r.x(), y, ui.t.textFaint);
        ui.hline(r.x() + ui.width(title) + 6, r.right(), y + 4, ui.t.border);
        return y + 13;
    }

    private String choice(Rect r, int y, int labelW, String label, String id, String current, List<String> options) {
        ui.text(label, r.x(), y + 4, ui.t.textDim);
        return ui.cycle(id, new Rect(r.x() + labelW, y, Math.min(150, r.w() - labelW), 15), current, options);
    }

    private boolean toggle(Rect r, int y, int labelW, String label, String id, boolean value) {
        ui.text(label, r.x(), y + 4, ui.t.textDim);
        return ui.toggle(id, new Rect(r.x() + labelW, y, 60, 15), value);
    }
}
