package dev.skybz.client.exec;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The words Hypixel's Bazaar uses in its menus and chat. They are written from memory of the game, not read from it:
 * turn on record mode ({@code /skybz exec record}) and compare with {@code config/skybz/menus.log} before trusting
 * AUTO mode. Everything that has to match lives here, so calibrating means editing this file only.
 */
public final class BazaarText {
    private BazaarText() {}

    // Buttons (item names in menus).
    public static final String CREATE_BUY_ORDER = "Create Buy Order";
    public static final String CREATE_SELL_OFFER = "Create Sell Offer";
    public static final String SELL_INSTANTLY = "Sell Instantly";
    public static final String CUSTOM_AMOUNT = "Custom Amount";
    public static final String CUSTOM_PRICE = "Custom Price";
    public static final String MANAGE_ORDERS = "Manage Orders";
    public static final String CANCEL_ORDER = "Cancel Order";
    /** In a filled buy order's options: turns it into a sell offer without claiming. */
    public static final String FLIP_ORDER = "Flip Order";

    // Menu titles (matched as "contains").
    public static final String TITLE_AMOUNT = "How many do you want";
    public static final String TITLE_BUY_PRICE = "How much do you want to pay";
    public static final String TITLE_SELL_PRICE = "At what price are you selling";
    public static final String TITLE_CONFIRM_BUY = "Confirm Buy Order";
    public static final String TITLE_CONFIRM_SELL = "Confirm Sell Offer";
    public static final String TITLE_ORDERS = "Bazaar Orders";
    public static final String TITLE_ORDER_OPTIONS = "Order options";

    private static final String NUM = "([0-9][0-9,]*(?:\\.[0-9]+)?)";
    private static final Pattern PRICE_PER_UNIT = Pattern.compile("(?i)price per unit:\\s*" + NUM + "\\s*coins?");
    private static final Pattern AMOUNT = Pattern.compile("(?i)^(?:order|offer|amount|selling|buying)[^:]*:\\s*" + NUM + "x");
    private static final Pattern FILLED = Pattern.compile("(?i)filled:\\s*" + NUM + "\\s*/\\s*" + NUM);
    private static final Pattern TOTAL = Pattern.compile("(?i)^total[^:]*:\\s*" + NUM + "\\s*coins?");
    private static final Pattern ORDER_NAME = Pattern.compile("^(BUY|SELL)\\s+(.+)$");

    private static final Pattern SETUP = Pattern.compile("(?i)^\\[Bazaar\\] (Buy Order|Sell Offer) Setup!");
    private static final Pattern FILL_HINT = Pattern.compile("(?i)^\\[Bazaar\\] Your (Buy Order|Sell Offer) .* was filled!");
    private static final Pattern CLAIM_ITEMS = Pattern.compile("(?i)^\\[Bazaar\\] Claimed " + NUM + "x (.+?) worth " + NUM + " coins");
    private static final Pattern CLAIM_COINS = Pattern.compile("(?i)^\\[Bazaar\\] Claimed " + NUM + " coins from selling " + NUM + "x (.+?) at");
    private static final Pattern CANCELLED = Pattern.compile("(?i)^\\[Bazaar\\] Cancelled!");
    /** "[Bazaar] Order Flipped! 5x Coal for 13.0 coins of total expected profit." */
    private static final Pattern FLIPPED = Pattern.compile("(?i)^\\[Bazaar\\] Order Flipped!");
    private static final Pattern SOLD = Pattern.compile("(?i)^\\[Bazaar\\] Sold " + NUM + "x (.+?) for " + NUM + " coins");
    private static final List<String> REFUSALS = List.of(
            "you need the cookie buff",
            "don't have enough",
            "do not have enough",
            "not enough coins",
            "inventory is full",
            "don't have the space",
            "don't have space",
            "reached the daily limit",
            "daily limit",
            "can't",
            "cannot",
            "too many orders",
            "is not available");

    /** "1,234.5" → 1234.5 */
    public static double number(String s) {
        return Double.parseDouble(s.replace(",", ""));
    }

    public static String clean(String s) {
        return s == null ? "" : s.replaceAll("§.", "").trim();
    }

    /** Prices as typed into the sign: one decimal, no grouping. */
    public static String priceText(double price) {
        return String.format(Locale.ROOT, "%.1f", price);
    }

    public static Double pricePerUnit(List<String> lore) {
        for (String l : lore) {
            Matcher m = PRICE_PER_UNIT.matcher(l);
            if (m.find()) {
                return number(m.group(1));
            }
        }
        return null;
    }

    /** The order's size: from "Filled: x/y" when present, else an "Order amount: 64x" style line. */
    public static Long amount(List<String> lore) {
        long[] f = filled(lore);
        if (f != null) {
            return f[1];
        }
        for (String l : lore) {
            Matcher m = AMOUNT.matcher(l.trim());
            if (m.find()) {
                return (long) number(m.group(1));
            }
        }
        return null;
    }

    /** {filled, amount} from "Filled: 32/64", or null. */
    public static long[] filled(List<String> lore) {
        for (String l : lore) {
            Matcher m = FILLED.matcher(l);
            if (m.find()) {
                return new long[] {(long) number(m.group(1)), (long) number(m.group(2))};
            }
        }
        return null;
    }

    public static Double total(List<String> lore) {
        for (String l : lore) {
            Matcher m = TOTAL.matcher(l.trim());
            if (m.find()) {
                return number(m.group(1));
            }
        }
        return null;
    }

    /** An order in Manage Orders: "BUY Enchanted Diamond" → {"BUY", "Enchanted Diamond"}. */
    public static String[] orderName(String slotName) {
        Matcher m = ORDER_NAME.matcher(slotName.trim());
        return m.matches() ? new String[] {m.group(1).toUpperCase(Locale.ROOT), m.group(2).trim()} : null;
    }

    public static boolean setup(String chat) {
        return SETUP.matcher(chat).find();
    }

    public static boolean fillHint(String chat) {
        return FILL_HINT.matcher(chat).find();
    }

    public static boolean flipped(String chat) {
        return FLIPPED.matcher(clean(chat)).find();
    }

    public static boolean cancelled(String chat) {
        return CANCELLED.matcher(chat).find();
    }

    /** Items received from a buy order: amount, or -1 when the line is not one. */
    public static long claimedItems(String chat, String name) {
        Matcher m = CLAIM_ITEMS.matcher(chat);
        return m.find() && sameName(m.group(2), name) ? (long) number(m.group(1)) : -1;
    }

    /** Items whose coins were received from a sell offer, or -1. */
    public static long claimedSold(String chat, String name) {
        Matcher m = CLAIM_COINS.matcher(chat);
        return m.find() && sameName(m.group(3), name) ? (long) number(m.group(2)) : -1;
    }

    /** {items, coins} from an instant sell, or null. */
    public static double[] sold(String chat, String name) {
        Matcher m = SOLD.matcher(chat);
        return m.find() && sameName(m.group(2), name) ? new double[] {number(m.group(1)), number(m.group(3))} : null;
    }

    /** A Bazaar or SkyBlock refusal ("You don't have enough coins", "You need the Cookie Buff", ...). */
    public static boolean refusal(String chat) {
        String l = chat.toLowerCase(Locale.ROOT);
        if (!(l.startsWith("[bazaar]") || l.contains("cookie buff") || l.startsWith("you "))) {
            return false;
        }
        for (String r : REFUSALS) {
            if (l.contains(r)) {
                return true;
            }
        }
        return false;
    }

    /** Names compared ignoring case and anything that is not a letter or digit. */
    public static boolean sameName(String a, String b) {
        return norm(a).equals(norm(b));
    }

    private static String norm(String s) {
        StringBuilder out = new StringBuilder();
        for (char c : clean(s).toCharArray()) {
            if (Character.isLetterOrDigit(c)) {
                out.append(Character.toLowerCase(c));
            }
        }
        return out.toString();
    }
}
