package dev.skybz.client.ui;

import static org.assertj.core.api.Assertions.assertThat;

import dev.skybz.client.ClientContext;
import dev.skybz.client.FakeBackend;
import dev.skybz.client.Hotkeys;
import dev.skybz.client.bazaar.BazaarMenu;
import dev.skybz.client.net.BackendClient;
import dev.skybz.client.net.Book;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BazaarOverlayTest {
    @TempDir
    Path dir;

    private FakeBackend fake;

    private ClientContext connected() {
        fake = new FakeBackend();
        ClientContext[] holder = new ClientContext[1];
        BackendClient client = new BackendClient(() -> holder[0].settings(), fake);
        holder[0] = new ClientContext(dir, () -> "Steve", client);
        holder[0].config.token = "secret-token";
        client.pollOnce(System.currentTimeMillis());
        return holder[0];
    }

    private static String text(List<BazaarOverlay.Line> lines) {
        StringBuilder b = new StringBuilder();
        for (BazaarOverlay.Line l : lines) {
            b.append(l.left()).append(" | ").append(l.right()).append('\n');
        }
        return b.toString();
    }

    /** A product from the fixture book with both sides. */
    private static Book.Product someProduct(ClientContext ctx) {
        return ctx.client.book.all().stream().filter(p -> p.bestBid() != null && p.bestAsk() != null).findFirst().orElseThrow();
    }

    @Test
    void productPageShowsTheFlipAndScore() {
        ClientContext ctx = connected();
        assertThat(ctx.client.book.size()).isGreaterThan(20);
        Book.Product p = someProduct(ctx);
        BazaarOverlay o = new BazaarOverlay(ctx);
        o.onMenu("Bazaar ➜ " + p.displayName(), List.of(new BazaarMenu.Slot(33, "View Graphs", List.of())), 0);
        assertThat(o.kind()).isEqualTo(BazaarMenu.Kind.PRODUCT);
        String s = text(o.build(System.currentTimeMillis()));
        assertThat(s).contains(p.displayName()).contains("Best buy order").contains("Per item, after tax").contains("SKYBZ");
        // The page asked the backend for the product's detail.
        ctx.client.pollOnce(System.currentTimeMillis());
        assertThat(fake.requests).anyMatch(r -> r.url().contains("/api/v1/products/" + p.id()));
    }

    @Test
    void manageOrdersMarksEachOrderAndRemembersTheClickedOne() {
        ClientContext ctx = connected();
        Book.Product p = someProduct(ctx);
        double behind = Standing0.round(p.bestBid() - 1);
        List<BazaarMenu.Slot> slots = new ArrayList<>();
        slots.add(new BazaarMenu.Slot(10, "BUY " + p.displayName(), List.of("Order amount: 64x", "Filled: 0/64",
                "Price per unit: " + behind + " coins")));
        slots.add(new BazaarMenu.Slot(11, "BUY " + p.displayName(), List.of("Order amount: 64x", "Filled: 64/64",
                "Price per unit: " + behind + " coins", "You have 64 items to claim!")));
        BazaarOverlay o = new BazaarOverlay(ctx);
        o.onMenu("Your Bazaar Orders", slots, 0);
        Theme t = Theme.of("Midnight", false, false);
        assertThat(o.highlight(10, t)).isEqualTo(Theme.alpha(t.negative, 0.45f));
        assertThat(o.highlight(11, t)).isEqualTo(Theme.alpha(t.info, 0.45f));
        assertThat(o.highlight(12, t)).isNull();
        assertThat(String.join("\n", o.tooltip(10))).contains("OUTBID").contains("Beat it at");
        assertThat(String.join("\n", o.tooltip(11))).contains("Flip Order");
        String s = text(o.build(0));
        assertThat(s).contains("Outbid | 1").contains("Filled | 1").contains("To claim | 64 items");
        assertThat(ctx.watch.all()).hasSize(2);

        o.onSlotClicked(11);
        o.onMenu("Order options", List.of(new BazaarMenu.Slot(11, "Cancel Order", List.of())), 0);
        assertThat(text(o.build(0))).contains("Flip Order at").contains("Profit, after tax");
    }

    @Test
    void priceScreensSuggestPricesWithMargins() {
        ClientContext ctx = connected();
        Book.Product p = someProduct(ctx);
        BazaarOverlay o = new BazaarOverlay(ctx);
        o.onMenu("Bazaar ➜ " + p.displayName(), List.of(new BazaarMenu.Slot(33, "View Graphs", List.of())), 0);
        o.onMenu("How much do you want to pay?", List.of(), 0);
        assertThat(text(o.build(0))).contains("Top (best + 0.1)").contains("Match best");
        o.onMenu("At what price are you selling?", List.of(), 0);
        assertThat(text(o.build(0))).contains("Top (best - 0.1)");
        o.onMenu("How many do you want?", List.of(), 0);
        assertThat(text(o.build(0))).contains("Buy order at");
        o.onMenu("Confirm Buy Order", List.of(new BazaarMenu.Slot(13, p.displayName(), List.of("Price per unit: " + p.bestBid() + " coins",
                "Order amount: 10x"))), 0);
        assertThat(text(o.build(0))).contains("Price per unit").contains("Standing");
        o.onClosed();
        assertThat(o.active()).isFalse();
    }

    @Test
    void overlaysCanBeSwitchedOff() {
        ClientContext ctx = connected();
        BazaarOverlay o = new BazaarOverlay(ctx);
        o.onMenu("Your Bazaar Orders", List.of(new BazaarMenu.Slot(10, "BUY Coal", List.of("Order amount: 64x", "Price per unit: 1 coins"))), 0);
        ctx.config.overlayHighlight = false;
        ctx.config.overlayTooltips = false;
        assertThat(o.highlight(10, Theme.of("Midnight", false, false))).isNull();
        assertThat(o.tooltip(10)).isEmpty();
        ctx.config.overlays = false;
        assertThat(o.active()).isFalse();
    }

    @Test
    void riskyHotkeysNeedASecondPress() {
        ClientContext ctx = connected();
        List<String> sent = new ArrayList<>();
        Hotkeys k = new Hotkeys(ctx, sent::add);
        assertThat(k.press(Hotkeys.Action.KILL, 1_000)).startsWith("Press again");
        assertThat(fake.posts()).isEmpty();
        assertThat(k.press(Hotkeys.Action.KILL, 6_000)).startsWith("Press again");
        assertThat(k.press(Hotkeys.Action.KILL, 7_000)).isEqualTo("Kill switch sent.");
        assertThat(fake.posts()).anyMatch(r -> r.body().contains("\"kill\""));
        k.press(Hotkeys.Action.OPEN_ORDERS, 8_000);
        assertThat(sent).containsExactly("managebazaarorders");
        int layout = ctx.config.hudLayout;
        k.press(Hotkeys.Action.CYCLE_HUD, 9_000);
        assertThat(ctx.config.hudLayout).isEqualTo((layout + 1) % 4);
        assertThat(k.press(Hotkeys.Action.EXEC_AUTO, 10_000)).isEqualTo("The executor is not available.");
    }

    @Test
    void windowScaleFollowsTheScreen() {
        assertThat(SkyBzUi.autoScale(1.5f, 400, 300)).isEqualTo(1.5f);
        assertThat(SkyBzUi.autoScale(0, 960, 540)).isEqualTo(1f);
        assertThat(SkyBzUi.autoScale(0, 480, 270)).isLessThan(1f);
        assertThat(SkyBzUi.autoScale(0, 1920, 1080)).isGreaterThan(1.5f);
    }

    @Test
    void strategyFieldsRoundTrip() {
        for (SkyBzUi.Field f : SkyBzUi.STRATEGY) {
            assertThat(f.key()).isNotBlank();
        }
        var pct = SkyBzUi.parse("4", SkyBzUi.Kind.PCT);
        assertThat(pct.getAsDouble()).isEqualTo(0.04);
        assertThat(SkyBzUi.show(pct, SkyBzUi.Kind.PCT)).isEqualTo("4");
        assertThat(SkyBzUi.parse("2.5m", SkyBzUi.Kind.COINS).getAsDouble()).isEqualTo(2_500_000);
        assertThat(SkyBzUi.parse("x", SkyBzUi.Kind.INT)).isNull();
        assertThat(SkyBzUi.parse("enchanted coal, wheat", SkyBzUi.Kind.LIST).toString()).isEqualTo("[\"ENCHANTED_COAL\",\"WHEAT\"]");
    }

    @Test
    void savingStrategySendsTheWholeObject() throws Exception {
        ClientContext ctx = connected();
        var change = new com.google.gson.JsonObject();
        change.addProperty("minMargin", 0.05);
        assertThat(ctx.client.putRisk(change).get()).isEqualTo("Settings saved");
        var put = fake.requests.stream().filter(r -> "PUT".equals(r.method())).findFirst().orElseThrow();
        assertThat(put.body()).contains("\"minMargin\":0.05").contains("\"budgetCap\"").contains("\"maxOpenOrders\"");
        assertThat(ctx.client.risk.get("minMargin").getAsDouble()).isEqualTo(0.05);
    }

    /** Standing's rounding, reachable from this package. */
    static final class Standing0 {
        static double round(double p) {
            return dev.skybz.client.bazaar.Standing.round(p);
        }
    }
}
