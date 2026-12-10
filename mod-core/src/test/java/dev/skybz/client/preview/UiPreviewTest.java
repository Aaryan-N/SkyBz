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
    void killConfirmationAndProblemsDraw() throws Exception {
        SkyBzUi ui = new SkyBzUi(connected("secret-token"));
        ui.ui.mouseClicked(W / 2.0 + 260 - 4 - 27, (H - 330) / 2.0 + 21 + 6 + 12, 0);
        ui.render(new Java2DCanvas(W, H, 2), W / 2.0 + 230, 60, System.currentTimeMillis());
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
    }
}
