package dev.skybz.client;

import dev.skybz.client.exec.BazaarExecutor;
import dev.skybz.client.net.Api;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What SkyBz's keys do (the game binds them; Options → Controls → SkyBz). Risky actions ask for a second press within
 * {@link #CONFIRM_MS}: Auto mode and the kill switch. Every press reports what happened as a toast.
 */
public final class Hotkeys {
    public enum Action {
        TOGGLE_HUD("Show or hide the HUD"),
        CYCLE_HUD("HUD layout: compact, normal, detailed, dock"),
        EXEC_ASSIST("Executor: Assist on/off"),
        EXEC_AUTO("Executor: Auto (press twice)"),
        EXEC_STOP("Executor: off now"),
        TRADING_TOGGLE("Trading: start / pause"),
        TRADING_STOP("Trading: stop"),
        KILL("Kill switch (press twice)"),
        OPEN_ORDERS("Open Manage Orders"),
        OPEN_BAZAAR("Open the Bazaar"),
        PICKUP_STASH("Pick up the stash (closes the menu)");

        public final String description;

        Action(String description) {
            this.description = description;
        }
    }

    public static final long CONFIRM_MS = 3_000;

    private final ClientContext ctx;
    /** Sends a command to the server ("managebazaarorders"); the game supplies it. */
    private final Consumer<String> sendCommand;
    private final Map<Action, Long> armed = new EnumMap<>(Action.class);

    public Hotkeys(ClientContext ctx, Consumer<String> sendCommand) {
        this.ctx = ctx;
        this.sendCommand = sendCommand;
    }

    /** One press of the key for {@code a}; returns what it did (also shown as a toast). */
    public String press(Action a, long now) {
        String msg = run(a, now);
        if (msg != null) {
            ctx.notify("SkyBz", msg, msg.startsWith("Press") ? ClientContext.Tone.WARN : ClientContext.Tone.INFO, now);
        }
        return msg;
    }

    /** True when the key was pressed once within the last {@link #CONFIRM_MS}: this press confirms it. */
    private boolean confirmed(Action a, long now) {
        Long at = armed.remove(a);
        if (at != null && now - at <= CONFIRM_MS) {
            return true;
        }
        armed.put(a, now);
        return false;
    }

    private String run(Action a, long now) {
        BazaarExecutor x = ctx.executor;
        Api.Orders o = ctx.client.orders;
        switch (a) {
            case TOGGLE_HUD -> {
                ctx.config.hudEnabled = !ctx.config.hudEnabled;
                ctx.save();
                return null;
            }
            case CYCLE_HUD -> {
                ctx.config.hudEnabled = true;
                ctx.config.hudLayout = (ctx.config.hudLayout + 1) % 4;
                ctx.save();
                return "HUD: " + new String[] {"compact", "normal", "detailed", "dock"}[ctx.config.hudLayout];
            }
            case EXEC_ASSIST -> {
                if (x == null) {
                    return "The executor is not available.";
                }
                BazaarExecutor.Mode m = x.mode() == BazaarExecutor.Mode.ASSIST ? BazaarExecutor.Mode.OFF : BazaarExecutor.Mode.ASSIST;
                x.setMode(m);
                return m == BazaarExecutor.Mode.ASSIST ? "Executor ASSIST: it prepares orders, you click the final confirm." : "Executor OFF.";
            }
            case EXEC_AUTO -> {
                if (x == null) {
                    return "The executor is not available.";
                }
                if (x.mode() == BazaarExecutor.Mode.AUTO) {
                    x.setMode(BazaarExecutor.Mode.OFF);
                    return "Executor OFF.";
                }
                if (!confirmed(a, now)) {
                    return "Press again within 3s for AUTO: it clicks the final confirm itself (macro risk).";
                }
                x.setMode(BazaarExecutor.Mode.AUTO);
                return "Executor AUTO. The stop key switches it off.";
            }
            case EXEC_STOP -> {
                if (x != null && x.mode() != BazaarExecutor.Mode.OFF) {
                    x.setMode(BazaarExecutor.Mode.OFF);
                    return "Executor OFF.";
                }
                return null;
            }
            case TRADING_TOGGLE -> {
                if (o == null) {
                    return "Not connected to the backend.";
                }
                Api.Control c = o.manager().control();
                if (c.killed()) {
                    return "The kill switch is on: reset it in the SkyBz window first.";
                }
                String action = c.running() ? "pause" : "start";
                ctx.client.control(action, "hotkey").thenAccept(m -> ctx.chat.add(m));
                return c.running() ? "Pausing: no new flips, open ones keep selling." : "Starting" + (c.dryRun() ? " (paper)." : " (LIVE).");
            }
            case TRADING_STOP -> {
                if (o == null) {
                    return "Not connected to the backend.";
                }
                ctx.client.control("stop", "hotkey").thenAccept(m -> ctx.chat.add(m));
                return "Stopping: open orders stay as they are.";
            }
            case KILL -> {
                if (o == null) {
                    return "Not connected to the backend.";
                }
                if (!confirmed(a, now)) {
                    return "Press again within 3s to kill: cancels every order and stops all trading.";
                }
                // The executor stays as it is: in live mode it is what cancels the orders in game.
                ctx.client.control("kill", "kill switch hotkey").thenAccept(m -> ctx.chat.add(m));
                return "Kill switch sent.";
            }
            case OPEN_ORDERS -> {
                sendCommand.accept("managebazaarorders");
                return null;
            }
            case OPEN_BAZAAR -> {
                sendCommand.accept("bz");
                return null;
            }
            case PICKUP_STASH -> {
                sendCommand.accept("pickupstash");
                return null;
            }
        }
        return null;
    }
}
