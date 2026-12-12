package dev.skybz.client;

import dev.skybz.client.config.ClientConfig;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * Everything the in-game parts share: settings, the backend connection and the toast queue. Created once by the
 * Fabric entry point; nothing here touches Minecraft (the platform passes in what it needs).
 */
public final class ClientContext {
    /** A short message drawn by the HUD for a few seconds. */
    public record Toast(String title, String body, Tone tone, long until) {}

    public enum Tone {
        GOOD,
        BAD,
        WARN,
        INFO
    }

    public static final long TOAST_MS = 6_000;

    private final Path configDir;
    private final Supplier<String> playerName;
    public final ClientConfig config;
    public final BackendClient client;
    /** Lines for the player's chat, written from any thread and printed by the game thread. */
    public final ConcurrentLinkedQueue<String> chat = new ConcurrentLinkedQueue<>();
    private final List<Toast> toasts = new ArrayList<>();
    /** The player's own Bazaar orders, for outbid and fill alerts. */
    public final dev.skybz.client.bazaar.OrderWatch watch = new dev.skybz.client.bazaar.OrderWatch();
    /** Sounds the game should play: "outbid", "filled", "assist". Drained by the game thread. */
    public final ConcurrentLinkedQueue<String> sounds = new ConcurrentLinkedQueue<>();
    /** The in-game executor; null until the game attaches one (and in tests that don't). */
    public volatile dev.skybz.client.exec.BazaarExecutor executor;
    /** SkyFlip AutoBuy's staff checks and rest cycle around the executor (set by the game). */
    public volatile dev.skybz.client.exec.SessionGuard guard;

    /**
     * SkyCoord gave the game to the other side: SkyBz stops acting (executor kept off, no HUD panel, no Bazaar menu
     * overlay or click handling) but never stops tracking. Chat, menus, the backend feed, toasts, chat lines and
     * sounds all go on, so a fill or sale while asleep is recorded and shown. False without SkyCoord.
     */
    public volatile boolean dormant;

    /** SkyCoord's master look in place of this mod's own theme, HUD scale and sounds; null without SkyCoord. */
    public volatile Look look;

    /** What SkyCoord sets for every mod (names follow SkyFlip). */
    public record Look(String theme, boolean highContrast, boolean colorblindSafe, boolean reducedMotion, float hudScale, boolean sounds) {}

    /** The theme to draw with: SkyCoord's when it sets one, else the player's own. */
    public dev.skybz.client.ui.Theme theme() {
        Look l = look;
        return l == null ? dev.skybz.client.ui.Theme.of(config.theme, false, false)
                : dev.skybz.client.ui.Theme.of(l.theme(), l.highContrast(), l.colorblindSafe());
    }

    public float hudScale() {
        Look l = look;
        return l == null ? config.hudScale : l.hudScale();
    }

    /** Sounds allowed (SkyCoord's master switch; each sound's own setting still applies). */
    public boolean soundsOn() {
        Look l = look;
        return l == null || l.sounds();
    }
    public volatile dev.skybz.client.exec.ExecutorLink link;
    /** Price alerts and their inbox. */
    public final dev.skybz.client.bazaar.PriceAlerts alerts = new dev.skybz.client.bazaar.PriceAlerts();
    /** Sends a command to the server without the slash ("bz Coal", "pickupstash"); set by the game. */
    public volatile java.util.function.Consumer<String> gameCommand = c -> {};
    /** Opens a web page in the browser; set by the game. */
    public volatile java.util.function.Consumer<String> openUrl = u -> {};

    /** The scoreboard sidebar as the game shows it (title, lines top to bottom), set by the game each tick. */
    public record Sidebar(String title, java.util.List<String> lines) {}

    public volatile Sidebar sidebar;

    public ClientContext(Path configDir, Supplier<String> playerName) {
        this(configDir, playerName, null);
    }

    /** With a given client (tests); null makes the real HTTP one. */
    public ClientContext(Path configDir, Supplier<String> playerName, BackendClient client) {
        this.configDir = configDir;
        this.playerName = playerName;
        this.config = ClientConfig.load(configDir);
        this.client = client != null ? client : new BackendClient(this::settings);
    }

    public BackendClient.Settings settings() {
        String op = config.operator;
        if (op == null || op.isBlank()) {
            String p = playerName.get();
            op = p == null || p.isBlank() ? "minecraft" : p;
        }
        return new BackendClient.Settings(config.backendUrl, config.token, op);
    }

    public void start() {
        client.start();
    }

    public void shutdown() {
        client.stop();
        if (link != null) {
            link.stop();
        }
    }

    public dev.skybz.client.exec.BazaarExecutor.Guards guards() {
        return new dev.skybz.client.exec.BazaarExecutor.Guards(config.execMaxOrderCoins, config.execPurseReserve, config.execMaxCommandsPerHour,
                config.execClickDelayMs, config.execClickDelayVarianceMs, config.execCommandDelayMs, config.execCommandDelayVarianceMs, config.execStepTimeoutSeconds * 1000L, config.execAssistTimeoutSeconds * 1000L,
                config.execStopAfterFailures);
    }

    /** Creates the executor (switched off) on top of the game's {@code port} and starts its link to the backend. */
    public void attachExecutor(dev.skybz.client.exec.GamePort port, String version) {
        var journal = new dev.skybz.client.exec.Journal(configDir);
        executor = new dev.skybz.client.exec.BazaarExecutor(port, this::guards, chat::add, journal, new java.util.Random());
        link = new dev.skybz.client.exec.ExecutorLink(client, executor, version);
        link.start();
    }

    public dev.skybz.client.exec.Journal journal() {
        return executor == null ? null : executor.journal();
    }

    /** Saves the settings; a failure is reported in chat rather than thrown at the game. */
    public void save() {
        try {
            config.save(configDir);
        } catch (IOException e) {
            chat.add("Could not save settings: " + e.getMessage());
        }
    }

    /** Opens the Bazaar on a product (needs the Cookie Buff away from the Hub). */
    public void openProduct(String productId) {
        var p = client.book.get(productId);
        gameCommand.accept("bz " + (p != null ? p.displayName() : Format.product(productId)));
    }

    public void toggleBookmark(String productId) {
        String id = productId.toUpperCase(java.util.Locale.ROOT);
        if (!config.bookmarks.remove(id)) {
            config.bookmarks.add(id);
        }
        save();
    }

    public boolean bookmarked(String productId) {
        return productId != null && config.bookmarks.contains(productId.toUpperCase(java.util.Locale.ROOT));
    }

    /** Days since 1970 in GMT: the Bazaar's daily limit resets at midnight GMT. */
    static long day(long now) {
        return Math.floorDiv(now, 86_400_000L);
    }

    /** Coins put in Bazaar orders and offers today, as seen in chat (yours and the executor's). */
    public double dailyUsed(long now) {
        return config.dailyDay == day(now) ? config.dailyUsedCoins : 0;
    }

    /** A chat line from the server: fills of the player's own orders. */
    public void onChat(String line, long now) {
        var seen = dev.skybz.client.exec.BazaarText.seen(dev.skybz.client.exec.BazaarText.clean(line));
        if (seen != null && "setup".equals(seen.kind()) && seen.coins() != null) {
            if (config.dailyDay != day(now)) {
                config.dailyDay = day(now);
                config.dailyUsedCoins = 0;
            }
            config.dailyUsedCoins += seen.coins();
            save();
        }
        var a = watch.onChat(line, client.book, now);
        if (a != null) {
            if (config.alertFilledSound) {
                sounds.add("filled");
            }
            toast(new Toast("Order filled", a.text(), Tone.GOOD, now + TOAST_MS));
        }
    }

    /** Shows a toast now (when toasts are on). */
    public void notify(String title, String body, Tone tone, long now) {
        toast(new Toast(title, body, tone, now + TOAST_MS));
    }

    private void toast(Toast t) {
        if (!config.toasts) {
            return;
        }
        synchronized (toasts) {
            toasts.add(t);
            while (toasts.size() > 4) {
                toasts.remove(0);
            }
        }
    }

    /** Called every client tick: turns new backend notices into toasts, and checks your orders against the market. */
    public void tick(long now) {
        var x = executor;
        if (x != null) {
            x.pickupStash = config.execPickupStash;
            x.stashMinFreeSlots = config.execStashMinFreeSlots;
        }
        var fired = alerts.check(config.alerts, client.book, now);
        if (!fired.isEmpty()) {
            for (var f : fired) {
                chat.add("Price alert: " + f.text());
                toast(new Toast("Price alert", f.text(), Tone.INFO, now + TOAST_MS * 2));
            }
            if (config.alertSound) {
                sounds.add("filled");
            }
            save();
        }
        for (var a : watch.check(client.book)) {
            if (a.kind() == dev.skybz.client.bazaar.OrderWatch.Kind.OUTBID) {
                if (config.alertOutbidChat) {
                    chat.add(a.text());
                }
                if (config.alertOutbidSound) {
                    sounds.add("outbid");
                }
                toast(new Toast("Outbid: " + a.order().name(), a.text(), Tone.WARN, now + TOAST_MS));
            } else if (a.kind() == dev.skybz.client.bazaar.OrderWatch.Kind.BACK_ON_TOP && config.alertOutbidChat) {
                chat.add(a.text());
            }
        }
        Api.Notice n;
        while ((n = client.newNotices.poll()) != null) {
            Toast t = toastFor(n, now);
            if (t != null && config.toasts) {
                synchronized (toasts) {
                    toasts.add(t);
                    while (toasts.size() > 4) {
                        toasts.remove(0);
                    }
                }
            }
        }
        synchronized (toasts) {
            toasts.removeIf(t -> t.until() <= now);
        }
    }

    public List<Toast> toasts() {
        synchronized (toasts) {
            return List.copyOf(toasts);
        }
    }

    /** The toast for a backend notice, or null when that kind is not shown. */
    Toast toastFor(Api.Notice n, long now) {
        String product = n.productId() == null ? "" : Format.product(n.productId());
        double coins = n.coins() == null ? 0 : n.coins();
        return switch (n.kind() == null ? "" : n.kind()) {
            case "sold" -> new Toast("Flipped " + product, Format.signed(coins), coins >= 0 ? Tone.GOOD : Tone.BAD, now + TOAST_MS);
            case "stopLoss" -> new Toast("Stop-loss: " + product, Format.signed(coins), Tone.BAD, now + TOAST_MS);
            case "error" -> new Toast("SkyBz error", n.message(), Tone.BAD, now + TOAST_MS);
            case "rejected" -> new Toast("Order refused", n.message(), Tone.WARN, now + TOAST_MS);
            case "control" -> new Toast("SkyBz", n.message(), n.message() != null && n.message().toLowerCase().contains("kill") ? Tone.BAD
                    : Tone.INFO, now + TOAST_MS);
            case "opened" -> config.toastFills ? new Toast("Buying " + product, n.message(), Tone.INFO, now + TOAST_MS) : null;
            case "filled" -> config.toastFills ? new Toast("Filled: " + product, n.message(), Tone.INFO, now + TOAST_MS) : null;
            default -> null;
        };
    }
}
