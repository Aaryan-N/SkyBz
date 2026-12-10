package dev.skybz.client.ui;

import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import java.util.List;
import java.util.Locale;

/**
 * The SkyBz window (Right Control): Overview with the controls and kill switch, Orders, Flips, Activity and Settings.
 * Immediate-mode over {@link Ui}; reads only the backend client's latest snapshot, so drawing never waits on the
 * network. Commands go through the client and report back as a status line.
 */
public final class SkyBzUi {
    public enum Page {
        OVERVIEW("Overview"),
        ORDERS("Orders"),
        FLIPS("Flips"),
        ACTIVITY("Activity"),
        EXECUTOR("Executor"),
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
    boolean confirmKill;
    /** Asking before AUTO mode or going live. */
    public String confirmExec;
    /** Result of the last command, shown in the footer. */
    volatile String message;
    volatile long messageAt;
    private boolean settingsLoaded;

    public SkyBzUi(ClientContext ctx) {
        this.ctx = ctx;
    }

    public void open(String pageName) {
        if (pageName != null) {
            for (Page p : Page.values()) {
                if (p.name().equalsIgnoreCase(pageName)) {
                    page = p;
                }
            }
        }
        confirmKill = false;
        confirmExec = null;
        settingsLoaded = false;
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
        int w = Math.min(560, c.width() - 16);
        int h = Math.min(330, c.height() - 16);
        Rect win = new Rect((c.width() - w) / 2, (c.height() - h) / 2, w, h);
        ui.panel(win, t.surface, t.border);

        // Header: name, connection and mode.
        Rect head = win.row(0, 20);
        ui.text("SkyBz", head.x() + 8, head.y() + 6, t.accent);
        int x = head.x() + 8 + ui.width("SkyBz") + 8;
        ui.text("/ " + page.label, x, head.y() + 6, t.textDim);
        int right = head.right() - 8;
        Api.Orders o = ctx.client.orders;
        if (o != null) {
            Api.Control ctl = o.manager().control();
            String paper = ctl.dryRun() ? "PAPER" : "LIVE";
            right -= ui.badgeWidth(paper);
            ui.badge(right, head.y() + 5, paper, ctl.dryRun() ? t.warning : t.negative);
            right -= 4;
            String mode = ctl.label();
            right -= ui.badgeWidth(mode);
            ui.badge(right, head.y() + 5, mode, ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) ? t.warning
                    : t.textDim);
            right -= 4;
        }
        var exec = ctx.executor;
        if (exec != null && exec.mode() != dev.skybz.client.exec.BazaarExecutor.Mode.OFF) {
            String e = "EXEC " + exec.mode();
            right -= ui.badgeWidth(e);
            ui.badge(right, head.y() + 5, e, exec.mode() == dev.skybz.client.exec.BazaarExecutor.Mode.AUTO ? t.negative : t.warning);
            right -= 4;
        }
        String conn = connLabel();
        right -= ui.badgeWidth(conn);
        ui.badge(right, head.y() + 5, conn, ctx.client.status == BackendClient.Status.ONLINE ? t.positive : t.negative);
        ui.hline(win.x(), win.right(), head.bottom(), t.border);

        // Sidebar.
        Rect side = new Rect(win.x(), head.bottom() + 1, 78, win.h() - 21 - 14);
        int y = side.y() + 6;
        for (Page p : Page.values()) {
            Rect r = new Rect(side.x() + 4, y, side.w() - 8, 16);
            boolean sel = p == page;
            if (sel) {
                ui.panel(r, Theme.alpha(t.accent, 0.18f), t.accentDim);
            } else if (ui.hovered(r)) {
                ui.panel(r, t.surfaceHover, 0);
            }
            ui.text(p.label, r.x() + 6, r.y() + 4, sel ? t.text : t.textDim);
            if (p == Page.ORDERS && o != null && !o.manager().open().isEmpty()) {
                ui.textRight(String.valueOf(o.manager().open().size()), r.right() - 5, r.y() + 4, t.accent);
            }
            if (ui.clicked(r) && !confirmKill) {
                page = p;
                settingsLoaded = false;
            }
            y += 18;
        }
        c.fill(side.right(), side.y(), side.right() + 1, side.bottom(), t.border);

        // Footer: last command result, else data age.
        Rect foot = new Rect(win.x(), win.bottom() - 14, win.w(), 14);
        ui.hline(win.x(), win.right(), foot.y(), t.border);
        String m = message;
        String left = m != null && now - messageAt < 8000 ? m : footerText(now);
        ui.text(ui.fit(left, foot.w() - 16), foot.x() + 8, foot.y() + 4, t.textDim);

        Rect body = new Rect(side.right() + 1, side.y(), win.right() - side.right() - 1, foot.y() - side.y()).inset(8, 6);
        if (confirmKill) {
            drawKillConfirm(body);
            return;
        }
        String problem = problem();
        if (problem != null && page != Page.SETTINGS) {
            drawProblem(body, problem);
            return;
        }
        switch (page) {
            case OVERVIEW -> drawOverview(body, now);
            case ORDERS -> drawOrders(body, now);
            case FLIPS -> drawFlips(body);
            case ACTIVITY -> drawActivity(body, now);
            case EXECUTOR -> drawExecutor(body, now);
            case SETTINGS -> drawSettings(body);
        }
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
        return "backend " + hl.status() + " · " + market + " · updated " + Format.ago(ctx.client.lastOk, now);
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
        Rect banner = r.row(0, 24);
        ui.panel(banner, ctl.killed() ? Theme.alpha(t.negative, 0.15f) : t.surfaceRaised, ctl.killed() ? t.negative : t.border);
        String state = ctl.killed() ? "KILL SWITCH ON" : switch (ctl.mode()) {
            case "running" -> "Running";
            case "paused" -> "Paused: selling only";
            default -> "Stopped";
        };
        ui.dot(banner.x() + 6, banner.y() + 9, ctl.killed() ? t.negative : ctl.running() ? t.positive : t.warning);
        ui.text(ui.fit(state + (ctl.killed() && ctl.killReason() != null ? ": " + ctl.killReason() : ""), banner.w() - 220), banner.x() + 15,
                banner.y() + 8, t.text);
        int bx = banner.right() - 4;
        bx -= 54;
        if (ui.button("kill", new Rect(bx, banner.y() + 4, 54, 16), "Kill", Ui.Style.DANGER) && !ctl.killed()) {
            confirmKill = true;
        }
        if (ctl.killed()) {
            bx -= 84;
            if (ui.button("reset", new Rect(bx, banner.y() + 4, 80, 16), "Reset kill", Ui.Style.PRIMARY)) {
                command("resetKill", null);
            }
        } else {
            for (String[] b : new String[][] {{"stop", "Stop"}, {"pause", "Pause"}, {"start", "Start"}}) {
                bx -= 44;
                boolean current = b[0].equals(ctl.mode()) || b[0].equals("start") && ctl.running();
                Ui.Style style = b[0].equals("start") && !current ? Ui.Style.PRIMARY : Ui.Style.SECONDARY;
                if (ui.button(b[0], new Rect(bx, banner.y() + 4, 40, 16), b[1], style) && !current) {
                    command(b[0], null);
                }
            }
        }

        // Tiles.
        Rect[] tiles = r.row(30, 34).columns(4, 6);
        double gain = p.equity() - p.startedWith();
        Api.Window day = window("day");
        tile(tiles[0], "Equity", Format.coins(p.equity()), Format.signed(gain) + " since start", t.signed(gain));
        tile(tiles[1], "Purse", Format.coins(p.purse()), Format.coins(p.locked()) + " in buy orders", t.textDim);
        tile(tiles[2], "Committed", Format.coins(m.committed()), "of " + Format.coins(m.risk().budgetCap()), t.textDim);
        tile(tiles[3], "Today", day == null ? "-" : Format.signed(day.profit()), day == null ? "" : day.flips() + " flips sold",
                day == null ? t.textDim : t.signed(day.profit()));

        int y = r.y() + 72;
        ui.text("Open flips (" + m.open().size() + ", " + m.slotsUsed() + "/" + m.slots() + " slots)", r.x(), y, t.textDim);
        y += 12;
        drawFlipRows(new Rect(r.x(), y, r.w(), r.bottom() - y), m.open(), "ovOpen", false, now);
    }

    private void tile(Rect r, String k, String v, String sub, int subColor) {
        Theme t = ui.t;
        ui.card(r);
        ui.text(k.toUpperCase(Locale.ROOT), r.x() + 5, r.y() + 4, t.textFaint);
        ui.text(ui.fit(v, r.w() - 10), r.x() + 5, r.y() + 14, t.text);
        ui.text(ui.fit(sub, r.w() - 10), r.x() + 5, r.y() + 24, subColor);
    }

    private Api.Window window(String key) {
        Api.Profit pr = ctx.client.profit;
        return pr == null || pr.windows() == null ? null : pr.windows().get(key);
    }

    private void drawKillConfirm(Rect r) {
        Theme t = ui.t;
        Rect box = new Rect(r.x() + (r.w() - 260) / 2, r.y() + 20, 260, 80);
        ui.panel(box, Theme.alpha(t.negative, 0.12f), t.negative);
        ui.text("Kill switch", box.x() + 8, box.y() + 8, t.negative);
        int y = box.y() + 22;
        for (String line : ui.wrap("Cancels every open order, claims what filled, and blocks all trading until reset.", box.w() - 16)) {
            ui.text(line, box.x() + 8, y, t.text);
            y += 10;
        }
        if (ui.button("killNo", new Rect(box.right() - 160, box.bottom() - 22, 60, 16), "Cancel", Ui.Style.SECONDARY)) {
            confirmKill = false;
        }
        if (ui.button("killYes", new Rect(box.right() - 96, box.bottom() - 22, 88, 16), "Kill everything", Ui.Style.DANGER)) {
            confirmKill = false;
            command("kill", "kill switch from Minecraft");
        }
    }

    // --- orders ---------------------------------------------------------------------------------------------------

    private void drawOrders(Rect r, long now) {
        Api.Manager m = ctx.client.orders.manager();
        ui.text(m.open().size() + " open flips · " + m.slotsUsed() + "/" + m.slots() + " slots · " + Format.coins(m.committed()) + " committed",
                r.x(), r.y(), ui.t.textDim);
        drawFlipRows(new Rect(r.x(), r.y() + 12, r.w(), r.h() - 12), m.open(), "orders", true, now);
    }

    /** One row per open flip: product, state, buy and sell progress; with Stop buying when {@code actions}. */
    private void drawFlipRows(Rect r, List<Api.OpenFlip> list, String id, boolean actions, long now) {
        Theme t = ui.t;
        if (list.isEmpty()) {
            Api.Control ctl = ctx.client.orders.manager().control();
            ui.text(ctl.running() ? "None yet: waiting for a flip that passes the rules." : "None. Press Start to begin paper trading.", r.x(),
                    r.y() + 4, t.textFaint);
            return;
        }
        int rowH = 22;
        int off = ui.beginScroll(id, r, list.size() * rowH);
        int y = r.y() - off;
        int nameW = Math.max(80, r.w() * 30 / 100);
        int col = (r.w() - nameW - (actions ? 70 : 8)) / 2;
        for (Api.OpenFlip f : list) {
            Rect row = new Rect(r.x(), y, r.w() - 8, rowH - 2);
            if (row.bottom() >= r.y() && row.y() <= r.bottom()) {
                if (ui.hovered(row)) {
                    ui.panel(row, t.surfaceHover, 0);
                }
                ui.text(ui.fit(Format.product(f.productId()), nameW - 6), row.x() + 3, row.y() + 2, t.text);
                String st = f.stopLoss() ? "stop-loss" : f.stopBuying() ? "buying stopped" : f.state();
                ui.text(st, row.x() + 3, row.y() + 11, f.stopLoss() ? t.negative : t.textFaint);
                int cx = row.x() + nameW;
                Api.Order b = f.buy();
                ui.text(ui.fit("Buy " + Format.price(b.price()) + "  " + b.filled() + "/" + b.amount(), col - 6), cx, row.y() + 2, t.textDim);
                ui.meter(new Rect(cx, row.y() + 13, col - 10, 3), b.amount() == 0 ? 0 : b.filled() / (double) b.amount(), t.accent);
                cx += col;
                Api.Order s = f.liveSell();
                String sellText = s != null ? "Sell " + Format.price(s.price()) + "  " + f.sold() + "/" + f.boughtItems()
                        : f.boughtItems() > 0 ? "Sold " + f.sold() + "/" + f.boughtItems() : "Sell -";
                ui.text(ui.fit(sellText, col - 6), cx, row.y() + 2, t.textDim);
                ui.meter(new Rect(cx, row.y() + 13, col - 10, 3), f.boughtItems() == 0 ? 0 : f.sold() / (double) f.boughtItems(), t.positive);
                if (actions && "buying".equals(f.state()) && !f.stopBuying()) {
                    if (ui.button("stop:" + f.id(), new Rect(row.right() - 64, row.y() + 2, 62, 15), "Stop buying", Ui.Style.SECONDARY)) {
                        say("Stopping " + Format.product(f.productId()) + "...");
                        ctx.client.cancelFlip(f.id(), Format.product(f.productId())).thenAccept(this::say);
                    }
                }
                if (ui.hovered(row) && !(actions && ui.hovered(new Rect(row.right() - 64, row.y(), 64, rowH)))) {
                    ui.tooltip(List.of(Format.product(f.productId()), "Open for " + Format.duration(now - f.openedAt()),
                            "Expected profit " + Format.signed(f.expectedProfit()),
                            f.boughtItems() > 0 ? "Average cost " + Format.price(f.avgCost()) : "Nothing bought yet",
                            f.soldItems() > 0 ? "Realized so far " + Format.signed(f.realized()) : "Nothing sold yet"));
                }
            }
            y += rowH;
        }
        ui.endScroll(id, r, list.size() * rowH);
    }

    // --- flips ----------------------------------------------------------------------------------------------------

    private void drawFlips(Rect r) {
        Theme t = ui.t;
        Api.Flips fl = ctx.client.flips;
        if (fl == null || fl.flips() == null) {
            ui.text("Loading flips...", r.x(), r.y() + 4, t.textFaint);
            return;
        }
        List<Api.Candidate> list = fl.flips();
        java.util.Set<String> trading = new java.util.HashSet<>();
        ctx.client.orders.manager().open().forEach(f -> trading.add(f.productId()));
        int[] colW = {0, 52, 52, 40, 52, 30};
        String[] head = {"Product", "Buy at", "Sell at", "Margin", "Profit/h", "Risk"};
        int fixed = 0;
        for (int i = 1; i < colW.length; i++) {
            fixed += colW[i];
        }
        colW[0] = r.w() - 8 - fixed;
        int x = r.x();
        for (int i = 0; i < head.length; i++) {
            if (i == 0) {
                ui.text(head[i], x + 2, r.y(), t.textFaint);
            } else {
                ui.textRight(head[i], x + colW[i] - 2, r.y(), t.textFaint);
            }
            x += colW[i];
        }
        Rect area = new Rect(r.x(), r.y() + 12, r.w(), r.h() - 12);
        int rowH = 12;
        int off = ui.beginScroll("flips", area, list.size() * rowH);
        int y = area.y() - off;
        for (Api.Candidate f : list) {
            Rect row = new Rect(area.x(), y, area.w() - 8, rowH);
            if (row.bottom() >= area.y() && row.y() <= area.bottom()) {
                if (ui.hovered(row)) {
                    ui.panel(row, t.surfaceHover, 0);
                    ui.tooltip(List.of(Format.product(f.productId()), f.quantity() + " items, " + Format.coins(f.capital()) + " in",
                            "Cycle " + String.format(Locale.ROOT, "%.2fh", f.cycleHours()) + ", " + Format.signed(f.profitPerCycle()) + " per cycle",
                            f.flags() == null || f.flags().isEmpty() ? "No warnings" : "Flags: " + String.join(", ",
                                    f.flags().stream().map(Api.Flag::kind).toList())));
                }
                x = row.x();
                String name = Format.product(f.productId()) + (trading.contains(f.productId()) ? " *" : "");
                ui.text(ui.fit(name, colW[0] - 4), x + 2, y + 2, trading.contains(f.productId()) ? t.accent : t.text);
                x += colW[0];
                String[] cells = {Format.coins(f.buyAt()), Format.coins(f.sellAt()), Format.pct(f.margin()), Format.coins(f.profitPerHour()),
                        Math.round(f.risk() * 100) + "%"};
                for (int i = 0; i < cells.length; i++) {
                    int color = i == 4 ? t.risk(f.risk()) : t.textDim;
                    ui.textRight(cells[i], x + colW[i + 1] - 2, y + 2, color);
                    x += colW[i + 1];
                }
            }
            y += rowH;
        }
        ui.endScroll("flips", area, list.size() * rowH);
    }

    // --- activity -------------------------------------------------------------------------------------------------

    private void drawActivity(Rect r, long now) {
        Theme t = ui.t;
        List<Api.Notice> list = ctx.client.notices;
        if (list.isEmpty()) {
            ui.text("Nothing yet. Openings, fills, sales and control changes appear here.", r.x(), r.y() + 4, t.textFaint);
            return;
        }
        int rowH = 11;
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
                String when = Format.ago(n.at(), now);
                ui.text(when, r.x(), y, t.textFaint);
                ui.textFit(n.message() == null ? n.kind() : n.message(), r.x() + 52, y, r.w() - 60, color);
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
        int y = r.y();
        int labelW = 92;

        // Mode.
        ui.text("Executor", r.x(), y + 5, t.textDim);
        int bx = r.x() + labelW;
        for (var m : dev.skybz.client.exec.BazaarExecutor.Mode.values()) {
            String label = m.name().charAt(0) + m.name().substring(1).toLowerCase(java.util.Locale.ROOT);
            Ui.Style style = x.mode() == m ? (m == dev.skybz.client.exec.BazaarExecutor.Mode.AUTO ? Ui.Style.DANGER : Ui.Style.PRIMARY) : Ui.Style.SECONDARY;
            if (ui.button("mode" + m, new Rect(bx, y, 54, 16), label, style) && x.mode() != m) {
                if (m == dev.skybz.client.exec.BazaarExecutor.Mode.AUTO) {
                    confirmExec = "auto";
                } else {
                    x.setMode(m);
                    confirmExec = null;
                    say("Executor " + m);
                }
            }
            bx += 58;
        }
        ui.text(ui.fit(x.activity(), r.right() - bx - 4), bx + 4, y + 5, t.textFaint);
        y += 20;
        ui.text(ui.fit("Off: does nothing. Assist: opens and fills in the menus; you click every final confirm. Auto: clicks it too.",
                r.w()), r.x(), y + 2, t.textFaint);
        y += 14;

        // What it sees.
        y = row(r, y, "In SkyBlock", x.skyblock ? "yes" : "no", x.skyblock ? t.positive : t.negative);
        y = row(r, y, "Cookie Buff", x.cookie == null ? "can't read the tab list" : x.cookie ? "active" : "not active",
                Boolean.TRUE.equals(x.cookie) ? t.positive : Boolean.FALSE.equals(x.cookie) ? t.negative : t.textDim);
        y = row(r, y, "Purse", x.purse == null ? "not shown in the sidebar" : Format.coins(x.purse), t.text);
        String linkError = ctx.link == null ? null : ctx.link.lastError;
        String backend = st == null ? "not reachable" + (linkError == null ? "" : ": " + linkError)
                : Boolean.TRUE.equals(st.live()) ? "LIVE (" + (st.queued() == null ? 0 : st.queued()) + " queued)" : "paper: sends nothing to the executor";
        y = row(r, y, "Backend", backend, st != null && Boolean.TRUE.equals(st.live()) ? t.negative : t.textDim);
        if (st != null && st.fault() != null) {
            ui.text("Fault", r.x(), y + 3, t.negative);
            ui.textFit(st.fault(), r.x() + labelW, y + 3, r.w() - labelW - 74, t.negative);
            if (ui.button("resume", new Rect(r.right() - 70, y, 70, 14), "Resume", Ui.Style.SECONDARY)) {
                say("Clearing the fault...");
                ctx.client.control("resumeExecutor", null, null).thenAccept(this::say);
            }
            y += 18;
        }
        y += 4;
        ui.hline(r.x(), r.right(), y - 2, t.border);
        y += 4;

        // Your limits.
        ui.text("Your limits (checked in game before every click; the backend can't raise them)", r.x(), y, t.textDim);
        y += 14;
        String max = ui.cycle("maxOrder", new Rect(r.x() + labelW, y, 100, 14), Format.coins(cfg.execMaxOrderCoins), coinChoices(MAX_ORDER, cfg.execMaxOrderCoins));
        ui.text("Most per order", r.x(), y + 3, t.textDim);
        y += 18;
        String reserve = ui.cycle("reserve", new Rect(r.x() + labelW, y, 100, 14), Format.coins(cfg.execPurseReserve), coinChoices(RESERVE, cfg.execPurseReserve));
        ui.text("Purse reserve", r.x(), y + 3, t.textDim);
        y += 18;
        // Only a choice the player made changes the limit (the label is rounded).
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
        boolean rec = ui.toggle("record", new Rect(r.x() + labelW, y, 60, 14), x.journal().recording());
        ui.text("Record menus", r.x(), y + 3, t.textDim);
        ui.text("to config/skybz/menus.log, for checking Hypixel's wording", r.x() + labelW + 66, y + 3, t.textFaint);
        if (rec != x.journal().recording()) {
            x.journal().setRecording(rec);
        }
        y += 22;
        ui.hline(r.x(), r.right(), y - 4, t.border);

        // Live trading.
        Api.Orders o = ctx.client.orders;
        boolean live = o != null && !o.manager().control().dryRun();
        ui.text("Trading", r.x(), y + 5, t.textDim);
        if (ui.button("live", new Rect(r.x() + labelW, y, 100, 16), live ? "Back to paper" : "Go live...", live ? Ui.Style.SECONDARY : Ui.Style.DANGER)) {
            if (live) {
                say("Switching to paper...");
                ctx.client.control("dryRun", null, true).thenAccept(this::say);
            } else {
                confirmExec = "live";
            }
        }
        ui.textFit(live ? "Real coins. Stop the order manager and let open flips finish before switching back."
                : "Needs: SkyBz stopped, no open flips, executor in Assist or Auto, in SkyBlock.", r.x() + labelW + 106, y + 5, r.w() - labelW - 110, t.textFaint);
        y += 22;

        if (confirmExec != null) {
            Rect box = new Rect(r.x(), Math.min(y, r.bottom() - 50), r.w(), 46);
            ui.panel(box, t.surfaceRaised, t.negative);
            String what = confirmExec.equals("auto")
                    ? "AUTO clicks the final confirm itself, with real coins. Hypixel counts this as macroing: ban or wipe risk."
                    : "LIVE trading spends real coins, starting with the conservative live limits (10M budget, 3 orders).";
            ui.textFit(what, box.x() + 8, box.y() + 7, box.w() - 16, t.text);
            if (ui.button("confirmExec", new Rect(box.x() + 8, box.y() + 24, 130, 16), confirmExec.equals("auto") ? "Turn on AUTO" : "Switch to LIVE", Ui.Style.DANGER)) {
                if (confirmExec.equals("auto")) {
                    x.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.AUTO);
                    say("Executor AUTO. F10 stops it.");
                } else {
                    say("Switching to live...");
                    ctx.client.control("dryRun", "switched from Minecraft", false).thenAccept(this::say);
                }
                confirmExec = null;
            }
            if (ui.button("cancelExec", new Rect(box.x() + 144, box.y() + 24, 70, 16), "Cancel", Ui.Style.SECONDARY)) {
                confirmExec = null;
            }
        }
    }

    private int row(Rect r, int y, String label, String value, int color) {
        ui.text(label, r.x(), y + 3, ui.t.textDim);
        ui.textFit(value, r.x() + 92, y + 3, r.w() - 96, color);
        return y + 14;
    }

    private static List<String> coinChoices(List<Double> base, double current) {
        java.util.TreeSet<Double> v = new java.util.TreeSet<>(base);
        v.add(current);
        return v.stream().map(Format::coins).toList();
    }

    static final List<Double> MAX_ORDER = List.of(1e6, 2e6, 5e6, 10e6, 25e6, 50e6);
    static final List<Double> RESERVE = List.of(0.0, 1e6, 5e6, 10e6, 25e6);

    // --- settings -------------------------------------------------------------------------------------------------

    private void drawSettings(Rect r) {
        Theme t = ui.t;
        var cfg = ctx.config;
        if (!settingsLoaded) {
            ui.setText("url", cfg.backendUrl);
            ui.setText("token", "");
            ui.setText("operator", cfg.operator);
            settingsLoaded = true;
        }
        int y = r.y();
        int labelW = 92;
        int fieldW = Math.min(240, r.w() - labelW - 4);
        ui.text("Backend address", r.x(), y + 5, t.textDim);
        ui.textField("url", new Rect(r.x() + labelW, y, fieldW, 16), ClientConfig_DEFAULT);
        y += 20;
        ui.text("Admin token", r.x(), y + 5, t.textDim);
        ui.textField("token", new Rect(r.x() + labelW, y, fieldW, 16), cfg.token.isEmpty() ? "paste ADMIN_TOKEN" : "set (type to replace)", 200);
        y += 20;
        ui.text("Audit name", r.x(), y + 5, t.textDim);
        ui.textField("operator", new Rect(r.x() + labelW, y, fieldW, 16), "your player name");
        y += 20;
        if (ui.button("saveConn", new Rect(r.x() + labelW, y, 70, 16), "Save", Ui.Style.PRIMARY) || ui.key(Ui.Key.ENTER)) {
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
        ui.text(ui.fit("The token is stored in config/skybz/credentials.json.", r.w() - labelW - 80), r.x() + labelW + 76, y + 5, t.textFaint);
        y += 26;
        ui.hline(r.x(), r.right(), y - 4, t.border);

        boolean hud = ui.toggle("hud", new Rect(r.x() + labelW, y, 60, 14), cfg.hudEnabled);
        ui.text("Overlay", r.x(), y + 3, t.textDim);
        y += 18;
        String corner = ui.cycle("corner", new Rect(r.x() + labelW, y, 100, 14), CORNERS.get(cfg.hudCorner), CORNERS);
        ui.text("Overlay corner", r.x(), y + 3, t.textDim);
        y += 18;
        String rows = ui.cycle("rows", new Rect(r.x() + labelW, y, 100, 14), String.valueOf(cfg.hudRows), ROWS);
        ui.text("Flips in overlay", r.x(), y + 3, t.textDim);
        y += 18;
        boolean toasts = ui.toggle("toasts", new Rect(r.x() + labelW, y, 60, 14), cfg.toasts);
        ui.text("Toasts", r.x(), y + 3, t.textDim);
        ui.text("sales, stop-losses, errors, kill switch", r.x() + labelW + 50, y + 3, t.textFaint);
        y += 18;
        boolean fills = ui.toggle("fills", new Rect(r.x() + labelW, y, 60, 14), cfg.toastFills);
        ui.text("Fill toasts", r.x(), y + 3, t.textDim);
        ui.text("also every opening and fill", r.x() + labelW + 50, y + 3, t.textFaint);
        y += 18;
        String theme = ui.cycle("theme", new Rect(r.x() + labelW, y, 100, 14), Theme.palette(cfg.theme).name(), Theme.names());
        ui.text("Theme", r.x(), y + 3, t.textDim);

        int cornerIdx = CORNERS.indexOf(corner);
        int rowCount = Integer.parseInt(rows);
        if (hud != cfg.hudEnabled || toasts != cfg.toasts || fills != cfg.toastFills || cornerIdx != cfg.hudCorner || rowCount != cfg.hudRows
                || !theme.equals(cfg.theme)) {
            cfg.hudEnabled = hud;
            cfg.toasts = toasts;
            cfg.toastFills = fills;
            cfg.hudCorner = Math.max(0, cornerIdx);
            cfg.hudRows = rowCount;
            cfg.theme = theme;
            ctx.save();
        }
    }

    private static final String ClientConfig_DEFAULT = dev.skybz.client.config.ClientConfig.DEFAULT_URL;
    static final List<String> CORNERS = List.of("Top left", "Top right", "Bottom left", "Bottom right");
    static final List<String> ROWS = List.of("0", "2", "4", "6", "8");
}
