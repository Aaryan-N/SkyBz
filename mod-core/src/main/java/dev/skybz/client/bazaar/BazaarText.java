package dev.skybz.client.bazaar;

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

    /** A Bazaar menu (the main page, a product, its amount/price/confirm screens, Manage Orders): what the executor uses. */
    public static boolean bazaarMenu(String title) {
        if (title == null) {
            return false;
        }
        String t = clean(title);
        return t.contains("Bazaar") || t.contains("\u279C") || t.contains(TITLE_AMOUNT) || t.contains(TITLE_BUY_PRICE)
                || t.contains(TITLE_SELL_PRICE) || t.contains(TITLE_CONFIRM_BUY) || t.contains(TITLE_CONFIRM_SELL)
                || t.contains(TITLE_ORDER_OPTIONS);
    }

    private static final String NUM = "([0-9][0-9,]*(?:\\.[0-9]+)?)";
    private static final Pattern PRICE_PER_UNIT = Pattern.compile("(?i)price per unit:\\s*" + NUM + "\\s*coins?");
    private static final Pattern AMOUNT = Pattern.compile("(?i)^(?:order|offer|amount|selling|buying)[^:]*:\\s*" + NUM + "x");
    /** "Filled: 545/1.6k (35%)": Hypixel shortens big totals, so the total is only a fallback for the amount. */
    private static final Pattern FILLED = Pattern.compile("(?i)filled:\\s*([0-9][0-9,.]*[kmb]?)\\s*/\\s*([0-9][0-9,.]*[kmb]?)");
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
    // Every Bazaar message about an order, for knowing where each order is (formats from Hypixel's chat).
    private static final Pattern SEEN_FILLED = Pattern.compile("(?i)^\\[Bazaar\\] Your (Buy Order|Sell Offer) for " + NUM + "x (.+?) was filled!");
    private static final Pattern SEEN_CANCEL_BUY = Pattern.compile("(?i)^\\[Bazaar\\] Cancelled! Refunded " + NUM + " coins from cancelling Buy Order");
    private static final Pattern SEEN_CANCEL_SELL = Pattern.compile("(?i)^\\[Bazaar\\] Cancelled! Refunded " + NUM + "x (.+?) from cancelling Sell Offer");
    private static final Pattern SEEN_CLAIM_BUY = Pattern.compile("(?i)^\\[Bazaar\\] Claimed " + NUM + "x (.+?) worth .+? coins bought for ([0-9.,]+[kmb]?) each");
    private static final Pattern SEEN_CLAIM_SELL = Pattern.compile("(?i)^\\[Bazaar\\] Claimed " + NUM + " coins from selling " + NUM + "x (.+?) at ([0-9.,]+[kmb]?) each");
    private static final Pattern SEEN_SETUP = Pattern.compile("(?i)^\\[Bazaar\\] (Buy Order|Sell Offer) Setup! " + NUM + "x (.+?) for " + NUM + " coins");
    private static final Pattern SEEN_FLIPPED = Pattern.compile("(?i)^\\[Bazaar\\] Order Flipped! " + NUM + "x (.+?) for ");

    /** What a Bazaar message says about an order: kind (filled, cancelled, claimed, setup, flipped), side and the rest. */
    public record Seen(String kind, String side, String name, Long amount, Double coins, Double price) {}

    /** The order event in a chat line (formatting codes removed), or null. */
    public static Seen seen(String chat) {
        Matcher m;
        if ((m = SEEN_FILLED.matcher(chat)).find()) {
            return new Seen("filled", side(m.group(1)), m.group(3).trim(), (long) number(m.group(2)), null, null);
        }
        if ((m = SEEN_CANCEL_BUY.matcher(chat)).find()) {
            return new Seen("cancelled", "buy", null, null, number(m.group(1)), null);
        }
        if ((m = SEEN_CANCEL_SELL.matcher(chat)).find()) {
            return new Seen("cancelled", "sell", m.group(2).trim(), (long) number(m.group(1)), null, null);
        }
        if ((m = SEEN_CLAIM_BUY.matcher(chat)).find()) {
            return new Seen("claimed", "buy", m.group(2).trim(), (long) number(m.group(1)), null, shortNumber(m.group(3)));
        }
        if ((m = SEEN_CLAIM_SELL.matcher(chat)).find()) {
            return new Seen("claimed", "sell", m.group(3).trim(), (long) number(m.group(2)), number(m.group(1)), shortNumber(m.group(4)));
        }
        if ((m = SEEN_SETUP.matcher(chat)).find()) {
            return new Seen("setup", side(m.group(1)), m.group(3).trim(), (long) number(m.group(2)), number(m.group(4)), null);
        }
        if ((m = SEEN_FLIPPED.matcher(chat)).find()) {
            return new Seen("flipped", "sell", m.group(2).trim(), (long) number(m.group(1)), null, null);
        }
        return null;
    }

    private static String side(String what) {
        return what.toLowerCase(Locale.ROOT).startsWith("buy") ? "buy" : "sell";
    }

    /** "202k" → 202000, "4.8M" → 4800000, "1,234.5" → 1234.5. */
    static double shortNumber(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        double mult = t.endsWith("k") ? 1e3 : t.endsWith("m") ? 1e6 : t.endsWith("b") ? 1e9 : 1;
        return number(mult == 1 ? t : t.substring(0, t.length() - 1)) * mult;
    }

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
            "reached your maximum",
            "is not available");

    private static final java.util.regex.Pattern STASH_COUNT = java.util.regex.Pattern.compile(
            "(?i)you (?:have|still have) ([\\d,]+) (?:items?|materials?)(?: stashed away| totalling| in there)");

    /**
     * Items waiting in the stash, from Hypixel's stash messages (as on the SkyBlock wiki): the minute reminder "You
     * have 12 materials stashed away!", "You still have 5 items in there!", 0 for "You picked up all items from your
     * material stash!" and -1 ("some, count unknown") for "One or more items didn't fit in your inventory and were
     * added to your material stash!". Null for any other line.
     */
    public static Long stash(String line) {
        String l = clean(line);
        java.util.regex.Matcher m = STASH_COUNT.matcher(l);
        if (m.find()) {
            return (long) number(m.group(1));
        }
        String low = l.toLowerCase(Locale.ROOT);
        if (low.startsWith("you picked up all items from your") && low.contains("stash")) {
            return 0L;
        }
        if (low.contains("didn't fit in your inventory") && low.contains("stash")) {
            return -1L;
        }
        return null;
    }

    /** Hypixel could not empty the stash: "Couldn't unstash your material stash! Your inventory is full!" */
    public static boolean stashBlocked(String line) {
        return clean(line).toLowerCase(Locale.ROOT).startsWith("couldn't unstash");
    }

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

    /** The order's amount: "Order amount: 1,557x" (exact), else the total of "Filled: x/y". */
    public static Long amount(List<String> lore) {
        for (String l : lore) {
            Matcher m = AMOUNT.matcher(l.trim());
            if (m.find()) {
                return (long) number(m.group(1));
            }
        }
        long[] f = filled(lore);
        return f == null ? null : f[1];
    }

    /** {filled, amount} from "Filled: 32/64", or null. */
    public static long[] filled(List<String> lore) {
        for (String l : lore) {
            Matcher m = FILLED.matcher(l);
            if (m.find()) {
                return new long[] {Math.round(shortNumber(m.group(1))), Math.round(shortNumber(m.group(2)))};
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

    /**
     * Names compared ignoring case, anything that is not a letter or digit, and word order: the backend's fallback
     * "Shard Bonzo" is the game's "Bonzo Shard", "Essence Forest" its "Forest Essence".
     */
    public static boolean sameName(String a, String b) {
        return norm(a).equals(norm(b)) || words(a).equals(words(b));
    }

    /** Every word of {@code name} appears in {@code text} (a menu title such as "Bazaar ➜ Bonzo Shard"). */
    public static boolean hasWords(String text, String name) {
        List<String> have = words(text);
        List<String> want = words(name);
        return !want.isEmpty() && have.containsAll(want);
    }

    private static List<String> words(String s) {
        List<String> out = new java.util.ArrayList<>();
        for (String w : clean(s).toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!w.isEmpty()) {
                out.add(w);
            }
        }
        out.sort(null);
        return out;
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
