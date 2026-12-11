package dev.skybz.client.bazaar;

import dev.skybz.client.net.Book;

/**
 * The arithmetic of a Bazaar flip: buy with a buy order one tick above the best, sell with a sell offer one tick under
 * the best, and pay the tax on the sale only (when the coins are claimed).
 */
public final class FlipMath {
    private FlipMath() {}

    /** Coins kept per item when buying at {@code buy} and selling at {@code sell}, after the tax. */
    public static double net(double buy, double sell, double taxPercent) {
        return sell * (1 - taxPercent / 100.0) - buy;
    }

    public static double margin(double buy, double sell, double taxPercent) {
        return buy <= 0 ? 0 : net(buy, sell, taxPercent) / buy;
    }

    /** The lowest sell price that loses nothing on items that cost {@code cost} each. */
    public static double breakEven(double cost, double taxPercent) {
        double t = 1 - taxPercent / 100.0;
        return t <= 0 ? Double.NaN : Math.ceil(cost / t * 10) / 10.0;
    }

    /** The flip as the book stands: buy one tick over the best buy order, sell one tick under the best sell offer. */
    public record Quote(double buyAt, double sellAt, double net, double margin, double sellsPerHour, double buysPerHour) {
        /** Items per hour the slower side moves: what limits how fast a flip of this product can turn over. */
        public double flowPerHour() {
            return Math.min(sellsPerHour, buysPerHour);
        }

        /** Profit per hour if the order took all of the slower side's flow. */
        public double ceilingPerHour() {
            return Math.max(0, net) * flowPerHour();
        }
    }

    /** Null when either side of the book is empty. */
    public static Quote quote(Book.Product p, double taxPercent) {
        if (p == null || p.bestBid() == null || p.bestAsk() == null) {
            return null;
        }
        double buy = Standing.round(p.bestBid() + Standing.TICK);
        double sell = Standing.round(Math.max(Standing.TICK, p.bestAsk() - Standing.TICK));
        return new Quote(buy, sell, net(buy, sell, taxPercent), margin(buy, sell, taxPercent), p.sellsPerHour(), p.buysPerHour());
    }
}
