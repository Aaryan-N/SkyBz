package dev.skybz.client.bazaar;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asks for several clicks before an instant trade in the Bazaar menus (Bazaar Utils' "restriction rules", BtrBz's
 * insta-sell guard): Sell Instantly, Sell Inventory Now, Sell Sacks Now and Buy Instantly. Only for your own clicks
 * (the executor clicks through the game, not the mouse), and only when the click is worth at least the threshold.
 */
public final class ClickGuard {
    public static final long WINDOW_MS = 2_000;
    private static final Pattern COINS = Pattern.compile("(?i)([\\d,]+(?:\\.\\d+)?)\\s*coins");

    private int lastIndex = -1;
    private String lastName = "";
    private long firstAt;
    private int count;

    /** Whether a button with this name trades instantly. */
    public static boolean guarded(String name) {
        String n = BazaarMenu.clean(name).toLowerCase(Locale.ROOT);
        return n.equals("sell instantly") || n.equals("buy instantly") || n.startsWith("sell inventory now") || n.startsWith("sell sacks now");
    }

    /** The largest coin amount in the button's lore ("You earn: 1,234,567 coins"), or 0. */
    public static double worth(java.util.List<String> lore) {
        double best = 0;
        for (String l : lore) {
            Matcher m = COINS.matcher(BazaarMenu.clean(l));
            while (m.find()) {
                try {
                    best = Math.max(best, Double.parseDouble(m.group(1).replace(",", "")));
                } catch (NumberFormatException e) {
                    // not a number
                }
            }
        }
        return best;
    }

    /**
     * A click on {@code index}. Returns null to let it through, or the number of clicks still needed (the click is
     * then blocked).
     */
    public Integer click(int index, String name, java.util.List<String> lore, int clicksNeeded, double minCoins, long now) {
        if (!guarded(name)) {
            return null;
        }
        double worth = worth(lore);
        // Sell Inventory/Sacks with nothing to sell shows no coins: nothing to protect.
        if (minCoins > 0 && worth < minCoins) {
            return null;
        }
        if (index != lastIndex || !name.equals(lastName) || now - firstAt > WINDOW_MS) {
            lastIndex = index;
            lastName = name;
            firstAt = now;
            count = 0;
        }
        count++;
        if (count >= clicksNeeded) {
            lastIndex = -1;
            count = 0;
            return null;
        }
        return clicksNeeded - count;
    }
}
