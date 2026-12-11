package dev.skybz.client.bazaar;

import static org.assertj.core.api.Assertions.assertThat;

import dev.skybz.client.net.Book;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Hypixel's Bazaar wording, as other Bazaar mods read it too; the order and standing logic built on it. */
class BazaarMenuTest {
    static BazaarMenu.Slot slot(int i, String name, String... lore) {
        return new BazaarMenu.Slot(i, name, List.of(lore));
    }

    static Book book(Book.Product... products) {
        java.util.HashMap<String, Book.Product> m = new java.util.HashMap<>();
        for (Book.Product p : products) {
            m.put(p.id(), p);
        }
        return new Book(1000, m);
    }

    static Book.Product coal(double bid, int bidOrders, double ask, int askOrders) {
        return new Book.Product("ENCHANTED_COAL", "Enchanted Coal", new Book.Level(bid, bidOrders, 640), new Book.Level(bid - 1, 1, 64),
                new Book.Level(ask, askOrders, 320), new Book.Level(ask + 1, 2, 64), 900, 1200);
    }

    @Test
    void classifiesTheBazaarMenus() {
        assertThat(BazaarMenu.classify("Your Bazaar Orders", List.of())).isEqualTo(BazaarMenu.Kind.ORDERS);
        assertThat(BazaarMenu.classify("Co-op Bazaar Orders", List.of())).isEqualTo(BazaarMenu.Kind.ORDERS);
        assertThat(BazaarMenu.classify("Order options", List.of())).isEqualTo(BazaarMenu.Kind.ORDER_OPTIONS);
        assertThat(BazaarMenu.classify("How many do you want?", List.of())).isEqualTo(BazaarMenu.Kind.AMOUNT);
        assertThat(BazaarMenu.classify("How much do you want to pay?", List.of())).isEqualTo(BazaarMenu.Kind.BUY_PRICE);
        assertThat(BazaarMenu.classify("At what price are you selling?", List.of())).isEqualTo(BazaarMenu.Kind.SELL_PRICE);
        assertThat(BazaarMenu.classify("Confirm Buy Order", List.of())).isEqualTo(BazaarMenu.Kind.CONFIRM_BUY);
        assertThat(BazaarMenu.classify("Confirm Sell Offer", List.of())).isEqualTo(BazaarMenu.Kind.CONFIRM_SELL);
        assertThat(BazaarMenu.classify("§6Coal ➜ Enchanted Coal", List.of(slot(33, "View Graphs")))).isEqualTo(BazaarMenu.Kind.PRODUCT);
        assertThat(BazaarMenu.classify("Bazaar ➜ Mining", List.of(slot(11, "Coal")))).isEqualTo(BazaarMenu.Kind.CATEGORY);
        assertThat(BazaarMenu.classify("Auctions Browser", List.of())).isEqualTo(BazaarMenu.Kind.NONE);
        assertThat(BazaarMenu.productName("Coal ➜ Enchanted Coal")).isEqualTo("Enchanted Coal");
    }

    @Test
    void readsOrdersFromManageOrders() {
        var buy = slot(10, "§a§lBUY Enchanted Coal", "§8Worth 52k coins", "", "§7Order amount: §a160§7x", "§7Filled: §6100§7/160 §a62%", "",
                "§7Price per unit: §6325.5 coins", "", "§7Customers:", "§8- §a64§7x Steve", "", "§eYou have §a100 items §eto claim!");
        var sell = slot(11, "§6§lSELL Mithril", "§7Offer amount: §a2,304§7x", "§7Filled: §61.2k§7/2.3k", "§7Price per unit: §61,234.5 coins",
                "§eYou have §61,480,000 coins §eto claim!");
        var glass = slot(12, "§7Go Back");
        List<BazaarMenu.Order> orders = BazaarMenu.orders(List.of(buy, sell, glass));
        assertThat(orders).hasSize(2);
        BazaarMenu.Order b = orders.get(0);
        assertThat(b.side()).isEqualTo(BazaarMenu.Side.BUY);
        assertThat(b.name()).isEqualTo("Enchanted Coal");
        assertThat(b.amount()).isEqualTo(160);
        assertThat(b.filled()).isEqualTo(100);
        assertThat(b.price()).isEqualTo(325.5);
        assertThat(b.toClaimItems()).isEqualTo(100);
        assertThat(b.fullyFilled()).isFalse();
        BazaarMenu.Order s = orders.get(1);
        assertThat(s.side()).isEqualTo(BazaarMenu.Side.SELL);
        assertThat(s.amount()).isEqualTo(2304);
        assertThat(s.filled()).isEqualTo(1200);
        assertThat(s.price()).isEqualTo(1234.5);
        assertThat(s.toClaimCoins()).isEqualTo(1_480_000);
    }

    @Test
    void standingFollowsTheTopOfTheBook() {
        // Our buy at 100 with others at 100: matched; alone at 100: top (watch the level below); behind 101: outbid.
        assertThat(Standing.of(BazaarMenu.Side.BUY, 100, false, coal(100, 3, 120, 1)).state()).isEqualTo(Standing.State.MATCHED);
        Standing alone = Standing.of(BazaarMenu.Side.BUY, 100, false, coal(100, 1, 120, 1));
        assertThat(alone.state()).isEqualTo(Standing.State.TOP);
        assertThat(alone.best()).isEqualTo(99);
        Standing out = Standing.of(BazaarMenu.Side.BUY, 100, false, coal(101.5, 1, 120, 1));
        assertThat(out.state()).isEqualTo(Standing.State.OUTBID);
        assertThat(out.gap()).isEqualTo(1.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(out.beat()).isEqualTo(101.6);
        // Just placed above the last data: top.
        assertThat(Standing.of(BazaarMenu.Side.BUY, 102, false, coal(101.5, 1, 120, 1)).state()).isEqualTo(Standing.State.TOP);
        // Sell offers: lower is better.
        Standing so = Standing.of(BazaarMenu.Side.SELL, 121, false, coal(100, 1, 120, 2));
        assertThat(so.state()).isEqualTo(Standing.State.OUTBID);
        assertThat(so.beat()).isEqualTo(119.9);
        assertThat(Standing.of(BazaarMenu.Side.SELL, 119.9, false, coal(100, 1, 120, 2)).state()).isEqualTo(Standing.State.TOP);
        assertThat(Standing.of(BazaarMenu.Side.SELL, 1, true, null).state()).isEqualTo(Standing.State.FILLED);
        assertThat(Standing.of(BazaarMenu.Side.SELL, 1, false, null).state()).isEqualTo(Standing.State.UNKNOWN);
    }

    @Test
    void flipMathTaxesOnlyTheSale() {
        assertThat(FlipMath.net(100, 110, 1.25)).isEqualTo(110 * 0.9875 - 100, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(FlipMath.breakEven(100, 1.25)).isEqualTo(101.3);
        FlipMath.Quote q = FlipMath.quote(coal(100, 1, 120, 1), 1.25);
        assertThat(q.buyAt()).isEqualTo(100.1);
        assertThat(q.sellAt()).isEqualTo(119.9);
        assertThat(q.flowPerHour()).isEqualTo(900);
    }

    @Test
    void bookFindsProductsByTheirMenuName() {
        Book b = Book.parse("{\"lastUpdated\":5,\"products\":[{\"i\":\"ENCHANTED_COAL\",\"n\":\"Enchanted Coal\",\"b\":[[10,2,640],null],"
                + "\"a\":[[12,1,100],[12.1,3,5]],\"s\":10,\"u\":20},{\"i\":\"ESSENCE_ICE\",\"n\":null,\"b\":[],\"a\":[],\"s\":0,\"u\":0},{\"bad\":1}]}");
        assertThat(b.size()).isEqualTo(2);
        assertThat(b.byName("§aEnchanted Coal").id()).isEqualTo("ENCHANTED_COAL");
        assertThat(b.byName("essence ice").id()).isEqualTo("ESSENCE_ICE");
        Book.Product c = b.get("enchanted_coal");
        assertThat(c.bestBid()).isEqualTo(10);
        assertThat(c.bid2()).isNull();
        assertThat(c.ask2().orders()).isEqualTo(3);
    }

    @Test
    void watchAlertsWhenOutbidAndWhenFilled() {
        OrderWatch w = new OrderWatch();
        Book start = book(coal(100, 1, 120, 1));
        w.replace(BazaarMenu.orders(List.of(slot(10, "BUY Enchanted Coal", "Order amount: 160x", "Filled: 0/160",
                "Price per unit: 100.0 coins"))), start, 1);
        assertThat(w.all()).hasSize(1);
        assertThat(w.all().get(0).standing().state()).isEqualTo(Standing.State.TOP);
        // Same snapshot: checked once only.
        assertThat(w.check(start)).isEmpty();
        Book outbid = new Book(2000, Map.of("ENCHANTED_COAL", coal(100.5, 1, 120, 1)));
        var alerts = w.check(outbid);
        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).kind()).isEqualTo(OrderWatch.Kind.OUTBID);
        assertThat(alerts.get(0).text()).contains("100.6");
        assertThat(w.check(new Book(3000, Map.of("ENCHANTED_COAL", coal(100.5, 1, 120, 1))))).isEmpty();
        var back = w.check(new Book(4000, Map.of("ENCHANTED_COAL", coal(100, 1, 120, 1))));
        assertThat(back).extracting(OrderWatch.Alert::kind).containsExactly(OrderWatch.Kind.BACK_ON_TOP);

        assertThat(w.onChat("§6[Bazaar] §r§7§7Buy Order Setup! §r§a64§r§7x §r§fCoal§r§7 for §r§6300.0 coins§r§7.", start, 5)).isNull();
        assertThat(w.all()).hasSize(2);
        var filled = w.onChat("[Bazaar] Your Buy Order for 64x Coal was filled!", start, 6);
        assertThat(filled.kind()).isEqualTo(OrderWatch.Kind.FILLED);
        assertThat(w.all().stream().filter(x -> x.name().equals("Coal")).findFirst().orElseThrow().standing().state())
                .isEqualTo(Standing.State.FILLED);
    }
}
