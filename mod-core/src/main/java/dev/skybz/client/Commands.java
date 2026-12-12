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
            "/skybz exec - the executor as the engine sees it (SkyCoord runs it: /skyexec)",
            "/skybz exec record on | off - log Bazaar menus to config/skybz/menus.log",
            "/skybz exec maxorder | reserve <coins> - your own limits (the backend can't raise them)",
            "The executor's stop key (F10, SkyCoord) switches it off at once.");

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
        var x = ExecView.of(ctx.client.orders);
        if (x == null) {
            return List.of("The engine has not heard from the executor. SkyCoord runs it: /skyexec auto, or F9.");
        }
        List<String> out = new ArrayList<>();
        out.add("Executor (SkyCoord): " + x.mode() + " - " + x.activity());
        out.add("Engine: " + (Boolean.TRUE.equals(x.live()) ? "LIVE" : "paper (sends nothing)") + (x.fault() != null ? " - FAULT: " + x.fault() : ""));
        out.add("Switch it with /skyexec [auto | assist | off] or F8/F9/F10; settings in config/skycoord/bazaar.json.");
        return out;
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
