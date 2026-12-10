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

    public static double round(double price) {
        return Math.round(price * 10) / 10.0;
    }
}
