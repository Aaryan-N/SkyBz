package dev.skybz.shared.util;

import java.util.Locale;

/** Compact coin formatting used across UI surfaces ("1.42b", "63.4m", "250k"). */
public final class Coins {
    private Coins() {}

    public static String format(double coins) {
        double abs = Math.abs(coins);
        String sign = coins < 0 ? "-" : "";
        if (abs >= 1_000_000_000) {
            return sign + trim(abs / 1_000_000_000d, abs >= 100_000_000_000d ? 0 : 2) + "b";
        }
        if (abs >= 1_000_000) {
            return sign + trim(abs / 1_000_000d, abs >= 100_000_000 ? 0 : 1) + "m";
        }
        if (abs >= 1_000) {
            return sign + trim(abs / 1_000d, abs >= 100_000 ? 0 : 1) + "k";
        }
        return sign + Math.round(abs);
    }

    /**
     * Higher-precision variant for prices that must be told apart ("754.0m", "1.23m", "1.492b"), used
     * where nearby levels (quick / expected / optimistic) would otherwise round to the same text.
     */
    public static String precise(double coins) {
        double abs = Math.abs(coins);
        String sign = coins < 0 ? "-" : "";
        if (abs >= 1_000_000_000) {
            return sign + String.format(Locale.ROOT, "%.3f", abs / 1_000_000_000d) + "b";
        }
        if (abs >= 10_000_000) {
            return sign + String.format(Locale.ROOT, "%.1f", abs / 1_000_000d) + "m";
        }
        if (abs >= 1_000_000) {
            return sign + String.format(Locale.ROOT, "%.2f", abs / 1_000_000d) + "m";
        }
        if (abs >= 1_000) {
            return sign + String.format(Locale.ROOT, "%.1f", abs / 1_000d) + "k";
        }
        return sign + Math.round(abs);
    }

    /** Signed {@link #precise}. */
    public static String signedPrecise(double coins) {
        return (coins > 0 ? "+" : "") + precise(coins);
    }

    /** Signed variant: "+63.4m" / "-700k". */
    public static String signed(double coins) {
        return (coins > 0 ? "+" : "") + format(coins);
    }

    public static String percent(double fraction) {
        return String.format(Locale.ROOT, "%.2f%%", fraction * 100);
    }

    public static String signedPercent(double fraction) {
        return (fraction > 0 ? "+" : "") + percent(fraction);
    }

    /** Parses user input such as "10m", "1.5b", "250k", "2,500,000". Returns -1 on failure. */
    public static long parse(String raw) {
        if (raw == null) {
            return -1;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT).replace(",", "").replace("_", "");
        if (s.isEmpty()) {
            return -1;
        }
        double mult = 1;
        char last = s.charAt(s.length() - 1);
        switch (last) {
            case 'k' -> mult = 1_000;
            case 'm' -> mult = 1_000_000;
            case 'b' -> mult = 1_000_000_000;
            default -> {}
        }
        if (mult != 1) {
            s = s.substring(0, s.length() - 1);
        }
        try {
            double v = Double.parseDouble(s) * mult;
            if (Double.isNaN(v) || v < 0 || v > 1e13) {
                return -1;
            }
            return Math.round(v);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String trim(double v, int decimals) {
        String s = String.format(Locale.ROOT, "%." + decimals + "f", v);
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s;
    }

    /** Human duration: "0.8s", "42s", "4m", "2h 5m", "3d". */
    public static String duration(double seconds) {
        if (seconds < 0) {
            return "?";
        }
        if (seconds < 10) {
            return String.format(Locale.ROOT, "%.1fs", seconds);
        }
        if (seconds < 60) {
            return Math.round(seconds) + "s";
        }
        double min = seconds / 60;
        if (min < 60) {
            return Math.round(min) + "m";
        }
        double h = min / 60;
        if (h < 24) {
            long hh = (long) h;
            long mm = Math.round((h - hh) * 60);
            return mm == 0 ? hh + "h" : hh + "h " + mm + "m";
        }
        return Math.round(h / 24) + "d";
    }

    /** "~4-9 min" style sell-time ranges. */
    public static String minutesRange(double low, double high) {
        return "~" + duration(low * 60) + "-" + duration(high * 60);
    }
}
