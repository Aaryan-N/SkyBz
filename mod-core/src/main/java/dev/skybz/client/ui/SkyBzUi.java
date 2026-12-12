package dev.skybz.client.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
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
        OVERVIEW("Overview", "TRADING"),
        POSITIONS("Positions", "TRADING"),
        MARKET("Market", "TRADING"),
        WATCHLIST("Watchlist", "TRADING"),
        MY_ORDERS("My orders", "TRADING"),
        ALERTS("Price alerts", "TRADING"),
        ACTIVITY("Activity", "TRADING"),
        EXECUTOR("Executor", "AUTOMATION"),
        PACING("Limits & pacing", "AUTOMATION"),
        SAFETY("Safety & breaks", "AUTOMATION"),
        STRATEGY("Strategy", "AUTOMATION"),
        HUD("HUD", "SETTINGS"),
        OVERLAYS("Bazaar menus", "SETTINGS"),
        NOTIFICATIONS("Alerts & chat", "SETTINGS"),
        SETTINGS("General", "SETTINGS");

        final String label;
        final String group;

        Page(String label, String group) {
            this.label = label;
            this.group = group;
        }

        boolean settingsPage() {
            return this == PACING || this == SAFETY || this == HUD || this == OVERLAYS || this == NOTIFICATIONS || this == SETTINGS;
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

    private final SettingsPages settings;

    public SkyBzUi(ClientContext ctx) {
        this.ctx = ctx;
        this.settings = new SettingsPages(this);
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
                case "LIMITS", "PACE" -> "PACING";
                case "BAZAAR", "MENUS" -> "OVERLAYS";
                case "CHAT", "SOUNDS" -> "NOTIFICATIONS";
                case "GENERAL", "CONNECTION" -> "SETTINGS";
                case "BOOKMARKS", "WATCH" -> "WATCHLIST";
                case "ALERT", "PRICEALERTS" -> "ALERTS";
                case "BREAKS", "STAFF" -> "SAFETY";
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
        settings.reset();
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

    void say(String msg) {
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
        int w = Math.min(1000, c.width() - 16);
        int h = Math.min(600, c.height() - 16);
        Rect win = new Rect((c.width() - w) / 2, (c.height() - h) / 2, w, h);
        ui.panel(win, Theme.opacity(t.surface, ctx.config.windowOpacity), t.border);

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
            ui.badge(right, head.y() + 6, mode, ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) || "liquidating".equals(ctl.mode()) ? t.warning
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

        // Sidebar: pages in three groups.
        Rect side = new Rect(win.x(), head.bottom() + 1, 120, win.h() - 23 - 16);
        int rowH = Math.max(15, Math.min(18, (side.h() - 8 - 3 * 14) / Page.values().length));
        // On a small screen the page list scrolls rather than running into the footer.
        int sideContent = 6 + Page.values().length * rowH + 3 * 11 + 2 * 4 + 6;
        boolean sideScrolls = sideContent > side.h();
        int y = side.y() + 6 - (sideScrolls ? ui.beginScroll("sidebar", side, sideContent) : 0);
        String group = null;
        for (Page p : Page.values()) {
            if (!p.group.equals(group)) {
                group = p.group;
                if (p != Page.OVERVIEW) {
                    y += 4;
                }
                ui.text(group, side.x() + 9, y + 1, t.textFaint);
                y += 11;
            }
            Rect r = new Rect(side.x() + 5, y, side.w() - 10, rowH - 2);
            boolean sel = p == page;
            if (sel) {
                ui.panel(r, Theme.alpha(t.accent, 0.18f), t.accentDim);
            } else if (ui.hovered(r)) {
                ui.panel(r, t.surfaceHover, 0);
            }
            ui.text(p.label, r.x() + 7, r.y() + (r.h() - 8) / 2, sel ? t.text : t.textDim);
            String count = sideCount(p, o);
            if (count != null) {
                ui.textRight(count, r.right() - 6, r.y() + (r.h() - 8) / 2, t.accent);
            }
            if (ui.clicked(r) && !confirmKill) {
                page = p;
                settingsLoaded = false;
                strategyLoaded = false;
                settings.reset();
            }
            y += rowH;
        }
        if (sideScrolls) {
            ui.endScroll("sidebar", side, sideContent);
        }
        c.fill(side.right(), side.y(), side.right() + 1, side.bottom(), t.border);

        // Footer: last command result, else data age.
        Rect foot = new Rect(win.x(), win.bottom() - 16, win.w(), 16);
        ui.hline(win.x(), win.right(), foot.y(), t.border);
        String m = message;
        String left = m != null && now - messageAt < 8000 ? m : footerText(now);
        ui.text(ui.fit(left, foot.w() - 16), foot.x() + 8, foot.y() + 5, t.textDim);

        Rect body = new Rect(side.right() + 1, side.y(), win.right() - side.right() - 1, foot.y() - side.y()).inset(14, 12);
        if (confirmKill) {
            drawKillConfirm(body);
            return;
        }
        String problem = problem();
        if (problem != null && !page.settingsPage() && page != Page.EXECUTOR && page != Page.MY_ORDERS && page != Page.WATCHLIST && page != Page.ALERTS) {
            drawProblem(body, problem);
            return;
        }
        switch (page) {
            case OVERVIEW -> drawOverview(body, now);
            case POSITIONS -> drawPositions(body, now);
            case MARKET -> drawMarket(body);
            case MY_ORDERS -> drawMyOrders(body, now);
            case ACTIVITY -> drawActivity(body, now);
            case WATCHLIST -> drawWatchlist(body);
            case ALERTS -> drawAlerts(body, now);
            case EXECUTOR -> drawExecutor(body, now);
            case STRATEGY -> drawStrategy(body);
            case PACING, SAFETY, HUD, OVERLAYS, NOTIFICATIONS, SETTINGS -> settings.draw(page, body);
        }
    }

    private String sideCount(Page p, Api.Orders o) {
        return switch (p) {
            case POSITIONS -> o == null || o.manager().open().isEmpty() ? null : String.valueOf(o.manager().open().size());
            case MY_ORDERS -> ctx.watch.size() == 0 ? null : String.valueOf(ctx.watch.size());
            case WATCHLIST -> ctx.config.bookmarks.isEmpty() ? null : String.valueOf(ctx.config.bookmarks.size());
            case ALERTS -> ctx.alerts.inbox().isEmpty() ? null : String.valueOf(ctx.alerts.inbox().size());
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
            case "liquidating" -> "Liquidating: selling everything, then stopping";
            default -> "Stopped";
        };
        ui.dot(banner.x() + 7, banner.y() + 10, ctl.killed() ? t.negative : ctl.running() ? t.positive : t.warning);
        ui.text(ui.fit(state + (ctl.dryRun() ? " · paper" : " · LIVE") + (ctl.killed() && ctl.killReason() != null ? ": " + ctl.killReason() : ""),
                banner.w() - 320), banner.x() + 16, banner.y() + 9, t.text);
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
            // Liquidate: buy nothing more, sell everything (above break-even) and collect it, then stop.
            for (String[] b : new String[][] {{"stop", "Stop"}, {"liquidate", "Liquidate"}, {"pause", "Pause"}, {"start", "Start"}}) {
                int w = b[0].equals("liquidate") ? 66 : 46;
                bx -= w + 4;
                boolean current = b[0].equals(ctl.mode()) || b[0].equals("start") && ctl.running()
                        || b[0].equals("liquidate") && "liquidating".equals(ctl.mode());
                Ui.Style style = b[0].equals("start") && !current ? Ui.Style.PRIMARY : Ui.Style.SECONDARY;
                if (ui.button(b[0], new Rect(bx, banner.y() + 4, w, 18), b[1], style) && !current) {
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
                String nm = (ctx.bookmarked(f.productId()) ? "★ " : "") + name(f.productId()) + (trading.contains(f.productId()) ? " *" : "");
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
        ui.text(ui.fit(name(c.productId()), r.w() - 30), x, y, t.accent);
        boolean starred = ctx.bookmarked(c.productId());
        Rect star = new Rect(right - 14, y - 3, 14, 13);
        ui.text(starred ? "★" : "☆", star.x() + 2, y, starred ? t.warning : t.textDim);
        if (ui.clicked(star)) {
            ctx.toggleBookmark(c.productId());
            say(starred ? "Removed from the watchlist" : "Added to the watchlist");
        }
        y += 14;
        int bw = (r.w() - 12 - 8) / 3;
        if (ui.button("mdOpen", new Rect(x, y, bw, 15), "Open in Bazaar", Ui.Style.SECONDARY)) {
            ctx.openProduct(c.productId());
        }
        if (ui.button("mdLink", new Rect(x + bw + 4, y, bw, 15), ctx.config.linkSite, Ui.Style.SECONDARY)) {
            ctx.openUrl.accept(dev.skybz.client.bazaar.Links.url(ctx.config.linkSite, c.productId()));
        }
        if (ui.button("mdAlert", new Rect(x + 2 * (bw + 4), y, bw, 15), "Set alert", Ui.Style.SECONDARY)) {
            alertProduct = c.productId();
            ui.setText("alPrice", Format.price(c.bestAsk()).replace(",", ""));
            page = Page.ALERTS;
        }
        y += 20;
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

    private void drawExecutor(Rect r, long now) {
        Theme t = ui.t;
        var x = ctx.executor;
        if (x == null) {
            ui.text("The executor is not available here.", r.x(), r.y() + 4, t.textDim);
            return;
        }
        var cfg = ctx.config;
        var st = ctx.link == null ? null : ctx.link.status;
        int gap = 18;
        int half = (r.w() - gap) / 2;
        Rect leftCol = new Rect(r.x(), r.y(), half, r.h());
        Rect rightCol = new Rect(r.x() + half + gap, r.y(), r.w() - half - gap, r.h());

        // Left: mode and what it sees.
        int y = leftCol.y();
        y = heading(leftCol, y, "MODE");
        int bx = leftCol.x();
        for (var m : BazaarExecutor.Mode.values()) {
            String label = m.name().charAt(0) + m.name().substring(1).toLowerCase(Locale.ROOT);
            Ui.Style style = x.mode() == m ? (m == BazaarExecutor.Mode.AUTO ? Ui.Style.DANGER : Ui.Style.PRIMARY) : Ui.Style.SECONDARY;
            if (ui.button("mode" + m, new Rect(bx, y, 64, 18), label, style) && x.mode() != m) {
                if (m == BazaarExecutor.Mode.AUTO) {
                    confirmExec = "auto";
                } else {
                    x.setMode(m);
                    confirmExec = null;
                    say("Executor " + m);
                }
            }
            bx += 68;
        }
        y += 24;
        for (String line : ui.wrap("Off does nothing. Assist opens the menus and fills in each order; you click every final confirm. Auto clicks"
                + " it too. The stop key (F10) switches it off anywhere, even in menus.", leftCol.w())) {
            ui.text(line, leftCol.x(), y, t.textFaint);
            y += 10;
        }
        y += 4;
        y = heading(leftCol, y, "WHAT IT SEES");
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
            ui.textFit(st.fault(), leftCol.x() + 116, y + 3, leftCol.w() - 116 - 78, t.negative);
            if (ui.button("resume", new Rect(leftCol.right() - 72, y, 72, 16), "Resume", Ui.Style.SECONDARY)) {
                say("Clearing the fault...");
                ctx.client.control("resumeExecutor", null, null).thenAccept(this::say);
            }
            y += 20;
        }
        y += 4;
        y = heading(leftCol, y, "TRADING");
        Api.Orders o = ctx.client.orders;
        boolean live = o != null && !o.manager().control().dryRun();
        if (ui.button("live", new Rect(leftCol.x(), y, 110, 18), live ? "Back to paper" : "Go live...", live ? Ui.Style.SECONDARY : Ui.Style.DANGER)) {
            if (live) {
                say("Switching to paper...");
                ctx.client.control("dryRun", null, true).thenAccept(this::say);
            } else {
                confirmExec = "live";
            }
        }
        y += 24;
        for (String line : ui.wrap(live ? "Real coins. Stop the order manager and let open flips finish before switching back."
                : "Going live needs: SkyBz stopped, no open flips, the executor in Assist or Auto, and you in SkyBlock.", leftCol.w())) {
            ui.text(line, leftCol.x(), y, t.textFaint);
            y += 10;
        }

        // Right: inventory and stash, then the limits in force.
        y = rightCol.y();
        y = heading(rightCol, y, "INVENTORY AND STASH");
        int free = x.freeSlots;
        y = row(rightCol, y, "Free slots", free < 0 ? "unknown" : free + " of 36", free < 0 ? t.textDim : free == 0 ? t.negative : free < 6 ? t.warning
                : t.positive);
        ui.meter(new Rect(rightCol.x() + 116, y, Math.min(160, rightCol.w() - 120), 3), free < 0 ? 0 : (36 - free) / 36.0, free < 6 ? t.warning : t.accent);
        y += 8;
        long stash = x.stash;
        y = row(rightCol, y, "Stash", stash == 0 ? "empty" : stash < 0 ? "some items (count on Hypixel's next reminder)" : stash + " waiting",
                stash == 0 ? t.textDim : t.warning);
        int held = 0;
        int waiting = 0;
        if (o != null) {
            for (Api.OpenFlip f : o.manager().open()) {
                held += f.held();
                if (f.buy() != null && f.buy().live() && f.buy().filled() > f.buy().claimed()) {
                    waiting += f.buy().filled() - f.buy().claimed();
                }
            }
        }
        y = row(rightCol, y, "To list", held == 0 ? "nothing" : held + " items claimed, listed next", held == 0 ? t.textDim : t.text);
        y = row(rightCol, y, "In part-filled orders", waiting == 0 ? "nothing" : waiting + " items (" + (waiting + 63) / 64 + " slots if claimed)",
                t.textDim);
        y = row(rightCol, y, "Stash pickup", cfg.execPickupStash ? "automatic at " + cfg.execStashMinFreeSlots + "+ free slots" : "off", t.textDim);
        if (ui.button("pickStash", new Rect(rightCol.x() + 116, y + 2, 110, 16), "Pick up stash now", Ui.Style.SECONDARY)) {
            ctx.gameCommand.accept("pickupstash");
            say("Sent /pickupstash");
        }
        y += 24;
        for (String line : ui.wrap("A cancelled or re-bid part-filled buy order claims what it bought into your inventory. SkyBz lists those items "
                + "straight away, holds re-bids that would overflow (the order keeps filling and is flipped when full) and picks up the stash.", rightCol.w())) {
            ui.text(line, rightCol.x(), y, t.textFaint);
            y += 10;
        }
        y += 6;
        y = heading(rightCol, y, "YOUR LIMITS");
        y = row(rightCol, y, "Most per order", Format.coins(cfg.execMaxOrderCoins), t.text);
        y = row(rightCol, y, "Purse reserve", Format.coins(cfg.execPurseReserve), t.text);
        y = row(rightCol, y, "Commands per hour", String.valueOf(cfg.execMaxCommandsPerHour), t.text);
        y = row(rightCol, y, "Click wait", cfg.execClickDelayMs + " ± " + cfg.execClickDelayVarianceMs + " ms", t.text);
        y = row(rightCol, y, "Between commands", SettingsPages.trim(cfg.execCommandDelayMs / 1000.0) + " ± "
                + SettingsPages.trim(cfg.execCommandDelayVarianceMs / 1000.0) + " s", t.text);
        if (ui.button("editLimits", new Rect(rightCol.x() + 116, y + 2, 110, 16), "Edit limits...", Ui.Style.SECONDARY)) {
            page = Page.PACING;
            settings.reset();
        }

        if (confirmExec != null) {
            Rect box = new Rect(r.x(), r.bottom() - 52, r.w(), 50);
            ui.panel(box, t.surfaceRaised, t.negative);
            String what = confirmExec.equals("auto")
                    ? "AUTO clicks the final confirm itself, with real coins. Hypixel counts this as macroing: ban or wipe risk."
                    : "LIVE trading spends real coins, with the live Strategy limits (start small).";
            ui.textFit(what, box.x() + 10, box.y() + 9, box.w() - 20, t.text);
            if (ui.button("confirmExec", new Rect(box.x() + 10, box.y() + 26, 130, 18), confirmExec.equals("auto") ? "Turn on AUTO" : "Switch to LIVE",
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
            if (ui.button("cancelExec", new Rect(box.x() + 146, box.y() + 26, 70, 18), "Cancel", Ui.Style.SECONDARY)) {
                confirmExec = null;
            }
        }
    }

    /** A section heading inside a page column; returns the y under it. */
    private int heading(Rect r, int y, String title) {
        // Air above every heading but the first in a column.
        if (y > r.y() + 2) {
            y += 8;
        }
        ui.text(title, r.x(), y, ui.t.accent);
        ui.hline(r.x() + ui.width(title) + 8, r.right(), y + 4, ui.t.border);
        return y + 15;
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
        ui.textFit(value, r.x() + 116, y + 3, r.w() - 120, color);
        return y + 14;
    }

    // --- watchlist ------------------------------------------------------------------------------------------------

    /** Products whose name or id contains the query, best known first (for the add boxes). */
    private List<Book.Product> matches(String query, int max) {
        String q = query.trim().toLowerCase(Locale.ROOT);
        List<Book.Product> out = new ArrayList<>();
        if (q.length() < 2) {
            return out;
        }
        for (Book.Product p : ctx.client.book.all()) {
            if (p.displayName().toLowerCase(Locale.ROOT).contains(q) || p.id().toLowerCase(Locale.ROOT).contains(q)) {
                out.add(p);
            }
        }
        out.sort(Comparator.comparing((Book.Product p) -> !p.displayName().toLowerCase(Locale.ROOT).startsWith(q))
                .thenComparing(p -> -(p.sellsPerHour() + p.buysPerHour())));
        return out.subList(0, Math.min(max, out.size()));
    }

    /** A product search box with suggestions under it; returns the product picked this frame, or null. */
    private String productPicker(String id, Rect field) {
        String q = ui.textField(id, field, "Add a product: type its name");
        List<Book.Product> found = matches(q, 6);
        String chosen = null;
        int sx = field.right() + 6;
        int sy = field.y();
        for (Book.Product p : found) {
            String label = p.displayName();
            int cw = ui.chipWidth(label, false);
            if (sx + cw > field.x() + 2000) {
                break;
            }
            if (ui.chip(id + ":" + p.id(), new Rect(sx, sy, cw, 16), label, false)) {
                chosen = p.id();
                ui.setText(id, "");
            }
            sx += cw + 4;
        }
        return chosen;
    }

    private void drawWatchlist(Rect r) {
        Theme t = ui.t;
        var cfg = ctx.config;
        ui.text("Products you watch, with live prices and the flip after your tax. Star products on the Market page too.", r.x(), r.y(), t.textDim);
        ui.clip(new Rect(r.x(), r.y() + 14, r.w(), 18));
        String add = productPicker("wlAdd", new Rect(r.x(), r.y() + 14, 180, 16));
        ui.unclip();
        if (add != null && !ctx.bookmarked(add)) {
            ctx.toggleBookmark(add);
            say("Watching " + name(add));
        }
        if (cfg.bookmarks.isEmpty()) {
            ui.text("Nothing yet: type a product above.", r.x(), r.y() + 42, t.textFaint);
            return;
        }
        int[] colW = {0, 64, 64, 60, 70, 70, 150};
        String[] head = {"Product", "Insta-buy", "Insta-sell", "Margin", "Bought/h", "Sold/h", ""};
        int fixed = 0;
        for (int i = 1; i < colW.length; i++) {
            fixed += colW[i];
        }
        colW[0] = r.w() - 10 - fixed;
        int y = r.y() + 42;
        int x = r.x();
        for (int i = 0; i < head.length; i++) {
            if (i == 0) {
                ui.text(head[i], x + 4, y, t.textFaint);
            } else if (!head[i].isEmpty()) {
                ui.textRight(head[i], x + colW[i] - 4, y, t.textFaint);
            }
            x += colW[i];
        }
        Rect area = new Rect(r.x(), y + 13, r.w(), r.bottom() - y - 13);
        int rowH = 20;
        List<String> list = List.copyOf(cfg.bookmarks);
        int off = ui.beginScroll("watchlist", area, list.size() * rowH);
        int ry = area.y() - off;
        double tax = cfg.taxPercent / 100.0;
        String remove = null;
        for (String id : list) {
            Rect row = new Rect(area.x(), ry, area.w() - 10, rowH - 2);
            if (row.bottom() >= area.y() && row.y() <= area.bottom()) {
                if (ui.hovered(row)) {
                    ui.panel(row, t.surfaceHover, 0);
                }
                Book.Product p = ctx.client.book.get(id);
                x = row.x();
                ui.text(ui.fit(name(id), colW[0] - 8), x + 4, ry + 5, t.text);
                x += colW[0];
                Double ask = p == null ? null : p.bestAsk();
                Double bid = p == null ? null : p.bestBid();
                String margin = "-";
                int mc = t.textDim;
                if (ask != null && bid != null && bid > 0) {
                    // Buy order a tick over the best bid, sell offer a tick under the best ask, tax on the sale.
                    double buyAt = bid + 0.1;
                    double net = (ask - 0.1) * (1 - tax) - buyAt;
                    margin = Format.pct(net / buyAt);
                    mc = net > 0 ? t.positive : t.negative;
                }
                String[] cells = {ask == null ? "-" : Format.price(ask), bid == null ? "-" : Format.price(bid), margin,
                        p == null ? "-" : Format.coins(p.buysPerHour()), p == null ? "-" : Format.coins(p.sellsPerHour())};
                for (int i = 0; i < cells.length; i++) {
                    ui.textRight(cells[i], x + colW[i + 1] - 4, ry + 5, i == 2 ? mc : t.textDim);
                    x += colW[i + 1];
                }
                int ax = x + 4;
                if (ui.button("wlOpen:" + id, new Rect(ax, ry + 1, 44, 15), "Open", Ui.Style.SECONDARY)) {
                    ctx.openProduct(id);
                    say("Opening " + name(id) + " in the Bazaar");
                }
                if (ui.button("wlAlert:" + id, new Rect(ax + 48, ry + 1, 44, 15), "Alert", Ui.Style.SECONDARY)) {
                    alertProduct = id;
                    ui.setText("alPrice", ask == null ? "" : Format.price(ask).replace(",", ""));
                    page = Page.ALERTS;
                }
                if (ui.button("wlDel:" + id, new Rect(ax + 96, ry + 1, 44, 15), "Remove", Ui.Style.GHOST)) {
                    remove = id;
                }
            }
            ry += rowH;
        }
        ui.endScroll("watchlist", area, list.size() * rowH);
        if (remove != null) {
            ctx.toggleBookmark(remove);
            say("Stopped watching " + name(remove));
        }
    }

    // --- price alerts ---------------------------------------------------------------------------------------------

    static final List<String> ALERT_SIDES = List.of("Instant buy price", "Instant sell price");
    static final List<String> ALERT_DIRS = List.of("falls to", "rises to");
    /** The product picked in the new-alert form. */
    String alertProduct;
    String alertSide = ALERT_SIDES.get(0);
    String alertDir = ALERT_DIRS.get(0);
    boolean alertRepeat;

    private void drawAlerts(Rect r, long now) {
        Theme t = ui.t;
        var cfg = ctx.config;
        int y = r.y();
        y = heading(r, y, "NEW ALERT");
        ui.text("Product", r.x(), y + 4, t.textDim);
        if (alertProduct == null) {
            ui.clip(new Rect(r.x(), y, r.w(), 18));
            String pick = productPicker("alProd", new Rect(r.x() + 80, y, 180, 16));
            ui.unclip();
            if (pick != null) {
                alertProduct = pick;
                Book.Product p = ctx.client.book.get(pick);
                if (p != null && p.bestAsk() != null) {
                    ui.setText("alPrice", Format.price(p.bestAsk()).replace(",", ""));
                }
            }
        } else {
            ui.text(name(alertProduct), r.x() + 80, y + 4, t.text);
            if (ui.button("alChange", new Rect(r.x() + 86 + ui.width(name(alertProduct)), y, 54, 16), "Change", Ui.Style.GHOST)) {
                alertProduct = null;
            }
        }
        y += 22;
        ui.text("When the", r.x(), y + 4, t.textDim);
        alertSide = ui.cycle("alSide", new Rect(r.x() + 80, y, 130, 16), alertSide, ALERT_SIDES);
        alertDir = ui.cycle("alDir", new Rect(r.x() + 216, y, 70, 16), alertDir, ALERT_DIRS);
        String priceText = ui.textField("alPrice", new Rect(r.x() + 292, y, 80, 16), "price");
        ui.text("coins", r.x() + 376, y + 4, t.textFaint);
        y += 22;
        alertRepeat = ui.toggle("alRepeat", new Rect(r.x() + 80, y, 60, 16), alertRepeat);
        ui.text("Repeat", r.x(), y + 4, t.textDim);
        ui.text("fires again after the price has moved away and come back", r.x() + 146, y + 4, t.textFaint);
        y += 22;
        Book.Product cur = alertProduct == null ? null : ctx.client.book.get(alertProduct);
        if (cur != null) {
            ui.text("Now: instant buy " + (cur.bestAsk() == null ? "-" : Format.price(cur.bestAsk())) + " · instant sell "
                    + (cur.bestBid() == null ? "-" : Format.price(cur.bestBid())), r.x() + 80, y, t.textFaint);
            y += 13;
        }
        Double price = Format.parseCoins(priceText);
        if (ui.button("alAdd", new Rect(r.x() + 80, y, 80, 18), "Add alert", Ui.Style.PRIMARY)) {
            if (alertProduct == null) {
                say("Pick a product first.");
            } else if (price == null || price <= 0) {
                say("Type a price.");
            } else {
                cfg.alerts.add(new dev.skybz.client.config.ClientConfig.PriceAlert(alertProduct, ALERT_SIDES.indexOf(alertSide) == 0 ? "buy" : "sell",
                        ALERT_DIRS.indexOf(alertDir) == 1, price, alertRepeat));
                ctx.save();
                say("Alert set: " + name(alertProduct) + " " + alertSide.toLowerCase(Locale.ROOT) + " " + alertDir + " " + Format.price(price));
            }
        }
        y += 28;

        // Two lists: the alerts, and what fired (the inbox).
        int half = (r.w() - 18) / 2;
        Rect left = new Rect(r.x(), y, half, r.bottom() - y);
        Rect right = new Rect(r.x() + half + 18, y, r.w() - half - 18, r.bottom() - y);
        int ly = heading(left, left.y(), "ALERTS (" + cfg.alerts.size() + ")");
        Rect la = new Rect(left.x(), ly, left.w(), left.bottom() - ly);
        int rowH = 20;
        int off = ui.beginScroll("alerts", la, cfg.alerts.size() * rowH);
        int ay = la.y() - off;
        dev.skybz.client.config.ClientConfig.PriceAlert drop = null;
        for (var a : List.copyOf(cfg.alerts)) {
            Book.Product p = ctx.client.book.get(a.productId);
            Double now0 = dev.skybz.client.bazaar.PriceAlerts.watched(a, p);
            String text = name(a.productId) + ": " + ("buy".equals(a.side) ? "insta-buy " : "insta-sell ") + (a.above ? "≥ " : "≤ ") + Format.price(a.price)
                    + (a.repeat ? " (repeat)" : "") + (now0 == null ? "" : " · now " + Format.price(now0));
            ui.textFit(text, la.x(), ay + 5, la.w() - 112, a.done ? t.textFaint : t.text);
            if (a.done && ui.button("alRearm:" + System.identityHashCode(a), new Rect(la.right() - 106, ay + 1, 50, 15), "Re-arm", Ui.Style.SECONDARY)) {
                a.done = false;
                ctx.save();
            }
            if (ui.button("alDel:" + System.identityHashCode(a), new Rect(la.right() - 54, ay + 1, 46, 15), "Delete", Ui.Style.GHOST)) {
                drop = a;
            }
            ay += rowH;
        }
        ui.endScroll("alerts", la, cfg.alerts.size() * rowH);
        if (drop != null) {
            cfg.alerts.remove(drop);
            ctx.save();
        }
        if (cfg.alerts.isEmpty()) {
            ui.text("None set.", la.x(), la.y() + 4, t.textFaint);
        }

        var inbox = ctx.alerts.inbox();
        int ry = heading(right, right.y(), "FIRED (" + inbox.size() + ")");
        if (!inbox.isEmpty() && ui.button("alClear", new Rect(right.right() - 60, right.y() - 3, 60, 14), "Clear all", Ui.Style.GHOST)) {
            ctx.alerts.clearInbox();
        }
        Rect ra = new Rect(right.x(), ry, right.w(), right.bottom() - ry);
        int fh = 24;
        int roff = ui.beginScroll("alertInbox", ra, inbox.size() * fh);
        int fy = ra.y() - roff;
        for (var f : inbox) {
            ui.textFit(f.text(), ra.x(), fy + 2, ra.w() - 60, t.text);
            ui.text(Format.ago(f.at(), now), ra.x(), fy + 12, t.textFaint);
            if (ui.button("alOpen:" + System.identityHashCode(f), new Rect(ra.right() - 56, fy + 3, 48, 15), "Open", Ui.Style.SECONDARY)) {
                ctx.openProduct(f.productId());
                ctx.alerts.dismiss(f);
            }
            fy += fh;
        }
        ui.endScroll("alertInbox", ra, inbox.size() * fh);
        if (inbox.isEmpty()) {
            ui.text("Nothing has fired yet.", ra.x(), ra.y() + 4, t.textFaint);
        }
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
            new Field("dailyBuyCap", "Most placed per day", Kind.COINS, "Buy orders and sell offers, re-bids and re-lists too; Hypixel's limit is 15B"),
            new Field("sellReserveShare", "Kept for selling %", Kind.PCT, "Of the daily cap: buying stops there so what was bought can be listed"),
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
            new Field("maxReprices", "Max re-bids per order", Kind.INT, "Buy orders only (each counts against the daily limit); 0: no cap"),
            new Field("rebidMarginShare", "Re-bid margin kept %", Kind.PCT, "Of the opening margin; stops bidding wars (0: off)"),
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
