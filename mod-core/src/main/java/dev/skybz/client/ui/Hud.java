package dev.skybz.client.ui;

import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import java.util.ArrayList;
import java.util.List;

/**
 * The on-screen overlay: mode and paper/live, equity, today's profit, slots and the first open flips with their
 * buy/sell progress, in a corner of the screen; toasts for sales, stop-losses, errors and kill switch changes stack
 * beside it. Draws only; takes no input.
 */
public final class Hud {
    private final ClientContext ctx;
    private final Ui ui = new Ui();

    public Hud(ClientContext ctx) {
        this.ctx = ctx;
    }

    public void render(Canvas c, long now) {
        boolean panel = ctx.config.hudEnabled;
        List<ClientContext.Toast> toasts = ctx.toasts();
        if (!panel && toasts.isEmpty()) {
            return;
        }
        ui.begin(c, Theme.of(ctx.config.theme, false, false), -1, -1, now);
        try {
            int corner = ctx.config.hudCorner;
            boolean right = corner == 1 || corner == 3;
            boolean bottom = corner >= 2;
            int w = 150;
            int x = right ? c.width() - w - 4 : 4;
            List<Rect> drawn = new ArrayList<>();
            int y = bottom ? c.height() - 4 : 4;
            if (panel) {
                int h = panelHeight();
                Rect r = new Rect(x, bottom ? y - h : y, w, h);
                drawPanel(r, now);
                drawn.add(r);
                y = bottom ? r.y() - 3 : r.bottom() + 3;
            }
            for (ClientContext.Toast t : toasts) {
                int h = 24;
                Rect r = new Rect(x, bottom ? y - h : y, w, h);
                drawToast(r, t, now);
                y = bottom ? r.y() - 3 : r.bottom() + 3;
            }
        } finally {
            ui.end();
        }
    }

    private List<Api.OpenFlip> rows() {
        Api.Orders o = ctx.client.orders;
        if (o == null || ctx.client.status != BackendClient.Status.ONLINE) {
            return List.of();
        }
        return o.manager().open().stream().limit(ctx.config.hudRows).toList();
    }

    int panelHeight() {
        if (ctx.client.status != BackendClient.Status.ONLINE || ctx.client.orders == null) {
            return 16;
        }
        List<Api.OpenFlip> rows = rows();
        return 36 + (rows.isEmpty() ? 0 : 3 + rows.size() * 15);
    }

    private void drawPanel(Rect r, long now) {
        Theme t = ui.t;
        ui.panel(r, t.overlay, t.border);
        int x = r.x() + 5;
        int y = r.y() + 4;
        ui.text("SkyBz", x, y, t.accent);
        Api.Orders o = ctx.client.orders;
        if (ctx.client.status != BackendClient.Status.ONLINE || o == null) {
            String s = switch (ctx.client.status) {
                case NO_TOKEN -> "set /skybz token";
                case UNAUTHORIZED -> "token refused";
                case OFFLINE -> "backend offline";
                default -> "connecting...";
            };
            ui.text(s, x + ui.width("SkyBz") + 6, y, ctx.client.status == BackendClient.Status.CONNECTING ? t.textDim : t.negative);
            return;
        }
        Api.Manager m = o.manager();
        Api.Control ctl = m.control();
        int bx = r.right() - 5;
        String paper = ctl.dryRun() ? "PAPER" : "LIVE";
        bx -= ui.badgeWidth(paper);
        ui.badge(bx, y - 1, paper, ctl.dryRun() ? t.warning : t.negative);
        String mode = ctl.label();
        bx -= ui.badgeWidth(mode) + 3;
        ui.badge(bx, y - 1, mode, ctl.killed() ? t.negative : ctl.running() ? t.positive : "paused".equals(ctl.mode()) ? t.warning : t.textDim);
        y += 12;
        Api.Paper p = o.paper();
        double gain = p.equity() - p.startedWith();
        ui.text(Format.coins(p.equity()), x, y, t.text);
        ui.textRight(Format.signed(gain), r.right() - 5, y, t.signed(gain));
        y += 10;
        Api.Profit pr = ctx.client.profit;
        Api.Window day = pr == null || pr.windows() == null ? null : pr.windows().get("day");
        String today = day == null ? "Today -" : "Today " + Format.signed(day.profit());
        ui.text(today, x, y, day == null ? t.textDim : t.signed(day.profit()));
        ui.textRight(m.slotsUsed() + "/" + m.slots() + " slots", r.right() - 5, y, t.textDim);
        y += 11;
        List<Api.OpenFlip> rows = rows();
        if (rows.isEmpty()) {
            return;
        }
        ui.hline(r.x() + 3, r.right() - 3, y, t.border);
        y += 3;
        int half = (r.w() - 14) / 2;
        for (Api.OpenFlip f : rows) {
            String name = Format.product(f.productId());
            int color = f.stopLoss() ? t.negative : "selling".equals(f.state()) ? t.text : t.textDim;
            ui.text(ui.fit(name, r.w() - 10), x, y, color);
            Api.Order b = f.buy();
            ui.meter(new Rect(x, y + 10, half, 2), b.amount() == 0 ? 0 : b.filled() / (double) b.amount(), t.accent);
            ui.meter(new Rect(x + half + 4, y + 10, half, 2), f.boughtItems() == 0 ? 0 : f.sold() / (double) f.boughtItems(), t.positive);
            y += 15;
        }
    }

    private void drawToast(Rect r, ClientContext.Toast toast, long now) {
        Theme t = ui.t;
        int color = switch (toast.tone()) {
            case GOOD -> t.positive;
            case BAD -> t.negative;
            case WARN -> t.warning;
            case INFO -> t.info;
        };
        // Fade out over the last half second.
        float a = Math.max(0f, Math.min(1f, (toast.until() - now) / 500f));
        ui.panel(r, Theme.alpha(t.overlay, a), Theme.alpha(color, a));
        ui.text(ui.fit(toast.title(), r.w() - 10), r.x() + 5, r.y() + 4, Theme.alpha(color, a));
        ui.text(ui.fit(toast.body() == null ? "" : toast.body(), r.w() - 10), r.x() + 5, r.y() + 14, Theme.alpha(t.text, a));
    }
}
