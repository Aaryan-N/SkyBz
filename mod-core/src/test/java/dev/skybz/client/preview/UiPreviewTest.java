package dev.skybz.client.preview;

import static org.assertj.core.api.Assertions.assertThat;

import dev.skybz.client.ClientContext;
import dev.skybz.client.FakeBackend;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.BackendClient;
import dev.skybz.client.ui.Hud;
import dev.skybz.client.ui.SkyBzUi;
import java.io.File;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Draws every page and the HUD with data captured from a real backend, on a Java2D canvas the size of a 1080p screen
 * at GUI scale 3. Fails on any exception; the PNGs land in build/previews for a look.
 */
class UiPreviewTest {
    @TempDir
    Path dir;

    private static final int W = 640;
    private static final int H = 360;

    private ClientContext connected(String token) {
        FakeBackend fake = new FakeBackend();
        ClientContext[] holder = new ClientContext[1];
        BackendClient client = new BackendClient(() -> holder[0].settings(), fake);
        holder[0] = new ClientContext(dir, () -> "Steve", client);
        holder[0].config.token = token;
        client.pollOnce(System.currentTimeMillis());
        return holder[0];
    }

    private static void save(Java2DCanvas c, String name) throws Exception {
        File out = new File("build/previews/" + name + ".png");
        out.getParentFile().mkdirs();
        ImageIO.write(c.image(), "png", out);
    }

    @Test
    void everyPageDraws() throws Exception {
        ClientContext ctx = connected("secret-token");
        SkyBzUi ui = new SkyBzUi(ctx);
        for (SkyBzUi.Page p : SkyBzUi.Page.values()) {
            ui.open(p.name());
            Java2DCanvas c = new Java2DCanvas(W, H, 2);
            // Two frames: scroll regions measure their content on the first.
            ui.render(c, 300, 120, System.currentTimeMillis());
            c = new Java2DCanvas(W, H, 2);
            ui.render(c, 300, 120, System.currentTimeMillis());
            assertThat(c.drawCalls).isGreaterThan(20);
            save(c, "window-" + p.name().toLowerCase());
        }
    }

    @Test
    void bigScreenAndBazaarOverlaysDraw() throws Exception {
        ClientContext ctx = connected("secret-token");
        SkyBzUi ui = new SkyBzUi(ctx);
        // A small screen (1080p at GUI scale 4): the sidebar and pages scroll instead of overflowing.
        ui.open("PACING");
        ui.render(new Java2DCanvas(480, 270, 2), 300, 120, System.currentTimeMillis());
        Java2DCanvas small = new Java2DCanvas(480, 270, 2);
        ui.render(small, 300, 120, System.currentTimeMillis());
        save(small, "small-pacing");
        for (String page : new String[] {"OVERVIEW", "MARKET", "SETTINGS"}) {
            ui.open(page);
            ui.render(new Java2DCanvas(1000, 560, 2), 300, 120, System.currentTimeMillis());
            Java2DCanvas c = new Java2DCanvas(1000, 560, 2);
            ui.render(c, 300, 120, System.currentTimeMillis());
            save(c, "big-" + page.toLowerCase());
        }
        var p = ctx.client.book.all().stream().filter(x -> x.bestBid() != null && x.bestAsk() != null).findFirst().orElseThrow();
        var overlay = new dev.skybz.client.ui.BazaarOverlay(ctx);
        java.util.Map<String, java.util.List<dev.skybz.client.bazaar.BazaarMenu.Slot>> menus = new java.util.LinkedHashMap<>();
        menus.put("Bazaar ➜ " + p.displayName(), java.util.List.of(new dev.skybz.client.bazaar.BazaarMenu.Slot(33, "View Graphs", java.util.List.of())));
        menus.put("Your Bazaar Orders", java.util.List.of(
                new dev.skybz.client.bazaar.BazaarMenu.Slot(10, "BUY " + p.displayName(), java.util.List.of("Order amount: 64x", "Filled: 10/64",
                        "Price per unit: " + (p.bestBid() - 1) + " coins")),
                new dev.skybz.client.bazaar.BazaarMenu.Slot(11, "SELL " + p.displayName(), java.util.List.of("Offer amount: 64x", "Filled: 0/64",
                        "Price per unit: " + p.bestAsk() + " coins"))));
        menus.put("How much do you want to pay?", java.util.List.of());
        for (var e : menus.entrySet()) {
            overlay.onMenu(e.getKey(), e.getValue(), 0);
            Java2DCanvas c = new Java2DCanvas(W, H, 2);
            int h = 114 + 6 * 18;
            var menu = new dev.skybz.client.ui.Rect((W - 176) / 2, (H - h) / 2, 176, h);
            c.fill(menu.x(), menu.y(), menu.right(), menu.bottom(), 0xFFC6C6C6);
            overlay.render(c, menu, System.currentTimeMillis());
            assertThat(c.drawCalls).isGreaterThan(10);
            save(c, "overlay-" + overlay.kind().name().toLowerCase());
        }
    }

    /** A game standing in SkyBlock with no menu open. */
    static final class IdleGame implements dev.skybz.client.exec.GamePort {
        public boolean ready() {
            return true;
        }

        public Menu menu() {
            return null;
        }

        public boolean clickSlot(Menu expected, int index) {
            return false;
        }

        public boolean writeSign(String text) {
            return false;
        }

        public void closeMenu() {}

        public void sendCommand(String command) {}

        public Double purse() {
            return 48_250_000.0;
        }

        public Boolean boosterCookie() {
            return true;
        }

        public boolean onSkyBlock() {
            return true;
        }

        public int inventoryCount(String productId, String name) {
            return 0;
        }

        public String playerName() {
            return "Steve";
        }
    }

    @Test
    void executorPageDraws() throws Exception {
        ClientContext ctx = connected("secret-token");
        var x = new dev.skybz.client.exec.BazaarExecutor(new IdleGame(), ctx::guards, s -> {}, dev.skybz.client.exec.Journal.none(), new java.util.Random(1));
        x.setMode(dev.skybz.client.exec.BazaarExecutor.Mode.ASSIST);
        x.tick(System.currentTimeMillis());
        ctx.executor = x;
        SkyBzUi ui = new SkyBzUi(ctx);
        ui.open("executor");
        Java2DCanvas c = new Java2DCanvas(W, H, 2);
        ui.render(c, 0, 0, System.currentTimeMillis());
        save(c, "window-executor");
        ui.confirmExec = "live";
        c = new Java2DCanvas(W, H, 2);
        ui.render(c, 0, 0, System.currentTimeMillis());
        save(c, "window-executor-confirm");
    }

    @Test
    void killConfirmationAndProblemsDraw() throws Exception {
        SkyBzUi ui = new SkyBzUi(connected("secret-token"));
        ui.confirmKill = true;
        Java2DCanvas c = new Java2DCanvas(W, H, 2);
        ui.render(c, 0, 0, System.currentTimeMillis());
        save(c, "window-kill-confirm");

        SkyBzUi noToken = new SkyBzUi(connected(""));
        c = new Java2DCanvas(W, H, 2);
        noToken.render(c, 0, 0, System.currentTimeMillis());
        save(c, "window-no-token");
    }

    @Test
    void hudDrawsInEveryCornerWithToasts() throws Exception {
        ClientContext ctx = connected("secret-token");
        long now = System.currentTimeMillis();
        ctx.client.newNotices.add(new Api.Notice(9, now, "sold", "ENCHANTED_GOLD", "F1", 812_345.0, "Flipped"));
        ctx.client.newNotices.add(new Api.Notice(10, now, "stopLoss", "WHEAT", "F2", -45_000.0, "Stop-loss"));
        ctx.tick(now);
        assertThat(ctx.toasts()).hasSize(2);
        Hud hud = new Hud(ctx);
        for (int corner = 0; corner < 4; corner++) {
            ctx.config.hudCorner = corner;
            Java2DCanvas c = new Java2DCanvas(W, H, 2);
            hud.render(c, now);
            assertThat(c.drawCalls).isGreaterThan(10);
            if (corner == 0 || corner == 3) {
                save(c, "hud-corner-" + corner);
            }
        }
        // Both sides, standing in for the SkyBlock scoreboard; and below the game's own when not replacing it.
        ctx.config.hudCorner = 0;
        ctx.sidebar = new ClientContext.Sidebar("SKYBLOCK", java.util.List.of("12/10/26 m11H", " ", "Late Spring 13th", "6:00pm", "\u23e3 Your Island",
                " ", "Purse: 648,967,262", "Bits: 126,678", " ", "www.hypixel.net"));
        assertThat(hud.replacesScoreboard()).isTrue();
        Java2DCanvas both = new Java2DCanvas(W, H, 2);
        hud.render(both, now);
        save(both, "hud-both-sides");
        ctx.config.hudReplaceScoreboard = false;
        ctx.config.hudOpacity = 40;
        Java2DCanvas below = new Java2DCanvas(W, H, 2);
        hud.render(below, now);
        save(below, "hud-below-scoreboard");
        // A menu open: nothing drawn, and the game's scoreboard comes back.
        ctx.config.hudReplaceScoreboard = true;
        Java2DCanvas menu = new Java2DCanvas(W, H, 2);
        hud.render(menu, now, true);
        assertThat(hud.replacesScoreboard()).isFalse();
    }
}
