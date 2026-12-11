package dev.skybz.client.exec;

import static org.junit.jupiter.api.Assertions.*;

import dev.skybz.client.exec.BazaarExecutor.Guards;
import dev.skybz.client.exec.BazaarExecutor.Mode;
import dev.skybz.client.exec.GamePort.Menu;
import dev.skybz.client.exec.GamePort.Slot;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BazaarExecutorTest {
    static final String NAME = "Enchanted Diamond";

    /** A small Bazaar: the menus the executor walks through, with the words in {@link BazaarText}. */
    static final class FakeGame implements GamePort {
        record Order(String side, double price, long amount, long filled, long claimed) {}

        Menu menu;
        int container = 1;
        int revision;
        String stage = "";
        long typedAmount;
        double typedPrice;
        double purse = 50_000_000;
        int inventory;
        /** Shown on the confirm screen instead of the typed price (a screen that doesn't match). */
        Double confirmPriceOverride;
        boolean swallowSetup;
        final List<Order> orders = new ArrayList<>();
        final List<String> clicked = new ArrayList<>();
        BazaarExecutor x;

        /** /bz NAME shows search results first. */
        boolean searchFirst;
        int free = 20;
        final List<String> commands = new ArrayList<>();

        private Slot slot(int i, String name, String... lore) {
            return new Slot(i, name, List.of(lore), null, false, 1);
        }

        private void open(String title, Slot... slots) {
            menu = new Menu(title, ++container, ++revision, List.of(slots), false);
        }

        private void sign(String stage) {
            this.stage = stage;
            menu = new Menu("", -1, ++revision, List.of(), true);
        }

        @Override
        public boolean ready() {
            return true;
        }

        @Override
        public Menu menu() {
            return menu;
        }

        @Override
        public boolean clickSlot(Menu expected, int index) {
            if (menu == null || menu.containerId() != expected.containerId() || menu.revision() != expected.revision()) {
                return false;
            }
            Slot s = menu.slots().stream().filter(z -> z.index() == index).findFirst().orElseThrow();
            clicked.add(s.name());
            if (menu.title().startsWith("Bazaar ➜ \"") && s.name().equals(NAME)) {
                open("Mining ➜ " + NAME, slot(10, BazaarText.CREATE_BUY_ORDER), slot(11, BazaarText.CREATE_SELL_OFFER), slot(12, BazaarText.SELL_INSTANTLY),
                        slot(13, NAME));
                return true;
            }
            switch (s.name()) {
                case BazaarText.CREATE_BUY_ORDER -> open("How many do you want?", slot(0, "Buy a stack!"), slot(1, BazaarText.CUSTOM_AMOUNT));
                case BazaarText.CREATE_SELL_OFFER -> {
                    stage = "sell";
                    open("At what price are you selling?", slot(0, "Same as Best Offer"), slot(1, BazaarText.CUSTOM_PRICE));
                }
                case BazaarText.CUSTOM_AMOUNT -> sign("amount");
                case BazaarText.CUSTOM_PRICE -> sign(stage.equals("sell") ? "sellPrice" : "price");
                case "Buy Order", "Sell Offer" -> {
                    boolean buy = s.name().equals("Buy Order");
                    long amount = buy ? typedAmount : inventory;
                    orders.add(new Order(buy ? "BUY" : "SELL", typedPrice, amount, 0, 0));
                    if (buy) {
                        purse -= typedPrice * amount;
                    } else {
                        inventory = 0;
                    }
                    menu = null;
                    if (!swallowSetup) {
                        x.onChat("§6[Bazaar] §r" + (buy ? "Buy Order" : "Sell Offer") + " Setup! " + amount + "x " + NAME + " for " + (long) (typedPrice * amount) + " coins.");
                    }
                }
                case BazaarText.MANAGE_ORDERS -> openOrders();
                case BazaarText.FLIP_ORDER -> sign("flip");
                case BazaarText.CANCEL_ORDER -> {
                    Order o = orders.remove(selected);
                    menu = null;
                    if (o.side().equals("SELL")) {
                        inventory += (int) (o.amount() - o.filled());
                    }
                    x.onChat("[Bazaar] Cancelled! Refunded stuff from cancelling " + (o.side().equals("BUY") ? "Buy Order" : "Sell Offer") + "!");
                }
                default -> {
                    if (s.name().startsWith("BUY ") || s.name().startsWith("SELL ")) {
                        int i = index;
                        Order o = orders.get(i);
                        long claimable = o.filled() - o.claimed();
                        if (claimable > 0) {
                            if (o.side().equals("BUY")) {
                                x.onChat("[Bazaar] Claimed " + claimable + "x " + NAME + " worth " + (long) (claimable * o.price()) + " coins bought for " + o.price() + " each!");
                                inventory += (int) claimable;
                            } else {
                                x.onChat("[Bazaar] Claimed " + (long) (claimable * o.price()) + " coins from selling " + claimable + "x " + NAME + " at " + o.price() + " each!");
                            }
                            orders.set(i, new Order(o.side(), o.price(), o.amount(), o.filled(), o.filled()));
                            if (o.filled() == o.amount()) {
                                orders.remove(i);
                            }
                            openOrders();
                        } else {
                            selected = i;
                            open("Order options", slot(0, BazaarText.CANCEL_ORDER));
                        }
                    }
                }
            }
            return true;
        }

        int selected = -1;

        @Override
        public boolean rightClickSlot(Menu expected, int index) {
            if (menu == null || menu.containerId() != expected.containerId() || menu.revision() != expected.revision()) {
                return false;
            }
            clicked.add("right:" + index);
            selected = index;
            Order o = orders.get(index);
            boolean full = o.side().equals("BUY") && o.filled() == o.amount();
            open("Order options", slot(11, BazaarText.CANCEL_ORDER),
                    slot(15, BazaarText.FLIP_ORDER, full ? "Click to flip!" : "This order can't be flipped until it's filled."));
            return true;
        }

        private void openOrders() {
            List<Slot> slots = new ArrayList<>();
            for (int i = 0; i < orders.size(); i++) {
                Order o = orders.get(i);
                slots.add(slot(i, o.side() + " " + NAME,
                        (o.side().equals("BUY") ? "Order amount: " : "Offer amount: ") + o.amount() + "x",
                        "Filled: " + o.filled() + "/" + o.amount(),
                        "Price per unit: " + String.format(Locale.ROOT, "%,.1f", o.price()) + " coins"));
            }
            menu = new Menu("Your Bazaar Orders", ++container, ++revision, slots, false);
        }

        @Override
        public boolean writeSign(String text) {
            if (menu == null || !menu.sign()) {
                return false;
            }
            switch (stage) {
                case "amount" -> {
                    typedAmount = Long.parseLong(text);
                    stage = "buy";
                    open("How much do you want to pay?", slot(0, "Same as Top Order"), slot(1, BazaarText.CUSTOM_PRICE));
                }
                case "price", "sellPrice" -> {
                    typedPrice = Double.parseDouble(text);
                    boolean buy = stage.equals("price");
                    long amount = buy ? typedAmount : inventory;
                    double shown = confirmPriceOverride != null ? confirmPriceOverride : typedPrice;
                    open(buy ? "Confirm Buy Order" : "Confirm Sell Offer",
                            slot(13, buy ? "Buy Order" : "Sell Offer",
                                    NAME,
                                    "Price per unit: " + String.format(Locale.ROOT, "%,.1f", shown) + " coins",
                                    (buy ? "Order amount: " : "Selling: ") + String.format(Locale.ROOT, "%,d", amount) + "x",
                                    "Total price: " + String.format(Locale.ROOT, "%,.0f", shown * amount) + " coins"));
                }
                case "flip" -> {
                    Order o = orders.get(selected);
                    long n = o.filled() - o.claimed();
                    orders.set(selected, new Order("SELL", Double.parseDouble(text), n, 0, 0));
                    menu = null;
                    x.onChat("§6[Bazaar] §rOrder Flipped! " + n + "x " + NAME + " for 1,234.0 coins of total expected profit.");
                }
                default -> fail("unexpected sign");
            }
            return true;
        }

        @Override
        public void closeMenu() {
            menu = null;
        }

        @Override
        public int freeSlots() {
            return free;
        }

        @Override
        public void sendCommand(String command) {
            commands.add(command);
            if (command.equals("pickupstash")) {
                return;
            }
            if (command.equals("bz")) {
                open("Bazaar ➜ Farming", slot(50, BazaarText.MANAGE_ORDERS));
            } else if (command.equals("bz " + NAME) && searchFirst) {
                // As Hypixel does for many names: search results first, the product one click away.
                open("Bazaar ➜ \"" + NAME + "\"", slot(10, "Enchanted Diamond Block"), slot(11, NAME));
            } else if (command.equals("bz " + NAME)) {
                open("Mining ➜ " + NAME, slot(10, BazaarText.CREATE_BUY_ORDER), slot(11, BazaarText.CREATE_SELL_OFFER), slot(12, BazaarText.SELL_INSTANTLY), slot(13, NAME));
            } else {
                fail("unexpected command " + command);
            }
        }

        @Override
        public Double purse() {
            return purse;
        }

        @Override
        public Boolean boosterCookie() {
            return true;
        }

        @Override
        public boolean onSkyBlock() {
            return true;
        }

        @Override
        public int inventoryCount(String productId, String name) {
            return inventory;
        }

        @Override
        public String playerName() {
            return "Tester";
        }
    }

    FakeGame game = new FakeGame();
    List<String> said = new ArrayList<>();
    Guards guards = new Guards(5_000_000, 1_000_000, 400);
    BazaarExecutor x = new BazaarExecutor(game, () -> guards, said::add, Journal.none(), new Random(1));
    long now = 1_000;

    {
        game.x = x;
    }

    static Exec.Command cmd(long seq, String kind, String side, double price, long amount) {
        return new Exec.Command(seq, kind, "F1", "F1-b", "ENCHANTED_DIAMOND", NAME, side, price, null, amount, 0L, "buy".equals(side) ? price * amount : null, 0, null);
    }

    /** Ticks until the executor answers (or 2 minutes of game time pass). */
    Exec.Result run(Exec.Command c) {
        x.tick(now);
        x.offer(c);
        for (int i = 0; i < 2_400; i++) {
            now += 50;
            x.tick(now);
            Exec.Result r = x.results.poll();
            if (r != null) {
                return r;
            }
        }
        throw new AssertionError("no answer; doing " + x.activity());
    }

    @Test
    void places_a_buy_order_in_auto() {
        x.setMode(Mode.AUTO);
        Exec.Result r = run(cmd(1, "place", "buy", 100.1, 10_000));
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(10_000L, r.placed());
        assertEquals(List.of(new FakeGame.Order("BUY", 100.1, 10_000, 0, 0)), game.orders);
        assertNull(game.menu, "menus are closed afterwards");
        assertTrue(game.clicked.contains("Buy Order"));
    }

    @Test
    void assist_leaves_the_final_click_to_the_player() {
        x.setMode(Mode.ASSIST);
        x.tick(now);
        x.offer(cmd(1, "place", "buy", 100.1, 10_000));
        for (int i = 0; i < 200 && said.stream().noneMatch(z -> z.contains("click to confirm")); i++) {
            now += 50;
            x.tick(now);
        }
        assertNotNull(game.menu);
        assertFalse(game.clicked.contains("Buy Order"));
        assertTrue(said.stream().anyMatch(s -> s.contains("click to confirm")));
        // The player clicks Confirm.
        game.clickSlot(game.menu, 13);
        Exec.Result r = null;
        for (int i = 0; i < 100 && r == null; i++) {
            now += 50;
            x.tick(now);
            r = x.results.poll();
        }
        assertNotNull(r);
        assertEquals("done", r.outcome());
    }

    @Test
    void assist_closing_without_confirming_is_unknown_not_rejected() {
        x.setMode(Mode.ASSIST);
        x.tick(now);
        x.offer(cmd(1, "place", "buy", 100.1, 10_000));
        for (int i = 0; i < 200 && said.stream().noneMatch(z -> z.contains("click to confirm")); i++) {
            now += 50;
            x.tick(now);
        }
        game.closeMenu();
        Exec.Result r = run(cmd(1, "place", "buy", 100.1, 10_000));
        assertEquals("unknown", r.outcome());
    }

    @Test
    void picks_up_the_stash_between_commands_when_there_is_room() {
        x.setMode(Mode.AUTO);
        game.free = 2;
        x.onChat("§eYou have §a120 §ematerials stashed away!");
        for (int i = 0; i < 40; i++) {
            now += 50;
            x.tick(now);
        }
        assertEquals(120, x.stash);
        assertFalse(game.commands.contains("pickupstash"), "no room: it waits");
        game.free = 10;
        for (int i = 0; i < 40; i++) {
            now += 50;
            x.tick(now);
        }
        assertEquals(1, game.commands.stream().filter("pickupstash"::equals).count());
        x.onChat("You picked up all items from your material stash!");
        now += 50;
        x.tick(now);
        assertEquals(0, x.stash);
        // Nothing stashed: no more pickups.
        now += BazaarExecutor.STASH_RETRY_MS + 1;
        x.tick(now);
        assertEquals(1, game.commands.stream().filter("pickupstash"::equals).count());
    }

    @Test
    void stash_messages_are_read() {
        assertEquals(12L, BazaarText.stash("You have 12 items stashed away!"));
        assertEquals(1_204L, BazaarText.stash("You have 1,204 materials stashed away!"));
        assertEquals(5L, BazaarText.stash("You still have 5 materials totalling 2 types of materials in there!"));
        assertEquals(0L, BazaarText.stash("You picked up all items from your item stash!"));
        assertEquals(-1L, BazaarText.stash("One or more items didn't fit in your inventory and were added to your material stash! Click here to pick them up!"));
        assertNull(BazaarText.stash("[Bazaar] Claimed 64x Coal"));
        assertTrue(BazaarText.stashBlocked("Couldn't unstash your material stash! Your inventory is full!"));
    }

    @Test
    void a_buy_claim_into_a_full_inventory_is_refused_without_clicking() {
        x.setMode(Mode.AUTO);
        game.free = 0;
        Exec.Result r = run(cmd(1, "claim", "buy", 100, 64));
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("inventory is full"), r.reason());
        assertTrue(game.clicked.isEmpty());
    }

    @Test
    void own_limits_refuse_before_touching_the_game() {
        x.setMode(Mode.AUTO);
        Exec.Result r = run(cmd(1, "place", "buy", 1000, 10_000));
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("above your limit"), r.reason());
        game.purse = 1_500_000;
        r = run(cmd(2, "place", "buy", 100, 10_000));
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("reserve"), r.reason());
        assertTrue(game.clicked.isEmpty());
        assertTrue(game.orders.isEmpty());
    }

    @Test
    void a_confirm_screen_that_does_not_match_is_never_clicked() {
        x.setMode(Mode.AUTO);
        game.confirmPriceOverride = 120.0;
        Exec.Result r = run(cmd(1, "place", "buy", 100.1, 10_000));
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("120.0"), r.reason());
        assertTrue(game.orders.isEmpty());
        assertNull(game.menu);
    }

    @Test
    void no_setup_message_after_the_click_is_unknown() {
        x.setMode(Mode.AUTO);
        game.swallowSetup = true;
        Exec.Result r = run(cmd(1, "place", "buy", 100.1, 10_000));
        assertEquals("unknown", r.outcome());
    }

    static Exec.Command flipCmd(double sellAt) {
        return new Exec.Command(1, "flip", "F1", "F1-b", "ENCHANTED_DIAMOND", NAME, "buy", 100.1, sellAt, 1_000L, 0L, null, 0, null);
    }

    @Test
    void flip_order_lists_a_filled_buy_order_without_claiming() {
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 100.1, 1_000, 1_000, 0));
        Exec.Result r = run(flipCmd(119.9));
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(1_000L, r.placed());
        assertEquals(List.of(new FakeGame.Order("SELL", 119.9, 1_000, 0, 0)), game.orders);
        assertEquals(0, game.inventory, "nothing claimed into the inventory");
        assertTrue(game.clicked.contains("right:0"), "opened with a right click");
        assertFalse(game.clicked.contains("BUY " + NAME), "never left-clicked (that would claim)");
    }

    @Test
    void flip_order_refuses_a_part_filled_order() {
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 100.1, 1_000, 400, 0));
        Exec.Result r = run(flipCmd(119.9));
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("not completely filled"), r.reason());
        assertEquals("BUY", game.orders.get(0).side());
    }

    @Test
    void flip_order_in_assist_waits_for_the_player() {
        x.setMode(Mode.ASSIST);
        game.orders.add(new FakeGame.Order("BUY", 100.1, 1_000, 1_000, 0));
        x.tick(now);
        x.offer(flipCmd(119.9));
        for (int i = 0; i < 200 && said.stream().noneMatch(z -> z.contains("Click Flip Order")); i++) {
            now += 50;
            x.tick(now);
        }
        assertTrue(said.stream().anyMatch(z -> z.contains("119.9")), String.valueOf(said));
        assertFalse(game.clicked.contains(BazaarText.FLIP_ORDER));
        // The player clicks Flip Order and types the price.
        game.clickSlot(game.menu, 15);
        game.writeSign("119.9");
        Exec.Result r = null;
        for (int i = 0; i < 200 && r == null; i++) {
            now += 50;
            x.tick(now);
            r = x.results.poll();
        }
        assertNotNull(r);
        assertEquals("done", r.outcome(), r.reason());
    }

    @Test
    void cancel_claims_first_then_cancels() {
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 100.1, 10_000, 3_000, 0));
        Exec.Result r = run(cmd(1, "cancel", "buy", 100.1, 10_000));
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(3_000L, r.filled());
        assertEquals(3_000L, r.claimed());
        assertTrue(game.orders.isEmpty());
        assertEquals(3_000, game.inventory);
    }

    @Test
    void reprice_cancels_and_places_what_is_left() {
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 100.1, 10_000, 2_500, 0));
        var c = new Exec.Command(1, "reprice", "F1", "F1-b", "ENCHANTED_DIAMOND", NAME, "buy", 100.1, 100.5, 10_000L, 0L, 100.5 * 10_000, 0, null);
        Exec.Result r = run(c);
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(7_500L, r.placed());
        assertEquals(2_500L, r.claimed());
        assertEquals(List.of(new FakeGame.Order("BUY", 100.5, 7_500, 0, 0)), game.orders);
    }

    @Test
    void reprice_reaches_the_product_through_search_results_after_cancelling() {
        // The cancel clicks several times first; the search result must still be clicked afterwards.
        game.searchFirst = true;
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 100.1, 10_000, 2_500, 0));
        var c = new Exec.Command(1, "reprice", "F1", "F1-b", "ENCHANTED_DIAMOND", NAME, "buy", 100.1, 100.5, 10_000L, 0L, 100.5 * 10_000, 0, null);
        Exec.Result r = run(c);
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(List.of(new FakeGame.Order("BUY", 100.5, 7_500, 0, 0)), game.orders);
    }

    @Test
    void sell_offer_needs_exactly_the_items_in_the_inventory() {
        x.setMode(Mode.AUTO);
        game.inventory = 1_200;
        Exec.Result r = run(cmd(1, "place", "sell", 119.9, 1_000));
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("1200"), r.reason());
        game.inventory = 1_000;
        r = run(cmd(2, "place", "sell", 119.9, 1_000));
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(List.of(new FakeGame.Order("SELL", 119.9, 1_000, 0, 0)), game.orders);
    }

    @Test
    void sell_offer_may_take_in_the_flips_own_held_items() {
        x.setMode(Mode.AUTO);
        game.inventory = 1_200;
        Exec.Command c = cmd(1, "place", "sell", 119.9, 1_000);
        c = new Exec.Command(c.seq(), c.kind(), c.flipId(), c.orderId(), c.productId(), c.name(), c.side(), c.price(), c.newPrice(), c.amount(),
                c.gameFilled(), c.maxCoins(), c.issuedAt(), 200L);
        Exec.Result r = run(c);
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(1_200L, r.placed());
        assertEquals(List.of(new FakeGame.Order("SELL", 119.9, 1_200, 0, 0)), game.orders);
    }

    @Test
    void sync_reads_manage_orders() {
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 1234.5, 64, 32, 0));
        game.orders.add(new FakeGame.Order("SELL", 99.9, 160, 0, 0));
        Exec.Result r = run(new Exec.Command(1, "sync", null, null, null, null, null, null, null, null, null, null, 0, null));
        assertEquals("done", r.outcome(), r.reason());
        assertEquals(List.of(new Exec.SyncOrder("buy", NAME, 1234.5, 64, 32), new Exec.SyncOrder("sell", NAME, 99.9, 160, 0)), r.sync().orders());
    }

    @Test
    void an_unexpected_menu_or_switching_off_stops_the_command() {
        x.setMode(Mode.AUTO);
        x.tick(now);
        x.offer(cmd(1, "place", "buy", 100.1, 10_000));
        for (int i = 0; i < 20; i++) {
            now += 50;
            x.tick(now);
        }
        game.menu = new Menu("Crafting", 99, 1, List.of(), false);
        Exec.Result r = null;
        for (int i = 0; i < 100 && r == null; i++) {
            now += 50;
            x.tick(now);
            r = x.results.poll();
        }
        assertNotNull(r);
        assertEquals("rejected", r.outcome());
        assertTrue(r.reason().contains("unexpected menu"), r.reason());

        x.offer(cmd(2, "place", "buy", 100.1, 10_000));
        now += 50;
        x.tick(now);
        x.setMode(Mode.OFF);
        now += 50;
        x.tick(now);
        r = x.results.poll();
        assertEquals("rejected", r.outcome());
        assertTrue(game.orders.isEmpty());
    }

    @Test
    void a_command_sent_again_is_answered_again_not_redone() {
        x.setMode(Mode.AUTO);
        Exec.Result first = run(cmd(1, "place", "buy", 100.1, 10_000));
        Exec.Result again = run(cmd(1, "place", "buy", 100.1, 10_000));
        assertEquals(first, again);
        assertEquals(1, game.orders.size());
    }

    @Test
    void text_parsers() {
        assertEquals(1234.5, BazaarText.pricePerUnit(List.of("Price per unit: 1,234.5 coins")));
        assertArrayEquals(new long[] {32, 64}, BazaarText.filled(List.of("Filled: 32/64 (50%)")));
        assertEquals(64L, BazaarText.amount(List.of("Order amount: 64x")));
        assertTrue(BazaarText.fillHint("[Bazaar] Your Buy Order for 64x Wheat was filled!"));
        assertEquals(64, BazaarText.claimedItems("[Bazaar] Claimed 64x Wheat worth 1,000 coins bought for 15.6 each!", "Wheat"));
        assertEquals(64, BazaarText.claimedSold("[Bazaar] Claimed 1,000 coins from selling 64x Wheat at 15.6 each!", "wheat"));
        assertArrayEquals(new double[] {64, 1000}, BazaarText.sold("[Bazaar] Sold 64x Wheat for 1,000 coins!", "Wheat"));
        assertTrue(BazaarText.refusal("You need the Cookie Buff to use this feature outside the Hub!"));
        assertFalse(BazaarText.refusal("[Bazaar] Buy Order Setup! 64x Wheat for 1,000 coins."));
        assertEquals("100.0", BazaarText.priceText(100));
    }

    // --- knowing where every order is ---------------------------------------------------------------------------

    @Test
    void reads_every_bazaar_order_message() {
        assertEquals(new BazaarText.Seen("filled", "buy", NAME, 64L, null, null),
                BazaarText.seen("[Bazaar] Your Buy Order for 64x Enchanted Diamond was filled!"));
        assertEquals(new BazaarText.Seen("filled", "sell", NAME, 1_200L, null, null),
                BazaarText.seen("[Bazaar] Your Sell Offer for 1,200x Enchanted Diamond was filled!"));
        assertEquals(new BazaarText.Seen("cancelled", "buy", null, null, 12_345.0, null),
                BazaarText.seen("[Bazaar] Cancelled! Refunded 12,345 coins from cancelling Buy Order!"));
        assertEquals(new BazaarText.Seen("cancelled", "sell", NAME, 64L, null, null),
                BazaarText.seen("[Bazaar] Cancelled! Refunded 64x Enchanted Diamond from cancelling Sell Offer!"));
        assertEquals(new BazaarText.Seen("claimed", "buy", "Nessie Shard", 24L, null, 202_000.0),
                BazaarText.seen("[Bazaar] Claimed 24x Nessie Shard worth 4.8M coins bought for 202k each!"));
        assertEquals(new BazaarText.Seen("claimed", "sell", NAME, 64L, 7_660.8, 119.7),
                BazaarText.seen("[Bazaar] Claimed 7,660.8 coins from selling 64x Enchanted Diamond at 119.7 each!"));
        assertEquals(new BazaarText.Seen("setup", "buy", "Enchanted Iron Ingot", 50L, 26_085.0, null),
                BazaarText.seen("[Bazaar] Buy Order Setup! 50x Enchanted Iron Ingot for 26,085 coins."));
        assertEquals(new BazaarText.Seen("flipped", "sell", "Coal", 5L, null, null),
                BazaarText.seen("[Bazaar] Order Flipped! 5x Coal for 13.0 coins of total expected profit."));
        assertNull(BazaarText.seen("[Bazaar] Sold 1x Coal for 4.2 coins!"));
    }

    @Test
    void messages_no_command_caused_go_to_the_backend() {
        x.tick(now);
        // By hand, with the executor idle (or off).
        x.onChat("§6[Bazaar] §rCancelled! Refunded 12,345 coins from cancelling Buy Order!");
        now += 50;
        x.tick(now);
        Exec.Observation ob = x.observations.poll();
        assertNotNull(ob);
        assertEquals(("cancelled"), ob.kind());
        assertEquals(12_345.0, ob.coins());
        assertEquals(1, ob.seq());

        // A command's own messages are its result, not an observation; a fill notice always is one.
        x.setMode(Mode.AUTO);
        game.orders.add(new FakeGame.Order("BUY", 99.0, 100, 0, 0));
        Exec.Result r = run(new Exec.Command(1, "cancel", "F1", "F1-b", "ENCHANTED_DIAMOND", NAME, "buy", 99.0, null, 100L, 0L, null, 0, null));
        assertEquals("done", r.outcome(), r.reason());
        x.onChat("[Bazaar] Your Sell Offer for 64x Enchanted Diamond was filled!");
        now += 50;
        x.tick(now);
        List<String> kinds = new ArrayList<>();
        for (Exec.Observation o; (o = x.observations.poll()) != null; ) {
            kinds.add(o.kind());
        }
        assertEquals(List.of("filled"), kinds);
    }

    // --- pacing --------------------------------------------------------------------------------------------------

    @Test
    void clicks_wait_for_the_menu_to_be_read_and_commands_are_spaced() {
        guards = new Guards(5_000_000, 1_000_000, 400, 800, 200, 5_000, 1_000, 20_000, 90_000, 0);
        x.setMode(Mode.AUTO);
        x.tick(now);
        x.offer(cmd(1, "place", "buy", 100.1, 10_000));
        // Track how long each menu was up before the executor clicked in it.
        String menu = null;
        long since = now;
        long fastest = Long.MAX_VALUE;
        int clicks = game.clicked.size();
        Exec.Result r = null;
        for (int i = 0; i < 4_000 && r == null; i++) {
            now += 50;
            x.tick(now);
            String shown = game.menu == null ? "none" : game.menu.title();
            if (game.clicked.size() > clicks) {
                fastest = Math.min(fastest, now - since);
                clicks = game.clicked.size();
            }
            if (!shown.equals(menu)) {
                menu = shown;
                since = now;
            }
            r = x.results.poll();
        }
        assertNotNull(r);
        assertEquals("done", r.outcome(), r.reason());
        assertTrue(fastest >= 600, "a click came " + fastest + " ms after its menu appeared");
        // The next command waits out the pause between commands (5 s +/- 1 s).
        long finished = now;
        x.offer(cmd(2, "place", "buy", 100.1, 10_000));
        while (x.busy() == false && now - finished < 10_000) {
            now += 50;
            x.tick(now);
        }
        assertTrue(now - finished >= 4_000, "started " + (now - finished) + " ms after the last command");
    }

    // --- from the game (menus.log) ---------------------------------------------------------------------------------

    @Test
    void reads_a_big_order_whose_filled_total_is_shortened() {
        List<String> lore = List.of("Worth 4M coins", "Order amount: 1,557x", "Filled: 545/1.6k (35%)", "Price per unit: 2,568.4 coins", "Vendors:",
                "- 261x [MVP+] Armedfool 3m ago", "- 1x [VIP] Apodosis 4m ago", "You have 545 items to claim!");
        assertEquals(1_557L, BazaarText.amount(lore));
        assertEquals(545L, BazaarText.filled(lore)[0]);
        assertEquals(1_600L, BazaarText.filled(lore)[1]);
        assertEquals(2_568.4, BazaarText.pricePerUnit(lore));
    }

    @Test
    void finds_shards_and_essences_whatever_the_word_order() {
        assertTrue(BazaarText.sameName("Bonzo Shard", "Shard Bonzo"));
        assertTrue(BazaarText.sameName("Forest Essence", "Essence Forest"));
        assertFalse(BazaarText.sameName("Bonzo Fragment", "Bonzo Shard"));
        assertTrue(BazaarText.hasWords("Bazaar ➜ Bonzo Shard", "Shard Bonzo"));
    }

    @Test
    void an_old_answer_never_stands_for_a_new_command_with_the_same_number() {
        x.setMode(Mode.AUTO);
        Exec.Result first = run(cmd(1, "place", "buy", 100.1, 10_000));
        assertEquals("done", first.outcome());
        // The backend restarted and numbers from 1 again: a different command 1 is carried out, not answered from memory.
        Exec.Command other = new Exec.Command(1, "place", "F9", "F9-b", "ENCHANTED_DIAMOND", NAME, "buy", 99.5, null, 64L, 0L, 99.5 * 64, 5, null);
        Exec.Result second = run(other);
        assertEquals("done", second.outcome(), second.reason());
        assertEquals(64L, second.placed());
        assertEquals(2, game.orders.size());
        // The same command sent again (its answer was lost) is answered from memory, not placed twice.
        Exec.Result again = run(other);
        assertEquals(second, again);
        assertEquals(2, game.orders.size());
    }

    @Test
    void waits_while_the_player_has_a_menu_open_instead_of_failing() {
        x.setMode(Mode.AUTO);
        x.tick(now);
        game.menu = new Menu("Bazaar ➜ \"Forest\"", 50, 1, List.of(), false);
        x.offer(cmd(1, "place", "buy", 100.1, 10_000));
        for (int i = 0; i < 400; i++) {
            now += 50;
            x.tick(now);
        }
        assertNull(x.results.poll(), "nothing refused while the player browses");
        assertEquals(Mode.AUTO, x.mode());
        game.menu = null;
        Exec.Result r = null;
        for (int i = 0; i < 2_400 && r == null; i++) {
            now += 50;
            x.tick(now);
            r = x.results.poll();
        }
        assertNotNull(r);
        assertEquals("done", r.outcome(), r.reason());
    }
}
