package dev.skybz.client.bazaar;

import dev.skybz.client.net.Book;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The player's own Bazaar orders, as last seen in Manage Orders and kept up to date from Hypixel's chat messages, checked
 * against the market every time it updates. Says when one is outbid, back on top, or filled. Thread-safe.
 */
public final class OrderWatch {
    /** A watched order and where it stood at the last check. */
    public record Watched(BazaarMenu.Side side, String name, String productId, double price, long amount, long filled, long seenAt,
            Standing standing) {
        String key() {
            return side + "|" + name.toLowerCase(Locale.ROOT) + "|" + Standing.round(price);
        }

        public double fillRatio() {
            return amount <= 0 ? 0 : Math.min(1, filled / (double) amount);
        }
    }

    /** Something worth telling the player. */
    public record Alert(Kind kind, Watched order, String text) {}

    public enum Kind {
        OUTBID,
        BACK_ON_TOP,
        FILLED
    }

    private final Map<String, Watched> orders = new HashMap<>();
    private long checkedBook = -1;

    public synchronized List<Watched> all() {
        List<Watched> out = new ArrayList<>(orders.values());
        out.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        return out;
    }

    public synchronized int size() {
        return orders.size();
    }

    /** Manage Orders shows every order the player has: the list is replaced, keeping known standings. */
    public synchronized void replace(List<BazaarMenu.Order> seen, Book book, long now) {
        Map<String, Watched> old = new HashMap<>(orders);
        orders.clear();
        for (BazaarMenu.Order o : seen) {
            Book.Product p = book.byName(o.name());
            Watched w = new Watched(o.side(), o.name(), p == null ? null : p.id(), o.price(), o.amount(), o.filled(), now, Standing.of(o, p));
            Watched before = old.get(w.key());
            if (before != null && before.standing() != null && w.standing().state() == Standing.State.UNKNOWN) {
                w = new Watched(w.side(), w.name(), w.productId(), w.price(), w.amount(), w.filled(), now, before.standing());
            }
            // Two orders for the same product at the same price are both kept.
            String key = w.key();
            for (int n = 2; orders.containsKey(key); n++) {
                key = w.key() + "#" + n;
            }
            orders.put(key, w);
        }
    }

    private static final String NUM = "([0-9][0-9,]*(?:\\.[0-9]+)?)";
    /** "[Bazaar] Buy Order Setup! 64x Coal for 300 coins." */
    private static final Pattern SETUP = Pattern.compile("(?i)^\\[Bazaar\\] (Buy Order|Sell Offer) Setup! " + NUM + "x (.+) for " + NUM + " coins");
    /** "[Bazaar] Your Buy Order for 2,304x Mithril was filled!" */
    private static final Pattern FILLED = Pattern.compile("(?i)^\\[Bazaar\\] Your (Buy Order|Sell Offer) for " + NUM + "x (.+) was filled!");
    // "[Bazaar] Cancelled! Refunded ..." does not name the item: the next Manage Orders visit drops the order.

    /** Reads one chat line; returns an alert for a fill, else null. */
    public synchronized Alert onChat(String raw, Book book, long now) {
        String line = BazaarMenu.clean(raw);
        Matcher m = SETUP.matcher(line);
        if (m.find()) {
            BazaarMenu.Side side = m.group(1).toLowerCase(Locale.ROOT).startsWith("buy") ? BazaarMenu.Side.BUY : BazaarMenu.Side.SELL;
            long amount = (long) BazaarMenu.num(m.group(2));
            String name = m.group(3).trim();
            double total = BazaarMenu.num(m.group(4));
            if (amount > 0) {
                double price = Standing.round(total / amount);
                Book.Product p = book.byName(name);
                Watched w = new Watched(side, name, p == null ? null : p.id(), price, amount, 0, now,
                        new Standing(Standing.State.TOP, price, 0, price));
                orders.put(w.key(), w);
            }
            return null;
        }
        m = FILLED.matcher(line);
        if (m.find()) {
            BazaarMenu.Side side = m.group(1).toLowerCase(Locale.ROOT).startsWith("buy") ? BazaarMenu.Side.BUY : BazaarMenu.Side.SELL;
            long amount = (long) BazaarMenu.num(m.group(2));
            String name = m.group(3).trim();
            Watched hit = null;
            for (Watched w : orders.values()) {
                if (w.side() == side && w.name().equalsIgnoreCase(name) && w.amount() == amount && w.filled() < w.amount()) {
                    hit = w;
                    break;
                }
            }
            Watched done;
            if (hit != null) {
                done = new Watched(hit.side(), hit.name(), hit.productId(), hit.price(), hit.amount(), hit.amount(), now,
                        new Standing(Standing.State.FILLED, Double.NaN, 0, Double.NaN));
                orders.put(done.key(), done);
            } else {
                done = new Watched(side, name, null, 0, amount, amount, now, new Standing(Standing.State.FILLED, Double.NaN, 0, Double.NaN));
            }
            return new Alert(Kind.FILLED, done, "Your " + (side == BazaarMenu.Side.BUY ? "buy order" : "sell offer") + " for " + amount + "x " + name
                    + " filled" + (side == BazaarMenu.Side.BUY ? ": flip it from Manage Orders." : ": claim the coins."));
        }
        return null;
    }

    /**
     * Checks every order against a new market snapshot (once per snapshot): alerts for orders that became outbid or
     * got back on top since the last check.
     */
    public synchronized List<Alert> check(Book book) {
        if (book == null || book.lastUpdated == checkedBook) {
            return List.of();
        }
        checkedBook = book.lastUpdated;
        List<Alert> out = new ArrayList<>();
        for (Map.Entry<String, Watched> e : orders.entrySet()) {
            Watched w = e.getValue();
            Book.Product p = w.productId() != null ? book.get(w.productId()) : book.byName(w.name());
            Standing now = Standing.of(w.side(), w.price(), w.filled() >= w.amount(), p);
            Standing.State was = w.standing() == null ? Standing.State.UNKNOWN : w.standing().state();
            if (now.state() == Standing.State.OUTBID && was != Standing.State.OUTBID && was != Standing.State.UNKNOWN) {
                out.add(new Alert(Kind.OUTBID, w, "Outbid: your " + (w.side() == BazaarMenu.Side.BUY ? "buy order" : "sell offer") + " for "
                        + w.name() + " at " + price(w.price()) + "; best is now " + price(now.best()) + " (beat it at " + price(now.beat()) + ")"));
            } else if (was == Standing.State.OUTBID && (now.state() == Standing.State.TOP || now.state() == Standing.State.MATCHED)) {
                out.add(new Alert(Kind.BACK_ON_TOP, w, "Back on top: " + w.name() + " at " + price(w.price())));
            }
            e.setValue(new Watched(w.side(), w.name(), p == null ? w.productId() : p.id(), w.price(), w.amount(), w.filled(), w.seenAt(), now));
        }
        return out;
    }

    static String price(double p) {
        return Double.isNaN(p) ? "?" : String.format(Locale.ROOT, "%,.1f", p);
    }
}
