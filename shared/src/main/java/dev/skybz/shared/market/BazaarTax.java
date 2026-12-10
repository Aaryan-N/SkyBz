package dev.skybz.shared.market;

/**
 * Bazaar sales tax and order slots by Bazaar Flipper level (Account Upgrades in the Community Shop). Tax is taken when
 * the coins of a sell offer are claimed, so it is the level at claim time that counts. Mirrors backend-rs
 * {@code market::tax}.
 */
public enum BazaarTax {
    /** No Bazaar Flipper upgrade: 1.25% tax, 14 order slots. */
    NONE(0.0125, 14),
    /** Bazaar Flipper I (free): 1.125% tax, 21 order slots. */
    FLIPPER_I(0.01125, 21),
    /** Bazaar Flipper II: 1% tax, 28 order slots. */
    FLIPPER_II(0.01, 28);

    /** Prices on the Bazaar move in steps of 0.1 coins. */
    public static final double TICK = 0.1;

    private final double rate;
    private final int orderSlots;

    BazaarTax(double rate, int orderSlots) {
        this.rate = rate;
        this.orderSlots = orderSlots;
    }

    public double rate() {
        return rate;
    }

    public int orderSlots() {
        return orderSlots;
    }

    /** Coins received for one item sold at {@code price} after tax. */
    public double proceeds(double price) {
        return price * (1 - rate);
    }

    /** Profit per item for buying at {@code buyPrice} and selling at {@code sellPrice}, after tax. */
    public double netPerItem(double buyPrice, double sellPrice) {
        return proceeds(sellPrice) - buyPrice;
    }

    /** Rounds a price to the Bazaar's 0.1-coin grid (half up), so floating-point noise never reaches the game. */
    public static double toTick(double price) {
        return Math.round(price * 10) / 10.0;
    }
}
