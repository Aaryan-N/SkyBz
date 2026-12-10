package dev.skybz.client.bazaar;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads Hypixel's Bazaar menus: which menu is open, and the player's orders in Manage Orders. Text only (colour codes
 * removed), so it is tested without Minecraft. The wording is Hypixel's as of 2026, as other Bazaar mods also read it:
 * titles "Your Bazaar Orders", "Order options", "How many do you want?", "How much do you want to pay?", "At what price
 * are you selling?", "Confirm Buy Order", "Confirm Sell Offer"; orders named "BUY Coal" / "SELL Coal" with the lore
 * lines "Order amount: 64x", "Filled: 32/64", "Price per unit: 4.5 coins" and "You have 32 items to claim!".
 */
public final class BazaarMenu {
    private BazaarMenu() {}

    public enum Kind {
        /** One product's page (Buy Instantly, Sell Instantly, Create Buy Order, Create Sell Offer, View Graphs). */
        PRODUCT,
        /** A category or group of products. */
        CATEGORY,
        /** Manage Orders. */
        ORDERS,
        /** The menu for one order: Cancel Order, Flip Order. */
        ORDER_OPTIONS,
        /** Quantity for a buy order or an instant buy. */
        AMOUNT,
        BUY_PRICE,
        SELL_PRICE,
        CONFIRM_BUY,
        CONFIRM_SELL,
        CONFIRM_INSTANT,
        /** Not a Bazaar menu. */
        NONE
    }

    /** One slot of the menu's own grid (not the player's inventory). Index 0 is the top left. */
    public record Slot(int index, String name, List<String> lore) {
        public Slot {
            name = clean(name);
            List<String> l = new ArrayList<>();
            if (lore != null) {
                for (String s : lore) {
                    l.add(clean(s));
                }
            }
            lore = List.copyOf(l);
        }

        boolean loreContains(String part) {
            String p = part.toLowerCase(Locale.ROOT);
            for (String s : lore) {
                if (s.toLowerCase(Locale.ROOT).contains(p)) {
                    return true;
                }
            }
            return false;
        }
    }

    public enum Side {
        BUY,
        SELL
    }

    /**
     * One of the player's orders as Manage Orders shows it. {@code toClaimItems}/{@code toClaimCoins} are what is
     * waiting to be claimed (0 when nothing).
     */
    public record Order(int slot, Side side, String name, double price, long amount, long filled, long toClaimItems, double toClaimCoins,
            boolean expired) {
        public boolean fullyFilled() {
            return amount > 0 && filled >= amount;
        }

        public double fillRatio() {
            return amount <= 0 ? 0 : Math.min(1, filled / (double) amount);
        }

        /** Coins still tied up: unfilled part of a buy order, or the value of the unsold part of a sell offer. */
        public double openValue() {
            return Math.max(0, amount - filled) * price;
        }
    }

    public static String clean(String s) {
        return s == null ? "" : s.replaceAll("§.", "").trim();
    }

    /** Which Bazaar menu {@code title} with these slots is. */
    public static Kind classify(String title, List<Slot> slots) {
        String t = clean(title);
        String l = t.toLowerCase(Locale.ROOT);
        if (l.contains("bazaar orders")) {
            return Kind.ORDERS;
        }
        if (l.equals("order options")) {
            return Kind.ORDER_OPTIONS;
        }
        if (l.startsWith("how many do you want")) {
            return Kind.AMOUNT;
        }
        if (l.startsWith("how much do you want to pay")) {
            return Kind.BUY_PRICE;
        }
        if (l.startsWith("at what price are you selling")) {
            return Kind.SELL_PRICE;
        }
        if (l.startsWith("confirm buy order")) {
            return Kind.CONFIRM_BUY;
        }
        if (l.startsWith("confirm sell offer")) {
            return Kind.CONFIRM_SELL;
        }
        if (l.startsWith("confirm instant")) {
            return Kind.CONFIRM_INSTANT;
        }
        if (t.contains("➜")) {
            for (Slot s : slots) {
                String n = s.name().toLowerCase(Locale.ROOT);
                if (n.equals("view graphs") || n.equals("create buy order") || n.equals("create sell offer")) {
                    return Kind.PRODUCT;
                }
            }
            return Kind.CATEGORY;
        }
        return Kind.NONE;
    }

    /** The product a product page shows: the title after its last arrow ("Coal ➜ Enchanted Coal" → "Enchanted Coal"). */
    public static String productName(String title) {
        String t = clean(title);
        int i = t.lastIndexOf('➜');
        return i < 0 ? t : t.substring(i + 1).trim();
    }

    private static final String NUM = "([0-9][0-9,]*(?:\\.[0-9]+)?)";
    private static final Pattern NAME = Pattern.compile("^(BUY|SELL)\\s+(.+)$");
    private static final Pattern AMOUNT = Pattern.compile("(?i)^(?:order|offer) amount:\\s*" + NUM + "x");
    private static final Pattern FILLED = Pattern.compile("(?i)^filled:\\s*" + NUM + "(k?)\\s*/\\s*" + NUM + "(k?)");
    private static final Pattern PRICE = Pattern.compile("(?i)price per unit:\\s*" + NUM + "\\s*coins?");
    private static final Pattern CLAIM_ITEMS = Pattern.compile("(?i)you have\\s+" + NUM + "\\s+items?\\s+to claim");
    private static final Pattern CLAIM_COINS = Pattern.compile("(?i)you have\\s+" + NUM + "\\s+coins?\\s+to claim");

    /** The player's orders in a Manage Orders menu, in slot order. */
    public static List<Order> orders(List<Slot> slots) {
        List<Order> out = new ArrayList<>();
        for (Slot s : slots) {
            Order o = order(s);
            if (o != null) {
                out.add(o);
            }
        }
        return out;
    }

    /** The order a Manage Orders slot shows, or null when the slot is not an order. */
    public static Order order(Slot s) {
        Matcher n = NAME.matcher(s.name());
        if (!n.matches()) {
            return null;
        }
        Side side = n.group(1).equals("BUY") ? Side.BUY : Side.SELL;
        double price = -1;
        long amount = -1;
        long filled = 0;
        long claimItems = 0;
        double claimCoins = 0;
        boolean expired = false;
        for (String line : s.lore()) {
            Matcher m;
            if ((m = AMOUNT.matcher(line)).find()) {
                amount = (long) num(m.group(1));
            } else if ((m = FILLED.matcher(line)).find()) {
                filled = (long) (num(m.group(1)) * (m.group(2).isEmpty() ? 1 : 1000));
                if (amount < 0) {
                    amount = (long) (num(m.group(3)) * (m.group(4).isEmpty() ? 1 : 1000));
                }
            } else if ((m = PRICE.matcher(line)).find()) {
                price = num(m.group(1));
            } else if ((m = CLAIM_ITEMS.matcher(line)).find()) {
                claimItems = (long) num(m.group(1));
            } else if ((m = CLAIM_COINS.matcher(line)).find()) {
                claimCoins = num(m.group(1));
            } else if (line.toLowerCase(Locale.ROOT).contains("expired")) {
                expired = true;
            }
        }
        if (price < 0 || amount <= 0) {
            return null;
        }
        return new Order(s.index(), side, n.group(2).trim(), price, amount, Math.min(filled, amount), claimItems, claimCoins, expired);
    }

    static double num(String s) {
        return Double.parseDouble(s.replace(",", ""));
    }
}
