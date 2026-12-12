package dev.skybz.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * The mod's settings, in {@code config/skybz/config.json}. The admin token is kept apart in {@code credentials.json}
 * so the settings file can be shared without leaking it. Unknown or broken files fall back to defaults.
 */
public final class ClientConfig {
    public static final String DEFAULT_URL = "http://127.0.0.1:8090";
    /** Bumped when a default changes for existing players (see {@link #normalized}). */
    public static final int VERSION = 2;

    /** The settings version this file was last saved with. */
    public int configVersion = 0;

    public String backendUrl = DEFAULT_URL;
    /** Name the backend's audit log records for commands sent from the game; blank uses the player's name. */
    public String operator = "";
    public boolean hudEnabled = true;
    /** 0 top-left, 1 top-right, 2 bottom-left, 3 bottom-right. */
    public int hudCorner = 0;
    /** Open flips listed in the HUD (0 hides the list). */
    public int hudRows = 4;
    /** Toasts for finished flips, stop-losses, errors and kill switch changes. */
    public boolean toasts = true;
    /** Also toast every opening and fill (busy). */
    public boolean toastFills = false;
    /** The window's scale; 0 picks one from the screen size. */
    public float uiScale = 0f;
    public String theme = "Midnight";

    // HUD.
    /** 0 compact, 1 normal, 2 detailed, 3 dock (a full-height panel down one side of the screen). */
    public int hudLayout = 3;
    /** The dock's width in percent of the screen. */
    public int hudDockWidth = 28;
    /** Dock on both sides: account and positions on one, everything else on the other. */
    public boolean hudDockSplit = true;
    /** With the split dock, show the scoreboard's lines in it and hide the game's own. */
    public boolean hudReplaceScoreboard = true;
    /** How solid the HUD's panels are, 0 (see-through) to 100 (solid). Text stays fully visible. */
    public int hudOpacity = 80;
    /** How solid the SkyBz window and the Bazaar menu panels are, 0 to 100. */
    public int windowOpacity = 94;
    /** Dock sections. */
    public boolean hudShowInventory = true;
    public boolean hudShowActivity = true;
    public boolean hudShowWatchlist = true;
    public float hudScale = 1.0f;
    /** SkyCoord runs the breaks: this mod's own rest cycle stays off (breaks SkyCoord asks for still run). Not saved. */
    public transient boolean restCycleHeld;
    /** Moves the HUD from its corner, in GUI pixels. */
    public int hudOffsetX = 0;
    public int hudOffsetY = 0;
    public boolean hudShowExecutor = true;
    /** Your own orders seen in Manage Orders (not SkyBz's), with top/outbid. */
    public boolean hudShowWatched = true;
    public boolean hudShowOpportunities = false;
    /** Also show the HUD when the backend is unreachable (as a status line). */
    public boolean hudWhenOffline = true;

    // Bazaar menu overlays.
    public boolean overlays = true;
    /** The side panel beside Bazaar menus. */
    public boolean overlayPanel = true;
    /** Coloured backgrounds on orders in Manage Orders. */
    public boolean overlayHighlight = true;
    /** Extra lines in order and product tooltips. */
    public boolean overlayTooltips = true;
    /** 0 automatic, 1 left of the menu, 2 right of the menu. */
    public int overlaySide = 0;
    public float overlayScale = 1.0f;

    // Alerts for your own orders (seen in Manage Orders or placed while the game was open).
    public boolean alertOutbidChat = true;
    public boolean alertOutbidSound = true;
    public boolean alertFilledSound = true;
    /** Your Bazaar tax in percent: 1.25, 1.125 or 1 with the Bazaar Flipper upgrades. */
    public double taxPercent = 1.25;

    // The in-game executor's own limits. The backend cannot change these: they are checked in the game before
    // anything is clicked, whatever the backend asks for.
    /** Most coins one buy order may cost. */
    public double execMaxOrderCoins = 5_000_000;
    /** Never place a buy order that would leave less than this in the purse. */
    public double execPurseReserve = 1_000_000;
    /** Most commands (each a few clicks) carried out per hour. */
    public int execMaxCommandsPerHour = 120;
    /**
     * Wait before each click, sign and command, counted from when the menu it acts on appeared (a player reads the
     * menu first), as in SkyFlip AutoBuy: base +/- a uniform random variance, drawn again for every action.
     */
    public int execClickDelayMs = 650;
    public int execClickDelayVarianceMs = 250;
    /** Pause between two commands (base +/- variance, in ms), like a player deciding what to do next. */
    public int execCommandDelayMs = 4_000;
    public int execCommandDelayVarianceMs = 2_500;
    /**
     * Staff macro checks (SkyFlip AutoBuy's): the executor stops the moment one is seen. A camera turn without the
     * mouse, a block placed next to you, a cage, a hotbar slot change or menu opened without a key press, a teleport.
     * All on by default.
     */
    public boolean staffCheckRotation = true;
    public boolean staffCheckBlocks = true;
    public boolean staffCheckCage = true;
    public boolean staffCheckHotbarMenu = true;
    public boolean staffCheckTeleport = true;
    /**
     * Breaks like a player's (SkyFlip AutoBuy's rest cycle): run for restFlipMinutes +/- variance, log out for
     * restBreakMinutes +/- variance, log back in, go to the island and switch the executor back on. Off by default.
     */
    public boolean restCycle = false;
    public long restFlipMinutes = 240;
    public long restFlipVarianceMinutes = 30;
    public long restBreakMinutes = 120;
    public long restBreakVarianceMinutes = 20;
    /** How long one menu step may take before the command gives up, in seconds. */
    public int execStepTimeoutSeconds = 6;
    /** In Assist, how long to wait for you to click the final confirm, in seconds. */
    public int execAssistTimeoutSeconds = 90;
    /** Switch the executor off after this many refused or failed commands in a row (0: never). */
    public int execStopAfterFailures = 3;
    /** Pick up the stash between commands (items that didn't fit when a part-filled order was claimed). */
    public boolean execPickupStash = true;
    /** Free inventory slots the stash pickup waits for. */
    public int execStashMinFreeSlots = 4;
    /** Ping when Assist is waiting for your confirm click. */
    public boolean execAssistSound = true;
    /** Only work while no other menu is open (never take over a menu you opened). */
    public boolean execOnlyWhenIdle = true;

    // Chat.
    /** Hide the Bazaar's passing messages ("[Bazaar] Submitting buy order...", "Claiming order...", ...). */
    public boolean chatHideBazaarProgress = true;
    /** Hide the stash reminder sent every minute ("You have 12 materials stashed away!"). The HUD shows the stash. */
    public boolean chatHideStashReminders = false;

    // Protections in the Bazaar menus (yours, not the executor's).
    /** Instant sells (Sell Instantly, Sell Inventory Now, Sell Sacks Now) and instant buys need several clicks. */
    public boolean protectInstant = true;
    /** Clicks needed, within 2 seconds. */
    public int protectClicks = 3;
    /** Only when the click is worth at least this many coins (0: always). */
    public double protectMinCoins = 1_000_000;

    // Links and lists.
    /** Ctrl+Shift+click a Bazaar item opens its price history on this site: Coflnet, skyblock.bz or skyblock.finance. */
    public String linkSite = "Coflnet";
    /** Products you watch (product ids), shown on the Watchlist page and in the dock. */
    public java.util.List<String> bookmarks = new java.util.ArrayList<>();
    /** Price alerts. */
    public java.util.List<PriceAlert> alerts = new java.util.ArrayList<>();
    public boolean alertSound = true;
    /** Hypixel's daily Bazaar limit (coins of orders and offers per profile per day). */
    public double dailyLimitCoins = 15_000_000_000.0;
    /** Coins put in orders today as seen in chat, for the day {@link #dailyDay} (days since 1970, GMT). */
    public double dailyUsedCoins = 0;
    public long dailyDay = 0;

    /**
     * Tells you when a product's price crosses {@code price}. {@code side} "buy": the instant-buy price (best sell
     * offer); "sell": the instant-sell price (best buy order). {@code above}: fires when the price rises to it or
     * higher (else when it falls to it or lower). {@code repeat}: fires again after the price has left and come back.
     */
    public static final class PriceAlert {
        public String productId = "";
        public String side = "buy";
        public boolean above = false;
        public double price = 0;
        public boolean repeat = false;
        /** Fired and not set to repeat: kept in the list, greyed out, until removed or re-armed. */
        public boolean done = false;

        public PriceAlert() {}

        public PriceAlert(String productId, String side, boolean above, double price, boolean repeat) {
            this.productId = productId;
            this.side = side;
            this.above = above;
            this.price = price;
            this.repeat = repeat;
        }
    }

    /** Not saved in config.json. */
    public transient String token = "";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private record Credentials(String token) {}

    public ClientConfig normalized() {
        if (backendUrl == null || backendUrl.isBlank()) {
            backendUrl = DEFAULT_URL;
        }
        backendUrl = backendUrl.trim();
        operator = operator == null ? "" : operator.trim();
        hudCorner = Math.floorMod(hudCorner, 4);
        hudRows = Math.max(0, Math.min(10, hudRows));
        uiScale = Float.isFinite(uiScale) && uiScale != 0 ? Math.max(0.5f, Math.min(3f, uiScale)) : 0f;
        if (configVersion < 2) {
            // Version 2 brought the dock: SkyBz runs on a flipping-only account, so it gets the side of the screen.
            hudLayout = 3;
            configVersion = 2;
        }
        configVersion = VERSION;
        hudLayout = Math.max(0, Math.min(3, hudLayout));
        hudDockWidth = Math.max(18, Math.min(45, hudDockWidth));
        hudOpacity = Math.max(0, Math.min(100, hudOpacity));
        windowOpacity = Math.max(20, Math.min(100, windowOpacity));
        execStashMinFreeSlots = Math.max(1, Math.min(36, execStashMinFreeSlots));
        protectClicks = Math.max(2, Math.min(10, protectClicks));
        protectMinCoins = Double.isFinite(protectMinCoins) ? Math.max(0, protectMinCoins) : 1_000_000;
        linkSite = java.util.List.of("Coflnet", "skyblock.bz", "skyblock.finance").contains(linkSite) ? linkSite : "Coflnet";
        bookmarks = bookmarks == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(new java.util.LinkedHashSet<>(bookmarks.stream()
                .filter(b -> b != null && !b.isBlank()).map(b -> b.trim().toUpperCase(java.util.Locale.ROOT)).toList()));
        if (alerts == null) {
            alerts = new java.util.ArrayList<>();
        }
        alerts.removeIf(a -> a == null || a.productId == null || a.productId.isBlank() || !Double.isFinite(a.price) || a.price <= 0);
        for (PriceAlert a : alerts) {
            a.side = "sell".equals(a.side) ? "sell" : "buy";
        }
        dailyLimitCoins = Double.isFinite(dailyLimitCoins) && dailyLimitCoins > 0 ? dailyLimitCoins : 15_000_000_000.0;
        dailyUsedCoins = Double.isFinite(dailyUsedCoins) ? Math.max(0, dailyUsedCoins) : 0;
        hudScale = Float.isFinite(hudScale) ? Math.max(0.5f, Math.min(3f, hudScale)) : 1f;
        hudOffsetX = Math.max(-2000, Math.min(2000, hudOffsetX));
        hudOffsetY = Math.max(-2000, Math.min(2000, hudOffsetY));
        overlaySide = Math.max(0, Math.min(2, overlaySide));
        overlayScale = Float.isFinite(overlayScale) ? Math.max(0.5f, Math.min(2f, overlayScale)) : 1f;
        taxPercent = Double.isFinite(taxPercent) ? Math.max(0, Math.min(5, taxPercent)) : 1.25;
        execClickDelayMs = Math.max(0, Math.min(5_000, execClickDelayMs));
        execClickDelayVarianceMs = Math.max(0, Math.min(execClickDelayMs, execClickDelayVarianceMs));
        execCommandDelayMs = Math.max(0, Math.min(120_000, execCommandDelayMs));
        execCommandDelayVarianceMs = Math.max(0, Math.min(execCommandDelayMs, execCommandDelayVarianceMs));
        // A step must outlast its own wait.
        execStepTimeoutSeconds = Math.max(Math.max(2, (execClickDelayMs + execClickDelayVarianceMs) / 1000 + 4), Math.min(60, execStepTimeoutSeconds));
        restFlipMinutes = Math.max(10, Math.min(1440, restFlipMinutes));
        restFlipVarianceMinutes = Math.max(0, Math.min(restFlipMinutes - 10, restFlipVarianceMinutes));
        restBreakMinutes = Math.max(5, Math.min(1440, restBreakMinutes));
        restBreakVarianceMinutes = Math.max(0, Math.min(restBreakMinutes - 5, restBreakVarianceMinutes));
        execAssistTimeoutSeconds = Math.max(10, Math.min(600, execAssistTimeoutSeconds));
        execStopAfterFailures = Math.max(0, Math.min(50, execStopAfterFailures));
        theme = theme == null ? "Midnight" : theme;
        execMaxOrderCoins = Double.isFinite(execMaxOrderCoins) ? Math.max(0, Math.min(1_000_000_000, execMaxOrderCoins)) : 5_000_000;
        execPurseReserve = Double.isFinite(execPurseReserve) ? Math.max(0, execPurseReserve) : 1_000_000;
        execMaxCommandsPerHour = Math.max(1, Math.min(2_000, execMaxCommandsPerHour));
        token = token == null ? "" : token.trim();
        return this;
    }

    public static ClientConfig load(Path dir) {
        ClientConfig c = null;
        try {
            Path f = dir.resolve("config.json");
            if (Files.exists(f)) {
                c = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), ClientConfig.class);
            }
        } catch (IOException | JsonParseException e) {
            c = null;
        }
        if (c == null) {
            c = new ClientConfig();
        }
        try {
            Path f = dir.resolve("credentials.json");
            if (Files.exists(f)) {
                Credentials cr = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Credentials.class);
                c.token = cr == null || cr.token() == null ? "" : cr.token();
            }
        } catch (IOException | JsonParseException e) {
            c.token = "";
        }
        return c.normalized();
    }

    public void save(Path dir) throws IOException {
        normalized();
        Files.createDirectories(dir);
        write(dir.resolve("config.json"), GSON.toJson(this));
        write(dir.resolve("credentials.json"), GSON.toJson(new Credentials(token)));
    }

    /** Written to a temporary file and moved into place, so a crash never leaves half a file. */
    private static void write(Path f, String text) throws IOException {
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
