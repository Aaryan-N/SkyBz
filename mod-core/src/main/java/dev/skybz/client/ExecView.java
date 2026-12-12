package dev.skybz.client;

import dev.skybz.client.net.Api;
import java.util.Locale;

/**
 * The Bazaar executor as the engine last heard from it. The executor runs in SkyCoord now; SkyBz only shows it.
 * Null when the engine has not heard from one.
 */
public final class ExecView {
    public enum Mode {
        OFF,
        ASSIST,
        AUTO
    }

    private final Api.Executor e;
    private final boolean live;
    public final Double purse;
    public final Boolean cookie;
    public final boolean skyblock;
    public final int freeSlots;
    public final long stash;

    private ExecView(Api.Executor e, boolean live) {
        this.e = e;
        this.live = live;
        purse = e.purse();
        cookie = e.cookie();
        skyblock = Boolean.TRUE.equals(e.skyblock());
        freeSlots = e.freeSlots() == null ? -1 : e.freeSlots();
        stash = e.stash() == null ? 0 : e.stash();
    }

    /** From the engine's last /orders answer, or null. */
    public static ExecView of(Api.Orders o) {
        if (o == null || o.executor() == null || o.executor().mode() == null) {
            return null;
        }
        return new ExecView(o.executor(), o.manager() != null && o.manager().control() != null && !o.manager().control().dryRun());
    }

    public Mode mode() {
        if (!e.connected()) {
            return Mode.OFF;
        }
        try {
            return Mode.valueOf(e.mode().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return Mode.OFF;
        }
    }

    public boolean connected() {
        return e.connected();
    }

    public String activity() {
        if (!e.connected()) {
            return "not connected (SkyCoord runs the executor)";
        }
        return e.message() == null || e.message().isBlank() ? "idle" : e.message();
    }

    public String fault() {
        return e.fault();
    }

    public Boolean live() {
        return live;
    }

    public Integer queued() {
        return e.queued();
    }
}
