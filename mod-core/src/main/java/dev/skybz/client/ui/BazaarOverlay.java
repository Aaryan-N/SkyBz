package dev.skybz.client.ui;

import dev.skybz.client.ClientContext;
import dev.skybz.client.Format;
import dev.skybz.client.bazaar.BazaarMenu;
import dev.skybz.client.bazaar.FlipMath;
import dev.skybz.client.bazaar.OrderWatch;
import dev.skybz.client.bazaar.Standing;
import dev.skybz.client.net.Api;
import dev.skybz.client.net.Book;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SkyBz's overlays on Hypixel's Bazaar menus: a side panel beside the menu, coloured backgrounds on the player's orders
 * in Manage Orders (top, matched, outbid, filled) and on good flips in category pages, and extra tooltip lines. It reads
 * the menu (through {@link BazaarMenu}) and the market (the backend's book and scores); it never clicks.
 *
 * <ul>
 *   <li><b>Product page:</b> both sides of the book, the flip as it stands now (buy one tick over the best buy order, sell
 *       one tick under the best sell offer, after tax), hourly volume, SkyBz's score and warnings, and your orders and
 *       SkyBz's position in it.
 *   <li><b>Manage Orders:</b> every order marked top / matched / outbid / filled, with how far behind it is and the
 *       price that beats the best; totals of coins in orders and waiting to be claimed.
 *   <li><b>Order options:</b> the order you clicked, the price to re-bid at, and what flipping it would make.
 *   <li><b>Amount, price and confirm screens:</b> suggestions with the margin each gives, and checks before confirming.
 *   <li><b>Category pages:</b> the best flips on the page.
 * </ul>
 */
public final class BazaarOverlay {
    private final ClientContext ctx;
    private final Ui ui = new Ui();

    private BazaarMenu.Kind kind = BazaarMenu.Kind.NONE;
    private String title = "";
    private List<BazaarMenu.Slot> slots = List.of();
    private final Map<Integer, BazaarMenu.Order> orders = new HashMap<>();
    /** The product of the last product page: the amount, price and confirm screens that follow are for it. */
    private String productName;
    /** The order clicked in Manage Orders: Order options is for it. */
    private BazaarMenu.Order selected;

    public BazaarOverlay(ClientContext ctx) {
        this.ctx = ctx;
    }

    public BazaarMenu.Kind kind() {
        return kind;
    }

    public boolean active() {
        return ctx.config.overlays && kind != BazaarMenu.Kind.NONE;
    }

    /** A Bazaar menu opened or its contents changed. */
    public void onMenu(String menuTitle, List<BazaarMenu.Slot> menuSlots, long now) {
        title = BazaarMenu.clean(menuTitle);
        slots = List.copyOf(menuSlots);
        kind = BazaarMenu.classify(title, slots);
        orders.clear();
        switch (kind) {
            case PRODUCT -> {
                productName = BazaarMenu.productName(title);
                Book.Product p = product();
                if (p != null) {
                    ctx.client.requestProduct(p.id());
                }
            }
            case ORDERS -> {
                List<BazaarMenu.Order> list = BazaarMenu.orders(slots);
                for (BazaarMenu.Order o : list) {
                    orders.put(o.slot(), o);
                }
                ctx.watch.replace(list, ctx.client.book, now);
            }
            case ORDER_OPTIONS -> {
                if (selected != null) {
                    productName = selected.name();
                }
            }
            default -> {}
        }
    }

    /** The menu closed (not replaced by another Bazaar menu). */
    public void onClosed() {
        kind = BazaarMenu.Kind.NONE;
        slots = List.of();
        orders.clear();
    }

    private final dev.skybz.client.bazaar.ClickGuard guard = new dev.skybz.client.bazaar.ClickGuard();

    /**
     * The player is about to click a slot of the menu. Returns false to block it: an instant trade that needs more
     * clicks (the protection), or a Ctrl+Shift+click that opened the item's price history instead.
     */
    public boolean allowClick(int index, String name, List<String> lore, String itemId, boolean ctrlShift, long now) {
        if (kind == BazaarMenu.Kind.NONE) {
            return true;
        }
        if (ctrlShift) {
            Book.Product p = itemId != null ? book().get(itemId) : null;
            if (p == null) {
                p = book().byName(name);
            }
            if (p == null && kind == BazaarMenu.Kind.PRODUCT) {
                p = product();
            }
            if (p != null) {
                ctx.openUrl.accept(dev.skybz.client.bazaar.Links.url(ctx.config.linkSite, p.id()));
                return false;
            }
        }
        if (ctx.config.protectInstant) {
            Integer more = guard.click(index, BazaarMenu.clean(name), lore, ctx.config.protectClicks, ctx.config.protectMinCoins, now);
            if (more != null) {
                ctx.notify("Instant trade protected", "Click " + more + " more time" + (more == 1 ? "" : "s") + " to " + BazaarMenu.clean(name).toLowerCase(
                        Locale.ROOT) + ".", ClientContext.Tone.WARN, now);
                return false;
            }
        }
        onSlotClicked(index);
        return true;
    }

    /** The player clicked a slot of the menu: in Manage Orders, remembers the order for Order options. */
    public void onSlotClicked(int index) {
        if (kind == BazaarMenu.Kind.ORDERS) {
            BazaarMenu.Order o = orders.get(index);
            if (o != null) {
                selected = o;
            }
        }
    }

    private double tax() {
        return ctx.config.taxPercent;
    }

    private Book book() {
        return ctx.client.book;
    }

    /** The product the current screen is about, or null. */
    Book.Product product() {
        return productName == null ? null : book().byName(productName);
    }

    private Api.Candidate score(Book.Product p) {
        if (p == null) {
            return null;
        }
        Api.ProductDetail d = ctx.client.product;
        if (d != null && p.id().equals(d.productId()) && d.flip() != null) {
            return d.flip();
        }
        Api.Flips f = ctx.client.flips;
        if (f != null && f.flips() != null) {
            for (Api.Candidate c : f.flips()) {
                if (p.id().equals(c.productId())) {
                    return c;
                }
            }
        }
        return null;
    }

    private Api.OpenFlip position(Book.Product p) {
        Api.Orders o = ctx.client.orders;
        if (p == null || o == null) {
            return null;
        }
        for (Api.OpenFlip f : o.manager().open()) {
            if (p.id().equals(f.productId())) {
                return f;
            }
        }
        return null;
    }

    // --- slot marks -----------------------------------------------------------------------------------------------

    /** The background colour for a menu slot, or null for none. */
    public Integer highlight(int index, Theme t) {
        if (!active() || !ctx.config.overlayHighlight) {
            return null;
        }
        if (kind == BazaarMenu.Kind.ORDERS) {
            BazaarMenu.Order o = orders.get(index);
            if (o == null) {
                return null;
            }
            return Theme.alpha(color(Standing.of(o, book().byName(o.name())).state(), t), 0.45f);
        }
        if (kind == BazaarMenu.Kind.CATEGORY) {
            FlipMath.Quote q = quoteFor(index);
            if (q != null && q.margin() >= minMargin() && q.flowPerHour() >= 20) {
                return Theme.alpha(t.positive, 0.30f);
            }
        }
        return null;
    }

    private double minMargin() {
        Api.Orders o = ctx.client.orders;
        return o == null ? 0.02 : o.manager().risk().minMargin();
    }

    private FlipMath.Quote quoteFor(int index) {
        for (BazaarMenu.Slot s : slots) {
            if (s.index() == index) {
                return FlipMath.quote(book().byName(s.name()), tax());
            }
        }
        return null;
    }

    static int color(Standing.State s, Theme t) {
        return switch (s) {
            case TOP -> t.positive;
            case MATCHED -> t.warning;
            case OUTBID -> t.negative;
            case FILLED -> t.info;
            case UNKNOWN -> t.textDim;
        };
    }

    static String label(Standing.State s) {
        return switch (s) {
            case TOP -> "TOP";
            case MATCHED -> "MATCHED";
            case OUTBID -> "OUTBID";
            case FILLED -> "FILLED";
            case UNKNOWN -> "NO DATA";
        };
    }

    private static String code(Standing.State s) {
        return switch (s) {
            case TOP -> "§a";
            case MATCHED -> "§e";
            case OUTBID -> "§c";
            case FILLED -> "§b";
            case UNKNOWN -> "§7";
        };
    }

    /** Extra tooltip lines for a menu slot (Minecraft § codes), empty for none. */
    public List<String> tooltip(int index) {
        if (!active() || !ctx.config.overlayTooltips) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        if (kind == BazaarMenu.Kind.ORDERS) {
            BazaarMenu.Order o = orders.get(index);
            if (o == null) {
                return out;
            }
            Book.Product p = book().byName(o.name());
            Standing st = Standing.of(o, p);
            out.add("");
            out.add("§6SkyBz §8» " + code(st.state()) + "§l" + label(st.state()));
            switch (st.state()) {
                case OUTBID -> {
                    out.add("§7Best " + (o.side() == BazaarMenu.Side.BUY ? "buy order" : "sell offer") + ": §f" + Format.price(st.best())
                            + " §8(" + Format.price(st.gap()) + " ahead)");
                    out.add("§7Beat it at: §f" + Format.price(st.beat()));
                }
                case MATCHED -> out.add("§7Others share your price: §f" + Format.price(st.best()) + "§7. Beat it at §f" + Format.price(st.beat()));
                case TOP -> {
                    if (!Double.isNaN(st.best()) && st.best() != o.price()) {
                        out.add("§7Next best: §f" + Format.price(st.best()));
                    }
                }
                case FILLED -> out.add(o.side() == BazaarMenu.Side.BUY ? "§7Filled: right-click, then Flip Order to sell it." : "§7Sold: claim the coins.");
                default -> out.add("§7No market data for this product yet.");
            }
            if (o.side() == BazaarMenu.Side.BUY && p != null && p.bestAsk() != null) {
                double sell = Standing.round(p.bestAsk() - Standing.TICK);
                double net = FlipMath.net(o.price(), sell, tax());
                out.add("§7Flip now at §f" + Format.price(sell) + "§7: " + (net >= 0 ? "§a+" : "§c") + Format.price(net) + "§7/item, "
                        + (net >= 0 ? "§a+" : "§c") + Format.coins(net * o.amount()) + "§7 for all");
            }
            if (o.side() == BazaarMenu.Side.SELL && p != null && p.bestBid() != null) {
                out.add("§7Instant-sell value now: §f" + Format.price(p.bestBid() * (1 - tax() / 100)) + "§7/item after tax");
            }
            long left = o.amount() - o.filled();
            if (left > 0 && p != null && st.state() != Standing.State.FILLED) {
                long ahead = Standing.itemsAhead(o.side(), o.price(), left, p);
                if (ahead >= 0) {
                    double perHour = o.side() == BazaarMenu.Side.BUY ? p.sellsPerHour() : p.buysPerHour();
                    out.add("§7Queue: §f~" + Format.coins(ahead) + "§7 items ahead, the rest fills in §f~" + hours(Standing.hoursFor(ahead + left, perHour)));
                }
            }
            return out;
        }
        if (kind == BazaarMenu.Kind.CATEGORY || kind == BazaarMenu.Kind.PRODUCT) {
            for (BazaarMenu.Slot s : slots) {
                if (s.index() != index) {
                    continue;
                }
                Book.Product p = book().byName(s.name());
                if (p == null && kind == BazaarMenu.Kind.PRODUCT) {
                    p = product();
                    if (!BazaarMenu.clean(s.name()).equalsIgnoreCase(p == null ? "" : p.displayName())) {
                        p = null;
                    }
                }
                FlipMath.Quote q = FlipMath.quote(p, tax());
                if (q == null) {
                    return out;
                }
                out.add("");
                out.add("§6SkyBz §8» §7flip " + (q.net() >= 0 ? "§a+" : "§c") + Format.price(q.net()) + "§7/item (" + Format.pct(q.margin())
                        + ") after tax");
                out.add("§7Buy at §f" + Format.price(q.buyAt()) + "§7, sell at §f" + Format.price(q.sellAt()));
                out.add("§7Moves §f" + Format.coins(q.sellsPerHour()) + "§7/h sold, §f" + Format.coins(q.buysPerHour()) + "§7/h bought");
            }
        }
        return out;
    }

    // --- side panel -----------------------------------------------------------------------------------------------

    /** One line of the side panel. */
    record Line(Type type, String left, String right, int leftColor, int rightColor, double value) {
        enum Type {
            TITLE,
            HEADING,
            KV,
            TEXT,
            BAR,
            GAP
        }
    }

    private final List<Line> lines = new ArrayList<>();

    private void title(String s, int color) {
        lines.add(new Line(Line.Type.TITLE, s, "", color, 0, 0));
    }

    private void heading(String s) {
        lines.add(new Line(Line.Type.HEADING, s, "", ui.t.textFaint, 0, 0));
    }

    private void kv(String k, String v, int color) {
        lines.add(new Line(Line.Type.KV, k, v, ui.t.textDim, color, 0));
    }

    private void text(String s, int color) {
        lines.add(new Line(Line.Type.TEXT, s, "", color, 0, 0));
    }

    private void bar(double v, int color) {
        lines.add(new Line(Line.Type.BAR, "", "", color, 0, v));
    }

    private void gap() {
        lines.add(new Line(Line.Type.GAP, "", "", 0, 0, 0));
    }

    /** The panel's lines for the current menu (also used by tests). */
    List<Line> build(long now) {
        lines.clear();
        if (ui.t == null) {
            ui.t = ctx.theme();
        }
        Theme t = ui.t;
        switch (kind) {
            case PRODUCT -> buildProduct(t, now);
            case ORDERS -> buildOrders(t);
            case ORDER_OPTIONS -> buildOrderOptions(t);
            case AMOUNT -> buildAmount(t);
            case BUY_PRICE -> buildPrice(t, true);
            case SELL_PRICE -> buildPrice(t, false);
            case CONFIRM_BUY -> buildConfirm(t, true);
            case CONFIRM_SELL -> buildConfirm(t, false);
            case CATEGORY -> buildCategory(t);
            default -> {}
        }
        if (!lines.isEmpty()) {
            footer(t, now);
        }
        return List.copyOf(lines);
    }

    private void footer(Theme t, long now) {
        gap();
        double used = ctx.dailyUsed(now);
        if (used > 0) {
            kv("Daily limit used", Format.coins(used) + " / " + Format.coins(ctx.config.dailyLimitCoins), used > ctx.config.dailyLimitCoins * 0.9 ? t.warning
                    : t.textFaint);
        }
        text("Ctrl+Shift+click an item: price history on " + ctx.config.linkSite, t.textFaint);
        Api.Orders o = ctx.client.orders;
        String mode = o == null ? "offline" : o.manager().control().label() + (o.manager().control().dryRun() ? " · paper" : " · LIVE");
        var x = dev.skybz.client.ExecView.of(ctx.client.orders);
        String exec = x == null ? "" : " · exec " + x.mode().name().toLowerCase(Locale.ROOT);
        long age = book().lastUpdated == 0 ? -1 : now - book().lastUpdated;
        text(mode + exec + (age < 0 ? " · no market data" : " · data " + Format.duration(Math.max(0, age)) + " old"), t.textFaint);
    }

    private void bookLines(Theme t, Book.Product p) {
        Book.Level b = p.bid1();
        Book.Level a = p.ask1();
        kv("Best buy order", b == null ? "none" : Format.price(b.price()) + " (" + b.orders() + "×)", t.text);
        kv("Best sell offer", a == null ? "none" : Format.price(a.price()) + " (" + a.orders() + "×)", t.text);
        if (b != null && a != null && b.price() > 0) {
            kv("Spread", Format.pct((a.price() - b.price()) / b.price()), t.textDim);
        }
    }

    private void quoteLines(Theme t, FlipMath.Quote q) {
        kv("Flip", Format.price(q.buyAt()) + " → " + Format.price(q.sellAt()), t.text);
        kv("Per item, after tax", Format.signed(q.net()) + " (" + Format.pct(q.margin()) + ")", t.signed(q.net()));
        kv("Sold / bought per hour", Format.coins(q.sellsPerHour()) + " / " + Format.coins(q.buysPerHour()), t.textDim);
        kv("Ceiling per hour", Format.coins(q.ceilingPerHour()), t.textDim);
    }

    private void buildProduct(Theme t, long now) {
        Book.Product p = product();
        title(productName == null ? "Product" : productName, t.accent);
        if (p == null) {
            text("No market data for this product.", t.textDim);
            return;
        }
        bookLines(t, p);
        FlipMath.Quote q = FlipMath.quote(p, tax());
        if (q != null) {
            heading("FLIP AT THE TOP OF THE BOOK");
            quoteLines(t, q);
        }
        if (p.bestBid() != null && p.bestAsk() != null) {
            // SkyHanni's "best sell method": sell instantly to the best buy order, or list a sell offer under the best one.
            heading("BEST WAY TO SELL");
            double insta = p.bestBid() * (1 - tax() / 100);
            double offer = Standing.round(p.bestAsk() - Standing.TICK) * (1 - tax() / 100);
            kv("Sell instantly", Format.price(insta) + "/item", t.textDim);
            kv("Sell offer", Format.price(offer) + "/item, ~" + hours(Standing.hoursFor(p.ask1() == null ? 0 : p.ask1().amount(), p.buysPerHour())) + " wait",
                    t.textDim);
            double diff = offer - insta;
            kv("Offer earns more by", Format.price(diff) + "/item, " + Format.coins(diff * 64) + "/stack", diff > 0 ? t.positive : t.warning);
        }
        Api.Candidate c = score(p);
        heading("SKYBZ");
        if (c == null) {
            text("Not scored (one side empty, or not loaded yet).", t.textDim);
        } else {
            kv("Verdict", c.eligible() ? "eligible" : "skipped", c.eligible() ? t.positive : t.warning);
            kv("Profit per hour", Format.coins(c.profitPerHour()), t.signed(c.profitPerHour()));
            kv("Order size", c.quantity() + " (" + Format.coins(c.capital()) + ")", t.text);
            kv("Fill time buy / sell", hours(c.buyHours()) + " / " + hours(c.sellHours()), t.textDim);
            kv("Competing orders", c.bidCompetitors() + " buy, " + c.askCompetitors() + " sell", t.textDim);
            kv("Risk", Math.round(c.risk() * 100) + "%", t.risk(c.risk()));
            if (c.rejected() != null) {
                for (String r : c.rejected()) {
                    text("× " + r, t.warning);
                }
            }
            if (c.flags() != null) {
                for (Api.Flag f : c.flags()) {
                    text("! " + f.reason(), t.risk(f.risk()));
                }
            }
        }
        Api.ProductDetail d = ctx.client.product;
        if (d != null && p.id().equals(d.productId()) && d.history() != null && d.history().medianMid7d() != null) {
            kv("7-day median price", Format.price(d.history().medianMid7d()), t.textDim);
        }
        Api.OpenFlip f = position(p);
        List<OrderWatch.Watched> mine = ctx.watch.all().stream().filter(w -> p.id().equals(w.productId())).toList();
        if (f != null || !mine.isEmpty()) {
            heading("YOUR POSITION");
        }
        if (f != null) {
            kv("SkyBz flip", f.state() + (f.paper() ? " (paper)" : ""), t.text);
            kv("Bought", f.boughtItems() + " at " + Format.price(f.avgCost()), t.textDim);
            kv("Sold", f.sold() + "/" + f.boughtItems(), t.textDim);
        }
        for (OrderWatch.Watched w : mine) {
            Standing.State s = w.standing() == null ? Standing.State.UNKNOWN : w.standing().state();
            kv((w.side() == BazaarMenu.Side.BUY ? "Buy " : "Sell ") + w.amount() + " @ " + Format.price(w.price()), label(s), color(s, t));
        }
    }

    private static String hours(double h) {
        if (!Double.isFinite(h)) {
            return "never";
        }
        return h < 1 ? Math.max(1, Math.round(h * 60)) + "m" : String.format(Locale.ROOT, "%.1fh", h);
    }

    private void buildOrders(Theme t) {
        title("Your orders", t.accent);
        if (orders.isEmpty()) {
            text("No orders on this page.", t.textDim);
            return;
        }
        int top = 0;
        int matched = 0;
        int outbid = 0;
        int filled = 0;
        double inBuys = 0;
        double inSells = 0;
        long claimItems = 0;
        double claimCoins = 0;
        List<BazaarMenu.Order> list = new ArrayList<>(orders.values());
        list.sort(Comparator.comparingInt(BazaarMenu.Order::slot));
        for (BazaarMenu.Order o : list) {
            switch (Standing.of(o, book().byName(o.name())).state()) {
                case TOP -> top++;
                case MATCHED -> matched++;
                case OUTBID -> outbid++;
                case FILLED -> filled++;
                default -> {}
            }
            if (o.side() == BazaarMenu.Side.BUY) {
                inBuys += o.openValue();
            } else {
                inSells += o.openValue();
            }
            claimItems += o.toClaimItems();
            claimCoins += o.toClaimCoins();
        }
        kv("Top", String.valueOf(top), t.positive);
        kv("Matched", String.valueOf(matched), t.warning);
        kv("Outbid", String.valueOf(outbid), outbid > 0 ? t.negative : t.textDim);
        kv("Filled", String.valueOf(filled), filled > 0 ? t.info : t.textDim);
        kv("Coins in buy orders", Format.coins(inBuys), t.text);
        kv("Unsold sell offers", Format.coins(inSells), t.text);
        if (claimItems > 0 || claimCoins > 0) {
            kv("To claim", (claimItems > 0 ? claimItems + " items" : "") + (claimItems > 0 && claimCoins > 0 ? ", " : "")
                    + (claimCoins > 0 ? Format.coins(claimCoins) + " coins" : ""), t.positive);
        }
        heading("ORDERS");
        for (BazaarMenu.Order o : list) {
            Book.Product p = book().byName(o.name());
            Standing st = Standing.of(o, p);
            String side = o.side() == BazaarMenu.Side.BUY ? "B " : "S ";
            String right = switch (st.state()) {
                case OUTBID -> "-" + Format.price(st.gap());
                case FILLED -> "filled";
                default -> label(st.state());
            };
            kv(side + o.name(), right, color(st.state(), t));
            bar(o.fillRatio(), color(st.state(), t));
        }
        gap();
        text("Green top · yellow matched · red outbid · blue filled", t.textFaint);
        text("Filled buy orders: Flip Order sells them without claiming.", t.textFaint);
    }

    private void buildOrderOptions(Theme t) {
        BazaarMenu.Order o = selected;
        if (o == null) {
            title("Order options", t.accent);
            text("Open an order from Manage Orders to see it here.", t.textDim);
            return;
        }
        Book.Product p = book().byName(o.name());
        Standing st = Standing.of(o, p);
        title(o.name(), t.accent);
        kv(o.side() == BazaarMenu.Side.BUY ? "Buy order" : "Sell offer", o.amount() + " @ " + Format.price(o.price()), t.text);
        kv("Filled", o.filled() + "/" + o.amount(), t.textDim);
        bar(o.fillRatio(), t.accent);
        kv("Standing", label(st.state()), color(st.state(), t));
        if (p == null) {
            return;
        }
        bookLines(t, p);
        heading("WHAT TO DO");
        if (o.side() == BazaarMenu.Side.BUY) {
            if (o.fullyFilled() && p.bestAsk() != null) {
                double sell = Standing.round(p.bestAsk() - Standing.TICK);
                double net = FlipMath.net(o.price(), sell, tax());
                kv("Flip Order at", Format.price(sell), t.text);
                kv("Profit, after tax", Format.signed(net * o.amount()), t.signed(net));
                if (net < 0) {
                    text("Below break-even (" + Format.price(FlipMath.breakEven(o.price(), tax())) + "): consider waiting.", t.warning);
                }
            } else if (st.state() == Standing.State.OUTBID || st.state() == Standing.State.MATCHED) {
                double sell = p.bestAsk() == null ? Double.NaN : Standing.round(p.bestAsk() - Standing.TICK);
                double net = Double.isNaN(sell) ? Double.NaN : FlipMath.net(st.beat(), sell, tax());
                kv("Re-bid at", Format.price(st.beat()), t.text);
                if (!Double.isNaN(net)) {
                    kv("Margin at that price", Format.pct(FlipMath.margin(st.beat(), sell, tax())), t.signed(net));
                    if (net <= 0) {
                        text("Not worth re-bidding: no margin left at that price.", t.warning);
                    }
                }
                text("Cancel, then place again at that price (claim any filled items first).", t.textFaint);
            } else {
                text("You are at the top: nothing to do.", t.positive);
            }
        } else {
            if (st.state() == Standing.State.OUTBID || st.state() == Standing.State.MATCHED) {
                kv("Undercut at", Format.price(st.beat()), t.text);
                text("Cancel, then list again at that price.", t.textFaint);
            } else if (st.state() == Standing.State.TOP) {
                text("You are the lowest offer: nothing to do.", t.positive);
            }
        }
    }

    private void buildAmount(Theme t) {
        Book.Product p = product();
        title(productName == null ? "How many?" : productName, t.accent);
        if (p == null) {
            text("No market data for this product.", t.textDim);
            return;
        }
        FlipMath.Quote q = FlipMath.quote(p, tax());
        var x = dev.skybz.client.ExecView.of(ctx.client.orders);
        Double purse = x == null ? null : x.purse;
        if (q != null) {
            kv("Buy order at", Format.price(q.buyAt()), t.text);
            if (purse != null && q.buyAt() > 0) {
                kv("Most you can afford", String.format(Locale.ROOT, "%,d", (long) Math.min(71_680, Math.floor(purse / q.buyAt()))), t.textDim);
            }
            kv("Sold to buy orders per hour", Format.coins(q.sellsPerHour()), t.textDim);
        }
        Api.Candidate c = score(p);
        if (c != null) {
            heading("SKYBZ SUGGESTS");
            kv("Quantity", String.valueOf(c.quantity()), t.positive);
            kv("Cost", Format.coins(c.capital()), t.text);
            kv("Fills in about", hours(c.buyHours()), t.textDim);
        }
        gap();
        text("Instant buys need inventory space (~2,240 items).", t.textFaint);
        text("Buy orders don't: use Flip Order when filled.", t.textFaint);
    }

    private void buildPrice(Theme t, boolean buy) {
        Book.Product p = product();
        title((buy ? "Buy order price" : "Sell offer price") + (productName == null ? "" : ": " + productName), t.accent);
        if (p == null) {
            text("No market data for this product.", t.textDim);
            return;
        }
        bookLines(t, p);
        heading("SUGGESTED");
        if (buy && p.bestBid() != null) {
            double top = Standing.round(p.bestBid() + Standing.TICK);
            priceRow(t, "Top (best + 0.1)", top, p, true);
            priceRow(t, "Match best", p.bestBid(), p, true);
            Api.Candidate c = score(p);
            if (c != null) {
                priceRow(t, "SkyBz", c.buyAt(), p, true);
            }
        } else if (!buy && p.bestAsk() != null) {
            double top = Standing.round(Math.max(Standing.TICK, p.bestAsk() - Standing.TICK));
            priceRow(t, "Top (best - 0.1)", top, p, false);
            priceRow(t, "Match best", p.bestAsk(), p, false);
            Api.OpenFlip f = position(p);
            if (f != null && f.boughtItems() > 0) {
                kv("Break-even (your cost)", Format.price(FlipMath.breakEven(f.avgCost(), tax())), t.warning);
            }
        } else {
            text("Nobody on this side: you set the price.", t.textDim);
        }
        Api.ProductDetail d = ctx.client.product;
        if (d != null && p.id().equals(d.productId()) && d.history() != null && d.history().medianMid7d() != null) {
            double avg = d.history().medianMid7d();
            gap();
            text(buy ? "Hypixel asks to confirm buying over 2× the 7-day average (~" + Format.price(2 * avg) + ")."
                    : "Sell offers can't be listed over 10× the 7-day average (~" + Format.price(10 * avg) + ").", t.textFaint);
        }
    }

    /** One suggested price with the margin it gives against the other side of the book. */
    private void priceRow(Theme t, String label, double price, Book.Product p, boolean buy) {
        Double other = buy ? p.bestAsk() : p.bestBid();
        String right = Format.price(price);
        int color = t.text;
        if (other != null) {
            double sell = buy ? Standing.round(other - Standing.TICK) : price;
            double cost = buy ? price : Standing.round(other + Standing.TICK);
            double m = FlipMath.margin(cost, sell, tax());
            right += "  " + Format.pct(m);
            color = t.signed(m);
        }
        kv(label, right, color);
    }

    private void buildConfirm(Theme t, boolean buy) {
        title(buy ? "Confirm buy order" : "Confirm sell offer", t.accent);
        Double unit = null;
        Long amount = null;
        for (BazaarMenu.Slot s : slots) {
            Double u = dev.skybz.client.bazaar.BazaarText.pricePerUnit(s.lore());
            if (u != null) {
                unit = u;
                amount = dev.skybz.client.bazaar.BazaarText.amount(s.lore());
                if (productName == null || book().byName(productName) == null) {
                    productName = s.name();
                }
                break;
            }
        }
        Book.Product p = product();
        if (unit == null) {
            text("Could not read the order on this screen.", t.textDim);
            return;
        }
        kv("Price per unit", Format.price(unit), t.text);
        if (amount != null) {
            kv("Amount", String.valueOf(amount), t.text);
            kv("Total", Format.coins(unit * amount), t.text);
        }
        if (p == null) {
            return;
        }
        Standing st = Standing.of(buy ? BazaarMenu.Side.BUY : BazaarMenu.Side.SELL, unit, false, p);
        kv("Standing", label(st.state()), color(st.state(), t));
        if (st.state() == Standing.State.OUTBID) {
            text("Already behind the best (" + Format.price(st.best()) + "): it won't fill until that one does.", t.warning);
        }
        if (buy && p.bestAsk() != null) {
            double sell = Standing.round(p.bestAsk() - Standing.TICK);
            double m = FlipMath.margin(unit, sell, tax());
            kv("Margin selling at " + Format.price(sell), Format.pct(m), t.signed(m));
            if (m <= 0) {
                text("No profit at today's sell price.", t.negative);
            }
        }
        if (!buy && p.bestBid() != null && unit < p.bestBid()) {
            text("Below the best buy order: instant-selling pays more.", t.negative);
        }
    }

    private void buildCategory(Theme t) {
        title("Best flips on this page", t.accent);
        record Row(String name, FlipMath.Quote q) {}
        List<Row> rows = new ArrayList<>();
        for (BazaarMenu.Slot s : slots) {
            Book.Product p = book().byName(s.name());
            FlipMath.Quote q = FlipMath.quote(p, tax());
            if (q != null && q.net() > 0) {
                rows.add(new Row(p.displayName(), q));
            }
        }
        rows.sort(Comparator.comparingDouble((Row r) -> r.q().ceilingPerHour()).reversed());
        if (rows.isEmpty()) {
            text("No profitable flips here right now.", t.textDim);
            return;
        }
        for (Row r : rows.subList(0, Math.min(8, rows.size()))) {
            kv(r.name(), Format.pct(r.q().margin()) + " · " + Format.coins(r.q().ceilingPerHour()) + "/h", t.signed(r.q().net()));
        }
        gap();
        text("Margin after tax · profit/h if you took all the flow", t.textFaint);
        text("Green items pass your minimum margin.", t.textFaint);
    }

    // --- drawing --------------------------------------------------------------------------------------------------

    static final int WIDTH = 190;

    /**
     * Draws the side panel beside {@code menu} (the container's rectangle, in the canvas's GUI pixels). The panel goes
     * on the side with more room unless the settings pick one.
     */
    public void render(Canvas c, Rect menu, long now) {
        if (!active() || !ctx.config.overlayPanel) {
            return;
        }
        ui.begin(c, ctx.theme(), -1, -1, now);
        try {
            List<Line> list = build(now);
            if (list.isEmpty()) {
                return;
            }
            float s = ctx.config.overlayScale;
            int w = WIDTH;
            int h = height(list);
            int roomRight = c.width() - menu.right();
            int roomLeft = menu.x();
            boolean right = switch (ctx.config.overlaySide) {
                case 1 -> false;
                case 2 -> true;
                default -> roomRight >= roomLeft;
            };
            int sw = Math.round(w * s);
            int x = right ? Math.min(c.width() - sw - 2, menu.right() + 4) : Math.max(2, menu.x() - sw - 4);
            int y = Math.max(2, Math.min(menu.y(), c.height() - Math.round(h * s) - 2));
            c.pushScale(s, x, y);
            try {
                draw(list, new Rect(x, y, w, h));
            } finally {
                c.popScale();
            }
        } finally {
            ui.end();
        }
    }

    /** Room for text inside the panel. */
    private static final int INNER = WIDTH - 12;

    int lineHeight(Line l) {
        return switch (l.type()) {
            case TITLE -> 14;
            case HEADING -> 13;
            case BAR -> 4;
            case GAP -> 4;
            case TEXT -> 10 * Math.max(1, ui.wrap(l.left(), INNER).size());
            default -> 10;
        };
    }

    int height(List<Line> list) {
        int h = 8;
        for (Line l : list) {
            h += lineHeight(l);
        }
        return h;
    }

    private void draw(List<Line> list, Rect r) {
        Theme t = ui.t;
        ui.panel(r, Theme.opacity(t.overlay, ctx.config.windowOpacity), t.border);
        int x = r.x() + 6;
        int right = r.right() - 6;
        int y = r.y() + 5;
        for (Line l : list) {
            switch (l.type()) {
                case TITLE -> {
                    ui.text(ui.fit(l.left(), r.w() - 40), x, y, l.leftColor());
                    ui.textRight("SkyBz", right, y, t.textFaint);
                }
                case HEADING -> {
                    ui.hline(x, right, y + 2, t.border);
                    ui.text(l.left(), x, y + 4, t.textFaint);
                }
                case KV -> {
                    int rw = ui.width(l.right());
                    ui.text(ui.fit(l.left(), right - x - rw - 6), x, y, l.leftColor());
                    ui.textRight(l.right(), right, y, l.rightColor());
                }
                case TEXT -> {
                    int ty = y;
                    for (String part : ui.wrap(l.left(), INNER)) {
                        ui.text(part, x, ty, l.leftColor());
                        ty += 10;
                    }
                }
                case BAR -> ui.meter(new Rect(x, y, right - x, 2), l.value(), l.leftColor());
                case GAP -> {}
            }
            y += lineHeight(l);
        }
    }
}
