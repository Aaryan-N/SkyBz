package dev.skybz.client.bazaar;

import dev.skybz.client.Format;
import dev.skybz.client.config.ClientConfig.PriceAlert;
import dev.skybz.client.net.Book;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Price alerts (as in BtrBz): each market update, every armed alert whose price has been reached fires once. A
 * one-shot alert is then marked done; a repeating one re-arms only after the price has moved back past its target, so
 * a price sitting on the line does not fire every update. Fired alerts are kept in an inbox until dismissed.
 */
public final class PriceAlerts {
    /** One alert that fired. */
    public record Fired(PriceAlert alert, String productId, String name, double price, long at) {
        public String text() {
            String what = "buy".equals(alert.side) ? "Instant buy" : "Instant sell";
            return name + ": " + what + " " + (alert.above ? "rose to " : "fell to ") + Format.price(price) + " (target " + Format.price(alert.price)
                    + ")";
        }
    }

    private final Map<PriceAlert, Boolean> waitingToRearm = new IdentityHashMap<>();
    private final List<Fired> inbox = new ArrayList<>();
    private long lastBook = -1;

    /** The price an alert watches: the instant-buy price is the best sell offer, the instant-sell price the best buy order. */
    public static Double watched(PriceAlert a, Book.Product p) {
        if (p == null) {
            return null;
        }
        return "buy".equals(a.side) ? p.bestAsk() : p.bestBid();
    }

    static boolean reached(PriceAlert a, double price) {
        return a.above ? price >= a.price : price <= a.price;
    }

    /** Checks the alerts against a new book (once per update); returns what fired now. */
    public synchronized List<Fired> check(List<PriceAlert> alerts, Book book, long now) {
        List<Fired> out = new ArrayList<>();
        if (book == null || book.lastUpdated == lastBook || book.size() == 0) {
            return out;
        }
        lastBook = book.lastUpdated;
        for (PriceAlert a : alerts) {
            if (a.done) {
                continue;
            }
            Book.Product p = book.get(a.productId);
            Double price = watched(a, p);
            if (price == null) {
                continue;
            }
            boolean hit = reached(a, price);
            if (Boolean.TRUE.equals(waitingToRearm.get(a))) {
                if (!hit) {
                    waitingToRearm.remove(a);
                }
                continue;
            }
            if (!hit) {
                continue;
            }
            Fired f = new Fired(a, a.productId, p.displayName(), price, now);
            out.add(f);
            inbox.add(0, f);
            if (a.repeat) {
                waitingToRearm.put(a, true);
            } else {
                a.done = true;
            }
        }
        while (inbox.size() > 50) {
            inbox.remove(inbox.size() - 1);
        }
        return out;
    }

    public synchronized List<Fired> inbox() {
        return List.copyOf(inbox);
    }

    public synchronized void dismiss(Fired f) {
        inbox.remove(f);
    }

    public synchronized void clearInbox() {
        inbox.clear();
    }
}
