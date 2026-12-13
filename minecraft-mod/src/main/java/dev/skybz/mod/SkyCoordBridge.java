package dev.skybz.mod;

import dev.skybz.client.ClientContext;
import dev.skybz.client.net.Api;
import dev.skycoord.api.Coordinator;
import dev.skycoord.api.Look;
import dev.skycoord.api.Participant;
import dev.skycoord.api.Side;
import dev.skycoord.api.StatusKeys;
import java.util.HashMap;
import java.util.Map;

/**
 * SkyBz's part in SkyCoord (the Bazaar side): the overlay, HUD and tracking. SkyCoord runs the executor, the staff
 * check and the breaks itself, so this only sleeps and wakes the screens, shows SkyCoord's look and reports. Declared as the {@code "skycoord"} entrypoint: only SkyCoord loads this
 * class, so SkyBz alone never touches the SkyCoord API. SkyCoord may create it before or after SkyBz's own entry
 * point runs, so everything goes through {@link #ctx}, which SkyBz sets as soon as it has one.
 */
public final class SkyCoordBridge implements Participant {
    /** SkyBz's context, set by {@link SkyBzMod}; null until then. */
    static volatile ClientContext ctx;
    private static volatile Coordinator coordinator;
    /** Until SkyCoord says otherwise SkyBz is asleep (SkyCoord's rule: participants start dormant). */
    private static volatile boolean active;

    /** Called by SkyBz once its context exists, and by {@link #attach}: whichever comes last wires them. */
    static void wire() {
        ClientContext c = ctx;
        if (c == null || coordinator == null) {
            return;
        }
        c.dormant = !active;
    }

    @Override
    public String id() {
        return "skybz";
    }

    @Override
    public Side side() {
        return Side.BAZAAR;
    }

    @Override
    public void attach(Coordinator coordinator) {
        SkyCoordBridge.coordinator = coordinator;
        wire();
    }

    @Override
    public void setActive(boolean active) {
        SkyCoordBridge.active = active;
        ClientContext c = ctx;
        if (c != null) {
            c.dormant = !active;
            if (active) {
                // Woken by a hand-over: the engine was just started, so ask it now instead of at the next poll.
                c.client.refreshSoon();
            }
        }
    }

    // The executor is SkyCoord's: nothing of SkyBz's to drain, hold, resume or stop.

    @Override
    public void drain() {}

    @Override
    public boolean busy() {
        return false;
    }

    @Override
    public void resume() {}

    /** Woken by a hand-over: ask the engine now (SkyBz polls on a timer, with no back-off to wait out). */
    @Override
    public void reconnect() {
        ClientContext c = ctx;
        if (c != null) {
            c.client.refreshSoon();
        }
    }

    @Override
    public void emergencyStop(String reason) {}

    @Override
    public boolean takeBreak(long millis) {
        return false;
    }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> m = new HashMap<>();
        ClientContext c = ctx;
        if (c == null) {
            return m;
        }
        // SkyCoord arms the executor once this says the engine answers (a hand-over waits for it).
        m.put(StatusKeys.BACKEND, c.client.status == dev.skybz.client.net.BackendClient.Status.ONLINE ? "up" : "down");
        // SkyCoord's connection line (bottom left) while the Bazaar has the game.
        m.put(StatusKeys.PING, c.client.pingMs);
        var h = c.client.health;
        if (h != null && h.marketAgeMs() != null) {
            m.put(StatusKeys.LINK, "market " + Math.max(0, h.marketAgeMs() / 1000) + "s old");
        }
        Api.Orders o = c.client.orders;
        if (o != null && o.manager() != null) {
            Api.Manager mg = o.manager();
            m.put(StatusKeys.BUYING_DONE, mg.buyingDone());
            int offers = 0;
            if (mg.open() != null) {
                for (Api.OpenFlip f : mg.open()) {
                    if (f.sells() != null) {
                        offers += (int) f.sells().stream().filter(s -> "open".equals(s.state())).count();
                    }
                }
            }
            m.put(StatusKeys.OPEN_OFFERS, offers);
            String mode = mg.control() == null ? "?" : mg.control().mode();
            m.put(StatusKeys.SUMMARY, mode + ", " + (mg.open() == null ? 0 : mg.open().size()) + " open, "
                    + String.format(java.util.Locale.ROOT, "%.2fB", mg.placedToday() / 1e9) + " placed today");
        }
        if (o != null && o.account() != null) {
            m.put(StatusKeys.PURSE, o.account().purse());
        }
        // Realised profit for SkyCoord's performance chips (the engine's figures, kept while it is down).
        Api.Profit pr = c.client.profit;
        if (pr != null && pr.windows() != null) {
            Api.Window day = pr.windows().get("day");
            Api.Window all = pr.windows().get("all");
            if (day != null) {
                m.put(StatusKeys.PROFIT_24H, day.profit());
            }
            if (all != null) {
                m.put(StatusKeys.PROFIT_TOTAL, all.profit());
            }
        }
        return m;
    }

    /** Every open flip, for SkyCoord's dashboard: what SkyBz tracks, never read from a menu. */
    @Override
    public java.util.List<String> overview() {
        java.util.List<String> out = new java.util.ArrayList<>();
        ClientContext c = ctx;
        Api.Orders o = c == null ? null : c.client.orders;
        if (o == null || o.manager() == null || o.manager().open() == null) {
            return out;
        }
        for (Api.OpenFlip f : o.manager().open()) {
            var bp = c.client.book.get(f.productId());
            String name = bp != null ? bp.displayName() : dev.skybz.client.Format.product(f.productId());
            Api.Order b = f.buy();
            String doing = "buying".equals(f.state()) && b != null
                    ? "buying " + b.filled() + "/" + b.amount() + " at " + dev.skybz.client.Format.price(b.price())
                    : f.liveSell() != null ? "selling " + f.sold() + "/" + f.boughtItems() + " at " + dev.skybz.client.Format.price(f.liveSell().price())
                    : f.state();
            out.add(name + ": " + doing + ", exp " + dev.skybz.client.Format.signed(f.expectedProfit()) + (f.stopLoss() ? " (stop-loss)" : ""));
        }
        return out;
    }

    @Override
    public void applyLook(Look look) {
        ClientContext c = ctx;
        if (c != null && look != null) {
            c.look = new ClientContext.Look(look.theme(), look.highContrast(), look.colorblindSafe(), look.reducedMotion(), look.hudScale(),
                    look.sounds());
        }
    }
}
