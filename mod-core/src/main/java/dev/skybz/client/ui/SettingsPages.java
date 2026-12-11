package dev.skybz.client.ui;

import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.Hotkeys;
import dev.skybz.client.bazaar.Links;
import dev.skybz.client.config.ClientConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.DoubleConsumer;

/**
 * The window's settings pages, one job each: Limits &amp; pacing, Safety &amp; breaks, HUD, Bazaar menus, Alerts &amp;
 * chat and General. Switches and lists apply at once; numbers are typed (any value, not a preset) and saved with Apply
 * or Enter, then shown again as stored (out-of-range values are brought into range).
 */
final class SettingsPages {
    enum NumKind {
        INT,
        DEC,
        COINS
    }

    /** A typed number on the page this frame: its field id, kind, and where it is stored. */
    private record Num(String id, NumKind kind, DoubleConsumer set) {}

    private final SkyBzUi owner;
    private final ClientContext ctx;
    private final Ui ui;
    /** What each number field was last filled with from the settings (so edits can be told apart). */
    private final Map<String, String> synced = new HashMap<>();
    private final List<Num> nums = new ArrayList<>();
    private boolean connectionLoaded;

    SettingsPages(SkyBzUi owner) {
        this.owner = owner;
        this.ctx = owner.ctx;
        this.ui = owner.ui;
    }

    /** Opening a page shows the stored values again. */
    void reset() {
        synced.clear();
        connectionLoaded = false;
    }

    static String fmt(double v, NumKind k) {
        return switch (k) {
            case INT -> String.valueOf(Math.round(v));
            case DEC -> trim(v);
            case COINS -> Format.coins(v);
        };
    }

    static Double parse(String s, NumKind k) {
        String v = k == NumKind.COINS ? s.trim() : s.trim().replace(",", "");
        if (v.isEmpty()) {
            return null;
        }
        try {
            return switch (k) {
                case COINS -> Format.parseCoins(v);
                case INT -> {
                    double d = Double.parseDouble(v);
                    yield d == Math.rint(d) ? d : null;
                }
                case DEC -> Double.parseDouble(v);
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String trim(double d) {
        String s = String.format(Locale.ROOT, "%.3f", d);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    /** A typed number: any value, kept until Apply. */
    private void num(Form f, String id, String label, double value, NumKind kind, String unit, String hint, DoubleConsumer set) {
        String stored = fmt(value, kind);
        String was = synced.get(id);
        String now = ui.text(id);
        if (was == null || (!was.equals(stored) && now.equals(was))) {
            // First time on the page, or the value changed elsewhere (a key, a command) while not being edited.
            ui.setText(id, stored);
            synced.put(id, stored);
            now = stored;
        }
        int fieldW = kind == NumKind.COINS ? 96 : 72;
        int unitW = unit == null ? 0 : ui.width(unit) + 4;
        Rect r = f.row(label, hint, fieldW, unitW + 10);
        ui.textField(id, r, stored);
        if (unit != null) {
            ui.text(unit, r.right() + 4, r.y() + 4, ui.t.textFaint);
        }
        Double v = parse(now, kind);
        int mx = r.right() + unitW + 4;
        if (v == null) {
            ui.text("?", mx, r.y() + 4, ui.t.negative);
        } else if (!now.trim().equals(synced.get(id))) {
            ui.text("•", mx, r.y() + 4, ui.t.accent);
        }
        nums.add(new Num(id, kind, set));
    }

    private int dirty() {
        int n = 0;
        for (Num x : nums) {
            if (!ui.text(x.id()).trim().equals(synced.get(x.id()))) {
                n++;
            }
        }
        return n;
    }

    private void apply() {
        List<String> bad = new ArrayList<>();
        int changed = 0;
        for (Num x : nums) {
            String text = ui.text(x.id()).trim();
            if (text.equals(synced.get(x.id()))) {
                continue;
            }
            Double v = parse(text, x.kind());
            if (v == null) {
                bad.add(text.isEmpty() ? "(empty)" : text);
                continue;
            }
            x.set().accept(v);
            changed++;
        }
        ctx.config.normalized();
        ctx.save();
        synced.clear();
        if (!bad.isEmpty()) {
            owner.say("Saved " + changed + "; not numbers: " + String.join(", ", bad));
        } else {
            owner.say(changed == 0 ? "Nothing to save." : "Saved " + changed + " value" + (changed == 1 ? "" : "s")
                    + ". Values outside their range were brought into it.");
        }
    }

    /** Draws a settings page: its rows in a scroll region, and the Apply bar under them. */
    void draw(SkyBzUi.Page page, Rect body) {
        nums.clear();
        Rect bar = new Rect(body.x(), body.bottom() - 20, body.w(), 20);
        Rect area = new Rect(body.x(), body.y(), body.w(), body.h() - 28);
        String id = "set:" + page.name();
        int off = ui.beginScroll(id, area, 900);
        Form f = new Form(ui, area, area.y() - off, 170);
        switch (page) {
            case PACING -> pacing(f);
            case SAFETY -> safety(f);
            case HUD -> hud(f);
            case OVERLAYS -> overlays(f);
            case NOTIFICATIONS -> notifications(f);
            default -> general(f);
        }
        f.gap(8);
        ui.endScroll(id, area, f.height());
        drawBar(bar);
    }

    private void drawBar(Rect bar) {
        Theme t = ui.t;
        ui.hline(bar.x(), bar.right(), bar.y() - 5, t.border);
        if (nums.isEmpty()) {
            ui.text("Changes here apply at once.", bar.x(), bar.y() + 6, t.textFaint);
            return;
        }
        int d = dirty();
        boolean enter = ui.key(Ui.Key.ENTER);
        if (ui.button("applySet", new Rect(bar.x(), bar.y(), 70, 18), "Apply", d > 0 ? Ui.Style.PRIMARY : Ui.Style.SECONDARY) || (enter && d > 0)) {
            apply();
        }
        if (ui.button("revertSet", new Rect(bar.x() + 76, bar.y(), 70, 18), "Revert", Ui.Style.SECONDARY)) {
            synced.clear();
            owner.say("Showing the saved values.");
        }
        String msg = d > 0 ? d + " unsaved change" + (d == 1 ? "" : "s") + " (•). Apply or press Enter." : "Type any number, then Apply. Switches apply at once.";
        ui.textFit(msg, bar.x() + 156, bar.y() + 6, bar.w() - 156, d > 0 ? t.accent : t.textFaint);
    }

    // --- Limits & pacing ------------------------------------------------------------------------------------------

    /** Pace presets: click delay, its variance, command delay, its variance (ms). */
    static final String[] PRESETS = {"Quick", "Human", "Careful", "Slow"};
    static final int[][] PRESET_MS = {{400, 150, 2_000, 1_200}, {650, 250, 4_000, 2_500}, {1_000, 400, 8_000, 5_000}, {1_500, 600, 15_000, 8_000}};

    private void pacing(Form f) {
        ClientConfig c = ctx.config;
        Theme t = ui.t;
        f.section("YOUR LIMITS", "Checked in game before every click. The backend can never raise them.");
        num(f, "nMaxOrder", "Most per buy order", c.execMaxOrderCoins, NumKind.COINS, "coins", "Like 5m, 750k or 1.2b", v -> c.execMaxOrderCoins = v);
        num(f, "nReserve", "Purse reserve", c.execPurseReserve, NumKind.COINS, "coins", "Never place an order that leaves less than this",
                v -> c.execPurseReserve = v);
        num(f, "nPerHour", "Commands per hour", c.execMaxCommandsPerHour, NumKind.INT, null, "Each command is a few clicks (1 to 2000)",
                v -> c.execMaxCommandsPerHour = (int) v);
        num(f, "nFails", "Off after failures", c.execStopAfterFailures, NumKind.INT, "in a row", "0 never switches it off",
                v -> c.execStopAfterFailures = (int) v);

        f.section("CLICK PACING", "Every wait is the base plus or minus a fresh random amount, counted from the moment its menu appears "
                + "(a player reads the menu first). Presets fill all four at once.");
        Rect pr = f.row("Presets", null, f.width(), 0);
        int px = pr.x();
        for (int i = 0; i < PRESETS.length; i++) {
            int[] p = PRESET_MS[i];
            boolean on = c.execClickDelayMs == p[0] && c.execClickDelayVarianceMs == p[1] && c.execCommandDelayMs == p[2]
                    && c.execCommandDelayVarianceMs == p[3];
            String label = PRESETS[i] + " " + p[0] + "±" + p[1];
            int cw = ui.chipWidth(label, on);
            if (px + cw > f.x() + f.width()) {
                break;
            }
            if (ui.chip("preset" + i, new Rect(px, pr.y(), cw, 16), label, on)) {
                c.execClickDelayMs = p[0];
                c.execClickDelayVarianceMs = p[1];
                c.execCommandDelayMs = p[2];
                c.execCommandDelayVarianceMs = p[3];
                c.normalized();
                ctx.save();
                synced.clear();
                owner.say("Pacing: " + PRESETS[i]);
            }
            px += cw + 4;
        }
        num(f, "nClick", "Wait before a click", c.execClickDelayMs, NumKind.INT, "ms", "Base wait before every click, sign and command (0 to 5000)",
                v -> c.execClickDelayMs = (int) v);
        num(f, "nClickVar", "   plus or minus", c.execClickDelayVarianceMs, NumKind.INT, "ms", "Random each time; at most the wait itself",
                v -> c.execClickDelayVarianceMs = (int) v);
        num(f, "nCmd", "Between commands", c.execCommandDelayMs / 1000.0, NumKind.DEC, "s", "A pause like a player deciding what to do next",
                v -> c.execCommandDelayMs = (int) Math.round(v * 1000));
        num(f, "nCmdVar", "   plus or minus", c.execCommandDelayVarianceMs / 1000.0, NumKind.DEC, "s", "Random each time",
                v -> c.execCommandDelayVarianceMs = (int) Math.round(v * 1000));
        f.value("Now", "a click waits " + Math.max(0, c.execClickDelayMs - c.execClickDelayVarianceMs) + " to "
                + (c.execClickDelayMs + c.execClickDelayVarianceMs) + " ms; commands " + trim(Math.max(0, c.execCommandDelayMs - c.execCommandDelayVarianceMs) / 1000.0)
                + " to " + trim((c.execCommandDelayMs + c.execCommandDelayVarianceMs) / 1000.0) + " s apart", t.text);

        f.section("TIMEOUTS", null);
        num(f, "nStep", "Menu step timeout", c.execStepTimeoutSeconds, NumKind.INT, "s", "A step that takes longer ends the command (it always outlasts the click wait)",
                v -> c.execStepTimeoutSeconds = (int) v);
        num(f, "nAssist", "Assist waits for you", c.execAssistTimeoutSeconds, NumKind.INT, "s", "How long Assist holds a confirm screen for your click",
                v -> c.execAssistTimeoutSeconds = (int) v);
        boolean ping = f.toggle("assistSound", "Ping in Assist", c.execAssistSound, "A sound when a confirm screen waits for you");
        var x = ctx.executor;
        if (x != null) {
            boolean rec = f.toggle("record", "Record menus", x.journal().recording(), "Every menu and chat line to config/skybz/menus.log");
            if (rec != x.journal().recording()) {
                x.journal().setRecording(rec);
            }
        }

        f.section("INVENTORY AND STASH", "Cancelling or re-bidding a part-filled buy order claims what it bought into your inventory; what doesn't fit "
                + "goes to the stash. SkyBz lists those items at once, holds re-bids that would overflow, and picks the stash up when there is room.");
        boolean stash = f.toggle("pickupStash", "Pick up the stash", c.execPickupStash, "Sends /pickupstash between commands");
        num(f, "nStashSlots", "...when this many slots free", c.execStashMinFreeSlots, NumKind.INT, "slots", "1 to 36",
                v -> c.execStashMinFreeSlots = (int) v);
        if (ping != c.execAssistSound || stash != c.execPickupStash) {
            c.execAssistSound = ping;
            c.execPickupStash = stash;
            ctx.save();
        }
    }

    // --- Safety & breaks -------------------------------------------------------------------------------------------

    private void safety(Form f) {
        ClientConfig c = ctx.config;
        Theme t = ui.t;
        f.section("STAFF CHECKS", "The executor switches off at once, with an alarm, when one of these happens without your own key or mouse.");
        boolean rot = f.toggle("scRot", "Camera turned", c.staffCheckRotation, "Your view moved without the mouse");
        boolean blocks = f.toggle("scBlocks", "Block placed next to you", c.staffCheckBlocks, null);
        boolean cage = f.toggle("scCage", "Caged", c.staffCheckCage, "Blocks all around you");
        boolean hotbar = f.toggle("scHotbar", "Hotbar or menu changed", c.staffCheckHotbarMenu, "A slot change or a menu SkyBz did not open");
        boolean tp = f.toggle("scTp", "Teleported", c.staffCheckTeleport, "Reboot transfers and SkyBz's own warps don't count");
        var guard = ctx.guard;
        String last = guard == null ? null : guard.lastStaffCheck();
        f.value("Last seen", last == null ? "none this session" : last, last == null ? t.textFaint : t.negative);

        f.section("REST CYCLE", "Breaks like a player's: run for a while, log out, log back in, go to the island and switch the executor back on.");
        boolean rest = f.toggle("restOn", "Take breaks", c.restCycle, "Off by default");
        num(f, "nRun", "Run for", c.restFlipMinutes, NumKind.INT, "min", "10 to 1440", v -> c.restFlipMinutes = (long) v);
        num(f, "nRunVar", "   plus or minus", c.restFlipVarianceMinutes, NumKind.INT, "min", null, v -> c.restFlipVarianceMinutes = (long) v);
        num(f, "nBreak", "Break for", c.restBreakMinutes, NumKind.INT, "min", "5 to 1440", v -> c.restBreakMinutes = (long) v);
        num(f, "nBreakVar", "   plus or minus", c.restBreakVarianceMinutes, NumKind.INT, "min", null, v -> c.restBreakVarianceMinutes = (long) v);
        f.value("Now", guard == null ? "-" : guard.restStatus(System.currentTimeMillis()), t.text);
        if (rot != c.staffCheckRotation || blocks != c.staffCheckBlocks || cage != c.staffCheckCage || hotbar != c.staffCheckHotbarMenu
                || tp != c.staffCheckTeleport || rest != c.restCycle) {
            c.staffCheckRotation = rot;
            c.staffCheckBlocks = blocks;
            c.staffCheckCage = cage;
            c.staffCheckHotbarMenu = hotbar;
            c.staffCheckTeleport = tp;
            c.restCycle = rest;
            ctx.save();
        }
    }

    // --- HUD ---------------------------------------------------------------------------------------------------------

    static final List<String> LAYOUTS = List.of("Compact", "Normal", "Detailed", "Dock (full height)");
    static final List<String> CORNERS = List.of("Top left", "Top right", "Bottom left", "Bottom right");
    static final List<String> SIDES = List.of("Left side", "Right side");

    private void hud(Form f) {
        ClientConfig c = ctx.config;
        f.section("HUD", "The Dock fills one side of the screen from top to bottom: the account, every position, the executor, your inventory "
                + "and stash, your orders, the watchlist and recent activity. The smaller layouts sit in a corner.");
        boolean on = f.toggle("hud", "Show the HUD", c.hudEnabled, null);
        String layout = f.choice("hudLayout", "Layout", LAYOUTS.get(c.hudLayout), LAYOUTS, null);
        boolean dock = c.hudLayout == 3;
        String where;
        boolean split = c.hudDockSplit;
        boolean replace = c.hudReplaceScoreboard;
        if (dock) {
            split = f.toggle("hudSplit", "Both sides", c.hudDockSplit, "Account and positions on one side, everything else on the other");
            if (c.hudDockSplit) {
                replace = f.toggle("hudScoreboard", "Replace the scoreboard", c.hudReplaceScoreboard,
                        "Show its lines at the top of the other side and hide the game's; off: that side starts below it");
            }
            where = f.choice("hudSide", c.hudDockSplit ? "Account side" : "Side", SIDES.get(c.hudCorner == 1 || c.hudCorner == 3 ? 1 : 0), SIDES, null);
            num(f, "nDockW", "Width", c.hudDockWidth, NumKind.INT, "% of screen", "18 to 45", v -> c.hudDockWidth = (int) v);
        } else {
            where = f.choice("hudCorner", "Corner", CORNERS.get(c.hudCorner), CORNERS, null);
            num(f, "nOffX", "Move right", c.hudOffsetX, NumKind.INT, "px", "Negative moves it left", v -> c.hudOffsetX = (int) v);
            num(f, "nOffY", "Move down", c.hudOffsetY, NumKind.INT, "px", "Negative moves it up", v -> c.hudOffsetY = (int) v);
        }
        num(f, "nHudScale", "Scale", c.hudScale, NumKind.DEC, "x", "0.5 to 3", v -> c.hudScale = (float) v);
        num(f, "nHudOpacity", "Background opacity", c.hudOpacity, NumKind.INT, "%", "0 shows the game through it, 100 is solid; text stays readable",
                v -> c.hudOpacity = (int) v);
        num(f, "nRows", "Positions listed", c.hudRows, NumKind.INT, null, dock ? "The dock shows as many as fit, up to this (0 to 10)" : "0 hides them",
                v -> c.hudRows = (int) v);
        boolean offline = f.toggle("hudOffline", "Show while offline", c.hudWhenOffline, "A status line when the backend can't be reached");

        f.section("SECTIONS", null);
        boolean exec = f.toggle("hudExec", "Executor", c.hudShowExecutor, null);
        boolean inv = f.toggle("hudInv", "Inventory and stash", c.hudShowInventory, "Free slots, stash and items waiting to be listed");
        boolean watched = f.toggle("hudWatched", "Your orders", c.hudShowWatched, "From Manage Orders, with top / matched / outbid");
        boolean watch = f.toggle("hudWatch", "Watchlist", c.hudShowWatchlist, "Your bookmarked products' prices");
        boolean opps = f.toggle("hudOpps", "Best opportunities", c.hudShowOpportunities, null);
        boolean act = f.toggle("hudAct", "Recent activity", c.hudShowActivity, "Dock only");
        if (dock && c.hudDockSplit) {
            f.note("With both sides, the account and positions sit on the account side; the scoreboard, executor, inventory, your orders, "
                    + "watchlist, opportunities and activity on the other.", ui.t.textDim);
        }

        int newLayout = Math.max(0, LAYOUTS.indexOf(layout));
        int newCorner = dock ? (SIDES.indexOf(where) == 1 ? 1 : 0) : Math.max(0, CORNERS.indexOf(where));
        if (on != c.hudEnabled || newLayout != c.hudLayout || newCorner != c.hudCorner || offline != c.hudWhenOffline || exec != c.hudShowExecutor
                || inv != c.hudShowInventory || watched != c.hudShowWatched || watch != c.hudShowWatchlist || opps != c.hudShowOpportunities
                || act != c.hudShowActivity || split != c.hudDockSplit || replace != c.hudReplaceScoreboard) {
            c.hudDockSplit = split;
            c.hudReplaceScoreboard = replace;
            c.hudEnabled = on;
            c.hudLayout = newLayout;
            c.hudCorner = newCorner;
            c.hudWhenOffline = offline;
            c.hudShowExecutor = exec;
            c.hudShowInventory = inv;
            c.hudShowWatched = watched;
            c.hudShowWatchlist = watch;
            c.hudShowOpportunities = opps;
            c.hudShowActivity = act;
            ctx.save();
        }
    }

    // --- Bazaar menus ----------------------------------------------------------------------------------------------

    static final List<String> PANEL_SIDES = List.of("Automatic", "Left of the menu", "Right of the menu");

    private void overlays(Form f) {
        ClientConfig c = ctx.config;
        f.section("OVERLAYS", "A panel beside Hypixel's Bazaar menus, colours on your orders and extra tooltip lines.");
        boolean overlays = f.toggle("overlays", "Overlays", c.overlays, "Everything in this section");
        boolean panel = f.toggle("overlayPanel", "Side panel", c.overlayPanel, "Prices, the flip, best sell method, warnings");
        boolean highlight = f.toggle("overlayHighlight", "Colour your orders", c.overlayHighlight, "Green top, yellow matched, red outbid, blue filled");
        boolean tips = f.toggle("overlayTooltips", "Tooltip lines", c.overlayTooltips, "Price to beat, items ahead in the queue, fill time");
        String side = f.choice("overlaySide", "Panel side", PANEL_SIDES.get(c.overlaySide), PANEL_SIDES, null);
        num(f, "nOvScale", "Panel scale", c.overlayScale, NumKind.DEC, "x", "0.5 to 2", v -> c.overlayScale = (float) v);

        f.section("INSTANT TRADE PROTECTION", "Sell Instantly, Sell Inventory Now, Sell Sacks Now and Buy Instantly need several quick clicks, so a "
                + "stray click can't dump your items. Only your clicks: the executor is never slowed.");
        boolean protect = f.toggle("protect", "Protect instant trades", c.protectInstant, null);
        num(f, "nProtClicks", "Clicks needed", c.protectClicks, NumKind.INT, "within 2 s", "2 to 10", v -> c.protectClicks = (int) v);
        num(f, "nProtMin", "Only above", c.protectMinCoins, NumKind.COINS, "coins", "0 protects every instant trade", v -> c.protectMinCoins = v);

        f.section("PRICE HISTORY LINKS", "Ctrl+Shift+click any Bazaar item to open its price history. The product panel has the links too.");
        String site = f.choice("linkSite", "Site", c.linkSite, Links.SITES, null);

        if (overlays != c.overlays || panel != c.overlayPanel || highlight != c.overlayHighlight || tips != c.overlayTooltips
                || PANEL_SIDES.indexOf(side) != c.overlaySide || protect != c.protectInstant || !site.equals(c.linkSite)) {
            c.overlays = overlays;
            c.overlayPanel = panel;
            c.overlayHighlight = highlight;
            c.overlayTooltips = tips;
            c.overlaySide = Math.max(0, PANEL_SIDES.indexOf(side));
            c.protectInstant = protect;
            c.linkSite = site;
            ctx.save();
        }
    }

    // --- Alerts & chat ---------------------------------------------------------------------------------------------

    private void notifications(Form f) {
        ClientConfig c = ctx.config;
        f.section("YOUR ORDERS", "For orders seen in Manage Orders or placed while the game was open.");
        boolean outChat = f.toggle("outChat", "Outbid in chat", c.alertOutbidChat, "And when you are back on top");
        boolean outSound = f.toggle("outSound", "Outbid sound", c.alertOutbidSound, null);
        boolean fillSound = f.toggle("fillSound", "Filled sound", c.alertFilledSound, null);
        boolean alertSound = f.toggle("alertSound", "Price alert sound", c.alertSound, "Set alerts on the Price alerts page");

        f.section("TOASTS", "Short messages beside the HUD.");
        boolean toasts = f.toggle("toasts", "Toasts", c.toasts, "Sales, stop-losses, errors, kill switch, alerts");
        boolean fills = f.toggle("fills", "Every opening and fill", c.toastFills, "Busy");

        f.section("CHAT CLEANUP", "Hidden lines are still read by SkyBz (fills, claims, the stash count).");
        boolean progress = f.toggle("hideProgress", "Hide Bazaar progress", c.chatHideBazaarProgress, "\"[Bazaar] Submitting buy order...\", \"Claiming order...\"");
        boolean stash = f.toggle("hideStash", "Hide stash reminders", c.chatHideStashReminders, "\"You have 12 materials stashed away!\" every minute");

        if (outChat != c.alertOutbidChat || outSound != c.alertOutbidSound || fillSound != c.alertFilledSound || alertSound != c.alertSound
                || toasts != c.toasts || fills != c.toastFills || progress != c.chatHideBazaarProgress || stash != c.chatHideStashReminders) {
            c.alertOutbidChat = outChat;
            c.alertOutbidSound = outSound;
            c.alertFilledSound = fillSound;
            c.alertSound = alertSound;
            c.toasts = toasts;
            c.toastFills = fills;
            c.chatHideBazaarProgress = progress;
            c.chatHideStashReminders = stash;
            ctx.save();
        }
    }

    // --- General -----------------------------------------------------------------------------------------------------

    static final List<String> SCALES = List.of("Auto", "0.75", "1", "1.25", "1.5", "2");
    static final List<String> TAXES = List.of("1.25% (no upgrade)", "1.125% (Flipper I)", "1% (Flipper II)");

    private void general(Form f) {
        ClientConfig c = ctx.config;
        if (!connectionLoaded) {
            ui.setText("url", c.backendUrl);
            ui.setText("token", "");
            ui.setText("operator", c.operator);
            connectionLoaded = true;
        }
        f.section("CONNECTION", "Where the SkyBz backend runs, and the ADMIN_TOKEN from its .env.");
        f.text("url", "Backend address", ClientConfig.DEFAULT_URL, null, 220);
        ui.textField("token", f.row("Admin token", "Kept apart in credentials.json", 220, 0), c.token.isEmpty() ? "paste ADMIN_TOKEN" : "set (type to replace)",
                200);
        f.text("operator", "Audit name", "your player name", "Who the audit log names for commands from the game", 220);
        Rect save = f.row("", null, 90, 0);
        if (ui.button("saveConn", save, "Save and connect", Ui.Style.PRIMARY)) {
            String url = ui.text("url").trim();
            c.backendUrl = url.isEmpty() ? ClientConfig.DEFAULT_URL : url;
            String tok = ui.text("token").trim();
            if (!tok.isEmpty()) {
                c.token = tok;
                ui.setText("token", "");
            }
            c.operator = ui.text("operator").trim();
            ctx.save();
            ctx.client.reset();
            owner.say("Saved. Connecting to " + c.backendUrl + "...");
        }

        f.section("WINDOW", null);
        String scale = f.choice("uiScale", "Window scale", c.uiScale == 0 ? "Auto" : trim(c.uiScale), SCALES, "Auto follows the screen size");
        String theme = f.choice("theme", "Theme", Theme.palette(c.theme).name(), Theme.names(), null);
        num(f, "nWinOpacity", "Background opacity", c.windowOpacity, NumKind.INT, "%", "This window and the Bazaar menu panels (20 to 100)",
                v -> c.windowOpacity = (int) v);

        f.section("BAZAAR", null);
        String tax = f.choice("tax", "Your Bazaar tax", TAXES.get(taxIndex(c.taxPercent)), TAXES, "From the Bazaar Flipper account upgrade");
        num(f, "nDaily", "Daily limit", c.dailyLimitCoins, NumKind.COINS, "coins", "Hypixel's is 15b of orders a day per profile", v -> c.dailyLimitCoins = v);
        f.value("Used today", Format.coins(ctx.dailyUsed(System.currentTimeMillis())) + " of " + Format.coins(c.dailyLimitCoins)
                + " (orders set up while the game was open; resets at midnight GMT)", ui.t.text);

        f.section("KEYS", "Options > Controls > SkyBz. The executor keys, start/pause and the kill switch work inside menus too.");
        f.note("Open this window: Right Control · Executor off: F10 · Trading: F7 · Assist: F8 · Auto: F9 · Manage Orders: O", ui.t.textDim);
        f.note("Also: " + String.join(" · ", java.util.Arrays.stream(Hotkeys.Action.values()).map(k -> k.description).toList()), ui.t.textFaint);

        float newScale = "Auto".equals(scale) ? 0f : (float) Double.parseDouble(scale);
        double newTax = new double[] {1.25, 1.125, 1.0}[Math.max(0, TAXES.indexOf(tax))];
        if (newScale != c.uiScale || !theme.equals(c.theme) || newTax != c.taxPercent) {
            c.uiScale = newScale;
            c.theme = theme;
            c.taxPercent = newTax;
            ctx.save();
        }
    }

    static int taxIndex(double tax) {
        if (Math.abs(tax - 1.0) < 1e-6) {
            return 2;
        }
        return Math.abs(tax - 1.125) < 1e-6 ? 1 : 0;
    }
}
