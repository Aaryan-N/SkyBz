package dev.skybz.mod;

import dev.skybz.client.ClientContext;
import dev.skybz.client.exec.BazaarExecutor;
import dev.skybz.client.net.Api;
import dev.skycoord.api.Coordinator;
import dev.skycoord.api.Look;
import dev.skycoord.api.Participant;
import dev.skycoord.api.Side;
import dev.skycoord.api.StatusKeys;
import java.util.HashMap;
import java.util.Map;

/**
 * SkyBz's part in SkyCoord (the Bazaar side). Declared as the {@code "skycoord"} entrypoint: only SkyCoord loads this
 * class, so SkyBz alone never touches the SkyCoord API. SkyCoord may create it before or after SkyBz's own entry
 * point runs, so everything goes through {@link #ctx}, which SkyBz sets as soon as it has one.
 */
public final class SkyCoordBridge implements Participant {
    /** SkyBz's context, set by {@link SkyBzMod}; null until then. */
    static volatile ClientContext ctx;
    private static volatile Coordinator coordinator;
    /** Until SkyCoord says otherwise SkyBz is asleep (SkyCoord's rule: participants start dormant). */
    private static volatile boolean active;

    /** Called by SkyBz once its context and guard exist, and by {@link #attach}: whichever comes last wires them. */
    static void wire() {
        ClientContext c = ctx;
        Coordinator k = coordinator;
        if (c == null || k == null) {
            return;
        }
        c.dormant = !active;
        c.config.restCycleHeld = true;
        if (c.guard != null) {
            c.guard.onStaffCheck = kind -> k.staffCheck("skybz", "Possible staff check: " + kind);
            // A SkyCoord that runs the session's staff check, Anti-AFK and breaks itself: SkyBz's own stay off.
            c.guard.guardedBySkyCoord = k.guardsSession();
        }
    }

    /** SkyBz's own work in the Bazaar menus, so SkyCoord's staff check does not take them for someone else's. */
    @Override
    public boolean ownsScreen() {
        ClientContext c = ctx;
        if (c == null || c.executor == null) {
            return false;
        }
        if (c.executor.acting(System.currentTimeMillis())) {
            return true;
        }
        // Bazaar menus while the executor is on: it opens them, sometimes a moment before or after it counts as acting.
        var screen = net.minecraft.client.Minecraft.getInstance().gui.screen();
        return c.executor.mode() != BazaarExecutor.Mode.OFF
                && screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>
                && dev.skybz.client.exec.BazaarText.bazaarMenu(dev.skybz.client.exec.BazaarText.clean(screen.getTitle().getString()));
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
        if (c == null) {
            return;
        }
        c.dormant = !active;
        if (!active && c.executor != null) {
            c.executor.holdNew = false;
            c.executor.setMode(BazaarExecutor.Mode.OFF);
        }
    }

    @Override
    public void drain() {
        ClientContext c = ctx;
        if (c != null && c.executor != null) {
            c.executor.holdNew = true;
        }
    }

    @Override
    public boolean busy() {
        ClientContext c = ctx;
        return c != null && c.executor != null && c.executor.busy();
    }

    @Override
    public void resume() {
        ClientContext c = ctx;
        if (c == null || c.executor == null) {
            return;
        }
        c.executor.holdNew = false;
        c.executor.setMode(BazaarExecutor.Mode.AUTO);
        // The backend was stopped while the Auction House had the game, and live mode waits for Start after that.
        Api.Orders o = c.client.orders;
        if (o != null && o.manager() != null && o.manager().control() != null) {
            Api.Control ctl = o.manager().control();
            if (!ctl.killed() && "stopped".equals(ctl.mode())) {
                c.client.control("start", "SkyCoord");
            }
        }
    }

    @Override
    public void emergencyStop(String reason) {
        ClientContext c = ctx;
        if (c == null || c.executor == null) {
            return;
        }
        c.executor.holdNew = false;
        c.executor.setMode(BazaarExecutor.Mode.OFF);
        if (c.guard != null) {
            c.guard.rest().cancel("SKYCOORD STOP");
        }
    }

    @Override
    public boolean takeBreak(long millis) {
        ClientContext c = ctx;
        if (c == null || c.guard == null) {
            return false;
        }
        long minutes = Math.max(1, Math.round(millis / 60_000.0));
        return c.guard.rest().restNow(System.currentTimeMillis(), minutes, c.guard.session() != null) == null;
    }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> m = new HashMap<>();
        ClientContext c = ctx;
        if (c == null) {
            return m;
        }
        if (c.executor != null) {
            m.put(StatusKeys.WORKING, c.executor.mode() != BazaarExecutor.Mode.OFF);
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
        if (o != null && o.paper() != null) {
            m.put(StatusKeys.PURSE, o.paper().purse());
        }
        return m;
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
