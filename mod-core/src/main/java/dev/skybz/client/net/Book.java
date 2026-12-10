package dev.skybz.client.net;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Every product's top of book, from the backend's {@code /api/v1/market/book}: the best two levels of each side with
 * their order counts, the hourly flows, and the in-game name. The Bazaar overlays use it to tell whether an order is
 * at the top, matched or outbid, and to look products up by the name a menu shows.
 */
public final class Book {
    /** One price level: its price, how many orders sit there, and how many items they hold. */
    public record Level(double price, int orders, long amount) {}

    /**
     * One product. {@code bid1}/{@code bid2} are the best and second-best buy orders (highest first), {@code ask1}/
     * {@code ask2} the best sell offers (lowest first); any may be null.
     */
    public record Product(String id, String name, Level bid1, Level bid2, Level ask1, Level ask2, double sellsPerHour,
            double buysPerHour) {
        public Double bestBid() {
            return bid1 == null ? null : bid1.price();
        }

        public Double bestAsk() {
            return ask1 == null ? null : ask1.price();
        }

        public String displayName() {
            return name != null && !name.isBlank() ? name : dev.skybz.client.Format.product(id);
        }
    }

    public final long lastUpdated;
    private final Map<String, Product> byId;
    private final Map<String, Product> byName;

    public Book(long lastUpdated, Map<String, Product> byId) {
        this.lastUpdated = lastUpdated;
        this.byId = Map.copyOf(byId);
        Map<String, Product> names = new HashMap<>();
        for (Product p : byId.values()) {
            names.putIfAbsent(key(p.displayName()), p);
        }
        for (Product p : byId.values()) {
            // The id read as words ("ENCHANTED_COAL" → "enchantedcoal") also finds a product whose name did not load.
            names.putIfAbsent(key(p.id()), p);
        }
        this.byName = Map.copyOf(names);
    }

    public static final Book EMPTY = new Book(0, Map.of());

    public Product get(String id) {
        return id == null ? null : byId.get(id.toUpperCase(Locale.ROOT));
    }

    /** The product a menu calls {@code name} ("Enchanted Coal", "§aEnchanted Coal"), or null. */
    public Product byName(String name) {
        return name == null ? null : byName.get(key(name));
    }

    public Collection<Product> all() {
        return byId.values();
    }

    public int size() {
        return byId.size();
    }

    /** Lower case letters and digits only, so colour codes, spaces and punctuation never stop a match. */
    static String key(String s) {
        String t = s.replaceAll("§.", "").toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                b.append(c);
            }
        }
        return b.toString();
    }

    /** Parses the backend's answer; anything malformed is skipped rather than failing the whole book. */
    public static Book parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        long updated = root.has("lastUpdated") && !root.get("lastUpdated").isJsonNull() ? root.get("lastUpdated").getAsLong() : 0;
        Map<String, Product> map = new HashMap<>();
        JsonArray list = root.has("products") ? root.getAsJsonArray("products") : new JsonArray();
        for (JsonElement e : list) {
            try {
                JsonObject o = e.getAsJsonObject();
                String id = o.get("i").getAsString();
                String name = o.has("n") && !o.get("n").isJsonNull() ? o.get("n").getAsString() : null;
                Level[] b = side(o.get("b"));
                Level[] a = side(o.get("a"));
                double s = o.has("s") ? o.get("s").getAsDouble() : 0;
                double u = o.has("u") ? o.get("u").getAsDouble() : 0;
                map.put(id, new Product(id, name, b[0], b[1], a[0], a[1], s, u));
            } catch (RuntimeException ignored) {
                // one bad entry
            }
        }
        return new Book(updated, map);
    }

    private static Level[] side(JsonElement e) {
        Level[] out = new Level[2];
        if (e == null || !e.isJsonArray()) {
            return out;
        }
        JsonArray arr = e.getAsJsonArray();
        for (int i = 0; i < Math.min(2, arr.size()); i++) {
            JsonElement l = arr.get(i);
            if (l != null && l.isJsonArray() && l.getAsJsonArray().size() >= 3) {
                JsonArray v = l.getAsJsonArray();
                out[i] = new Level(v.get(0).getAsDouble(), v.get(1).getAsInt(), v.get(2).getAsLong());
            }
        }
        return out;
    }
}
