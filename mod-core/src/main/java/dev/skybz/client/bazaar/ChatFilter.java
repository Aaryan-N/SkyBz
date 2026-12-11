package dev.skybz.client.bazaar;

import java.util.Locale;

/**
 * Chat lines to hide (Bazaar Utils' and BtrBz's cleanup): the Bazaar's passing progress messages and, optionally, the
 * stash reminder Hypixel repeats every minute. Hidden lines are still read by SkyBz (fills, claims, the stash count).
 */
public final class ChatFilter {
    private ChatFilter() {}

    /** "[Bazaar] Submitting buy order...", "[Bazaar] Claiming order...", "[Bazaar] Putting goods in escrow..." */
    public static boolean bazaarProgress(String line) {
        String l = BazaarMenu.clean(line);
        return l.startsWith("[Bazaar]") && (l.endsWith("...") || l.endsWith("…"));
    }

    /** The minute stash reminder: "You have 12 materials stashed away!", its "(This totals ...)" and "CLICK HERE" lines. */
    public static boolean stashReminder(String line) {
        String l = BazaarMenu.clean(line).toLowerCase(Locale.ROOT);
        return l.matches("you have [\\d,]+ (items?|materials?) stashed away!?") || l.startsWith("(this totals ")
                || (l.contains("click here") && l.contains("pick") && l.contains("up") && !l.contains("didn't fit"));
    }

    public static boolean hide(String line, boolean progress, boolean stash) {
        return (progress && bazaarProgress(line)) || (stash && stashReminder(line));
    }
}
