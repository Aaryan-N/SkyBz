package dev.skybz.client;

import dev.skybz.shared.util.Coins;
import java.util.Locale;

/** Text formatting for the in-game UI. */
public final class Format {
    private Format() {}

    public static String coins(double v) {
        return Coins.format(v);
    }

    public static String signed(double v) {
        return Coins.signed(v);
    }

    /** An exact Bazaar price on the 0.1 grid: "8,888.6". */
    public static String price(double v) {
        String s = String.format(Locale.ROOT, "%,.1f", v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    public static String pct(double fraction) {
        return String.format(Locale.ROOT, "%.1f%%", fraction * 100);
    }

    public static String ago(long thenMs, long nowMs) {
        return Coins.duration(Math.max(0, nowMs - thenMs) / 1000.0) + " ago";
    }

    public static String duration(long ms) {
        return Coins.duration(Math.max(0, ms) / 1000.0);
    }

    /** "ENCHANTED_COPPER_BLOCK" → "Enchanted Copper Block"; ":" variants keep their number ("Ink Sack 3"). */
    public static String product(String id) {
        if (id == null || id.isEmpty()) {
            return "?";
        }
        StringBuilder out = new StringBuilder();
        for (String w : id.replace(':', '_').split("_")) {
            if (w.isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase(Locale.ROOT));
        }
        return out.toString();
    }
}
