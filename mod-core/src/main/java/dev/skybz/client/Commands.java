package dev.skybz.client;

import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code /skybz ...}: returns the lines to print now. Commands that talk to the backend print their answer later
 * through {@link ClientContext#chat}. The kill switch needs {@code /skybz kill confirm}, like the Discord bot's
 * confirmation button.
 */
public final class Commands {
    public static final List<String> HELP = List.of(
            "/skybz - open the SkyBz window (or press Right Control)",
            "/skybz status - mode, equity, profit and open flips",
            "/skybz start | pause | stop | liquidate - control the order manager (liquidate sells everything, then stops)",
            "/skybz kill confirm [reason] - cancel every order and block trading",
            "/skybz resetkill - lift the kill switch (stays stopped)",
            "/skybz token <token> - the backend's ADMIN_TOKEN",
            "/skybz url <url> - where the backend runs (default " + dev.skybz.client.config.ClientConfig.DEFAULT_URL + ")",
            "/skybz hud on | off - the on-screen overlay",
            "/skybz exec [off | assist | auto confirm] - the in-game executor (live trading)",
            "/skybz exec record on | off - log Bazaar menus to config/skybz/menus.log",
            "/skybz exec maxorder | reserve <coins> - your own limits (the backend can't raise them)",
            "Press the executor stop key (F10) to switch it off at once.");

    private final ClientContext ctx;

    public Commands(ClientContext ctx) {
        this.ctx = ctx;
    }

    /** Runs {@code sub} with the rest of the line as {@code arg} (may be null). "open" is handled by the platform. */
    public List<String> run(String sub, String arg) {
        String a = arg == null ? "" : arg.trim();
        switch (sub == null ? "" : sub.toLowerCase(Locale.ROOT)) {
            case "help", "" -> {
                return HELP;
            }
            case "status" -> {
                return status(System.currentTimeMillis());
            }
            case "start", "pause", "stop", "liquidate" -> {
                return send(sub.toLowerCase(Locale.ROOT), null);
            }
            case "resetkill" -> {
                return send("resetKill", null);
            }
            case "kill" -> {
                if (!a.toLowerCase(Locale.ROOT).startsWith("confirm")) {
                    return List.of("This cancels every open order and blocks all trading until reset.",
                            "Type /skybz kill confirm [reason] to do it.");
                }
                String reason = a.substring("confirm".length()).trim();
                return send("kill", reason.isEmpty() ? "kill switch from Minecraft" : reason);
            }
            case "token" -> {
                if (a.isEmpty()) {
                    return List.of(ctx.config.token.isEmpty() ? "No token set. Use /skybz token <ADMIN_TOKEN from .env>." : "A token is set.");
                }
                ctx.config.token = a;
                ctx.save();
                ctx.client.reset();
                return List.of("Token saved (in config/skybz/credentials.json). Connecting...");
            }
            case "url" -> {
                if (a.isEmpty()) {
                    return List.of("Backend: " + ctx.config.backendUrl);
                }
                if (!a.matches("(?i)(https?://)?[A-Za-z0-9.\\-\\[\\]:]+(/.*)?")) {
                    return List.of("That doesn't look like an address. Example: http://127.0.0.1:8090");
                }
                ctx.config.backendUrl = a;
                ctx.save();
                ctx.client.reset();
                return List.of("Backend set to " + ctx.config.backendUrl + ".");
            }
            case "hud" -> {
                boolean on = a.equalsIgnoreCase("on") || a.isEmpty() && !ctx.config.hudEnabled;
                if (a.equalsIgnoreCase("off")) {
                    on = false;
                }
                ctx.config.hudEnabled = on;
                ctx.save();
                return List.of("Overlay " + (on ? "on" : "off") + ".");
            }
            case "exec" -> {
                return exec(a);
            }
            default -> {
                List<String> out = new ArrayList<>();
                out.add("Unknown command. Try:");
                out.addAll(HELP);
                return out;
            }
        }
    }

    private List<String> exec(String a) {
        var x = ctx.executor;
        if (x == null) {
            return List.of("The executor is not available here.");
        }
        String[] w = a.toLowerCase(Locale.ROOT).split("\\s+");
        var c = ctx.config;
        switch (w[0]) {
            case "" -> {
                var link = ctx.link;
                var st = link == null ? null : link.status;
                List<String> out = new ArrayList<>();
                out.add("Executor: " + x.mode() + " - " + x.activity());
                out.add("Backend: " + (st == null ? "not reachable" : Boolean.TRUE.equals(st.live()) ? "LIVE" : "paper (sends nothing)")
                        + (st != null && st.fault() != null ? " - FAULT: " + st.fault() : ""));
                out.add(String.format(Locale.ROOT, "Your limits: %s per order, keep %s in the purse, %d commands an hour",
                        Format.coins(c.execMaxOrderCoins), Format.coins(c.execPurseReserve), c.execMaxCommandsPerHour));
                out.add("Recording menus: " + (x.journal().recording() ? "on" : "off"));
                return out;
            }
            case "off" -> {
                x.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.OFF);
                return List.of("Executor off.");
            }
            case "assist" -> {
                x.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.ASSIST);
                return List.of("Executor on, ASSIST: it opens the menus and fills them in; you click every final confirm.",
                        "Hypixel counts this kind of automation as macroing. Stay at the keyboard.");
            }
            case "auto" -> {
                if (w.length < 2 || !w[1].equals("confirm")) {
                    return List.of("AUTO clicks the final confirm itself, with real coins. Try ASSIST first.",
                            "Hypixel counts this as macroing (ban or wipe risk). Type /skybz exec auto confirm to turn it on.");
                }
                x.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.AUTO);
                return List.of("Executor on, AUTO. Press F10 or /skybz exec off to stop it.");
            }
            case "record" -> {
                boolean on = w.length < 2 ? !x.journal().recording() : w[1].equals("on");
                x.journal().setRecording(on);
                return List.of("Recording menus " + (on ? "on: open the Bazaar menus by hand, then check config/skybz/menus.log." : "off."));
            }
            case "maxorder", "reserve" -> {
                if (w.length < 2) {
                    return List.of("Give an amount, like 5m or 500k.");
                }
                Double v = Format.parseCoins(w[1]);
                if (v == null || v < 0) {
                    return List.of("Not an amount: " + w[1]);
                }
                if (w[0].equals("maxorder")) {
                    c.execMaxOrderCoins = v;
                } else {
                    c.execPurseReserve = v;
                }
                c.normalized();
                ctx.save();
                return List.of((w[0].equals("maxorder") ? "Most per order: " : "Purse reserve: ") + Format.coins(w[0].equals("maxorder") ? c.execMaxOrderCoins : c.execPurseReserve));
            }
            default -> {
                return List.of("Try /skybz exec, /skybz exec off | assist | auto confirm, /skybz exec record on | off.");
            }
        }
    }

    private List<String> send(String action, String reason) {
        String problem = connectionProblem();
        if (problem != null) {
            return List.of(problem);
        }
        ctx.client.control(action, reason).thenAccept(ctx.chat::add);
        return List.of("Sending " + action + "...");
    }

    /** Why commands can't reach the backend right now, or null. */
    String connectionProblem() {
        return switch (ctx.client.status) {
            case NO_TOKEN -> "No admin token. Use /skybz token <ADMIN_TOKEN from the backend's .env>.";
            case UNAUTHORIZED -> "The backend refused the token. Set it again with /skybz token <token>.";
            case OFFLINE -> "Can't reach the backend at " + ctx.config.backendUrl + " (" + ctx.client.lastError + ").";
            default -> null;
        };
    }

    List<String> status(long now) {
        String problem = connectionProblem();
        if (problem != null) {
            return List.of(problem);
        }
        Api.Orders o = ctx.client.orders;
        if (o == null) {
            return List.of("Connecting to " + ctx.config.backendUrl + "...");
        }
        Api.Manager m = o.manager();
        Api.Paper p = o.paper();
        List<String> out = new ArrayList<>();
        out.add(m.control().label() + (m.control().dryRun() ? " (paper trading)" : " (LIVE)")
                + (m.control().killed() && m.control().killReason() != null ? ": " + m.control().killReason() : ""));
        out.add("Equity " + Format.coins(p.equity()) + " (" + Format.signed(p.equity() - p.startedWith()) + "), purse " + Format.coins(p.purse())
                + ", committed " + Format.coins(m.committed()) + " of " + Format.coins(m.risk().budgetCap()));
        Api.Profit pr = ctx.client.profit;
        if (pr != null && pr.windows() != null && pr.windows().get("day") != null) {
            Api.Window d = pr.windows().get("day");
            out.add("Today: " + Format.signed(d.profit()) + " from " + d.flips() + " flips");
        }
        out.add(m.open().size() + " open flips, " + m.slotsUsed() + "/" + m.slots() + " order slots");
        for (Api.OpenFlip f : m.open().stream().limit(5).toList()) {
            out.add(" - " + Format.product(f.productId()) + ": " + f.state() + ", bought " + f.boughtItems() + "/" + f.buy().amount() + ", sold "
                    + f.sold());
        }
        if (ctx.client.status == BackendClient.Status.ONLINE && now - ctx.client.lastOk > 10_000) {
            out.add("(last update " + Format.ago(ctx.client.lastOk, now) + ")");
        }
        return out;
    }
}
