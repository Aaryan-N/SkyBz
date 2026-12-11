package dev.skybz.client.bazaar;

import dev.skybz.client.net.Book;

/**
 * Where an order stands in its product's book. Only the order at the best price fills (oldest first among equal
 * prices), so this is the one thing a Bazaar flipper watches: TOP fills next, MATCHED shares the top with others who
 * were there first, OUTBID gets nothing until someone beats it back.
 */
public record Standing(State state, double best, double gap, double beat) {
    public enum State {
        /** Alone at the best price (or better than the last market data: just placed). */
        TOP,
        /** At the best price, with other orders there too. */
        MATCHED,
        /** Someone has a better price. */
        OUTBID,
        /** Nothing left to fill. */
        FILLED,
        /** No market data for the product. */
        UNKNOWN
    }

    /** The Bazaar's price step. */
    public static final double TICK = 0.1;
    private static final double EPS = 0.0001;

    /**
     * {@code best}: the best competing price; {@code gap}: how far the order is behind it (0 unless outbid);
     * {@code beat}: the price that would put it alone at the top (one tick better than the best).
     */
    public static Standing of(BazaarMenu.Side side, double price, boolean filled, Book.Product p) {
        if (filled) {
            return new Standing(State.FILLED, Double.NaN, 0, Double.NaN);
        }
        if (p == null) {
            return new Standing(State.UNKNOWN, Double.NaN, 0, Double.NaN);
        }
        boolean buy = side == BazaarMenu.Side.BUY;
        Book.Level top = buy ? p.bid1() : p.ask1();
        if (top == null) {
            // Nobody else on this side.
            return new Standing(State.TOP, price, 0, price);
        }
        double best = top.price();
        double beat = round(buy ? best + TICK : Math.max(TICK, best - TICK));
        double diff = buy ? price - best : best - price;
        if (diff > EPS) {
            return new Standing(State.TOP, best, 0, beat);
        }
        if (diff > -EPS) {
            if (top.orders() <= 1) {
                // The only order at the top is ours; the one to watch is the level below.
                Book.Level next = buy ? p.bid2() : p.ask2();
                double nb = next == null ? price : next.price();
                return new Standing(State.TOP, nb, 0, beat);
            }
            return new Standing(State.MATCHED, best, 0, beat);
        }
        return new Standing(State.OUTBID, best, -diff, beat);
    }

    /** {@link #of} for an order read from Manage Orders. */
    public static Standing of(BazaarMenu.Order o, Book.Product p) {
        return of(o.side(), o.price(), o.fullyFilled(), p);
    }

    /**
     * Roughly how many items are queued in front of an order at {@code price} (BtrBz's queue estimate): everything at
     * better prices among the levels we can see, plus what sits at the same price (placed earlier, most likely), less
     * the order's own remaining items when it is part of that level. -1 when the book does not reach that deep.
     */
    public static long itemsAhead(BazaarMenu.Side side, double price, long ownRemaining, Book.Product p) {
        if (p == null) {
            return -1;
        }
        boolean buy = side == BazaarMenu.Side.BUY;
        long ahead = 0;
        boolean reached = false;
        for (Book.Level l : buy ? new Book.Level[] {p.bid1(), p.bid2()} : new Book.Level[] {p.ask1(), p.ask2()}) {
            if (l == null) {
                reached = true;
                break;
            }
            double diff = buy ? l.price() - price : price - l.price();
            if (diff > EPS) {
                ahead += l.amount();
            } else {
                if (diff > -EPS) {
                    ahead += Math.max(0, l.amount() - ownRemaining);
                }
                reached = true;
                break;
            }
        }
        return reached ? ahead : -1;
    }

    /** Hours until {@code items} trade at {@code perHour}; infinite when nothing trades. */
    public static double hoursFor(long items, double perHour) {
        return perHour <= 0 ? Double.POSITIVE_INFINITY : items / perHour;
    }

    public static double round(double price) {
        return Math.round(price * 10) / 10.0;
    }
}
