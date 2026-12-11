package dev.skybz.client.bazaar;

import java.util.List;
import java.util.Locale;

/** Price history pages for a product on the sites Bazaar mods link to (Ctrl+Shift+click, the product panel). */
public final class Links {
    private Links() {}

    public static final List<String> SITES = List.of("Coflnet", "skyblock.bz", "skyblock.finance");

    public static String url(String site, String productId) {
        String id = productId.toUpperCase(Locale.ROOT).replace(' ', '_');
        String enc = java.net.URLEncoder.encode(id, java.nio.charset.StandardCharsets.UTF_8);
        return switch (site) {
            case "skyblock.bz" -> "https://www.skyblock.bz/product/" + enc;
            case "skyblock.finance" -> "https://skyblock.finance/items/" + enc;
            default -> "https://sky.coflnet.com/item/" + enc;
        };
    }
}
