package dev.skybz.client.net;

import java.util.List;
import java.util.Map;

/**
 * The backend's JSON, as records Gson fills in by field name. Only the fields the mod shows are declared; the backend
 * may send more. Boxed types are the ones the backend can send as null.
 */
public final class Api {
    private Api() {}

    public record Health(String status, String database, Long marketAgeMs, long uptimeMs, String version, int protocol) {}

    public record Control(String mode, boolean killed, String killReason, Long killedAt, boolean dryRun) {
        public boolean running() {
            return !killed && "running".equals(mode);
        }

        public String label() {
            return killed ? "KILLED" : mode == null ? "?" : mode.toUpperCase(java.util.Locale.ROOT);
        }
    }

    public record Order(String id, String side, double price, int amount, int filled, int claimed, String state, int reprices,
            long placedAt) {
        public boolean live() {
            return "open".equals(state) || "placing".equals(state);
        }
    }

    public record OpenFlip(String id, String productId, boolean paper, String state, long openedAt, Order buy, List<Order> sells, int held,
            int boughtItems, double boughtCoins, int soldItems, double soldCoins, double expectedProfit, boolean stopLoss,
            boolean stopBuying) {
        public int sold() {
            return sells == null ? 0 : sells.stream().mapToInt(Order::filled).sum();
        }

        /** The sell offer that is up now, or null. */
        public Order liveSell() {
            if (sells == null) {
                return null;
            }
            Order last = null;
            for (Order o : sells) {
                if (o.live()) {
                    last = o;
                }
            }
            return last;
        }

        public double avgCost() {
            return boughtItems == 0 ? 0 : boughtCoins / boughtItems;
        }

        /** Profit on what has been sold so far, at the average cost. */
        public double realized() {
            return soldCoins - soldItems * avgCost();
        }
    }

    public record Risk(double budgetCap, double perItemCap, double dailyBuyCap, int maxOpenOrders, double minMargin, double maxRisk,
            List<String> blacklist, List<String> whitelist) {}

    public record Manager(Control control, List<OpenFlip> open, double committed, int slots, int slotsUsed, double placedToday, Risk risk,
            boolean buyingDone) {}

    public record Paper(double purse, double locked, double inventory, double equity, double startedWith) {}

    public record Orders(Manager manager, Paper paper, Executor executor) {}

    /** The in-game executor as the engine last heard from it (it runs in SkyCoord now). */
    public record Executor(boolean connected, boolean ready, String fault, Integer queued, Long lastSeen, String mode, String player, Double purse,
            Boolean cookie, Boolean skyblock, String message, String version, Integer freeSlots, Long stash) {}

    public record Flag(String kind, double risk, String reason) {}

    /** A scored product from /flips. */
    public record Candidate(String productId, boolean eligible, double buyAt, double sellAt, double margin, int quantity, double capital,
            double cycleHours, double profitPerHour, double profitPerCycle, double risk, double score, List<Flag> flags, double bestBid,
            double bestAsk, double netPerItem, double instaSellsPerHour, double instaBuysPerHour, int bidCompetitors, int askCompetitors,
            double buyHours, double sellHours, double confidence, List<String> rejected) {}

    /** {@code /products/{id}}: one product's book, its history and SkyBz's score (null when not scored). */
    public record ProductDetail(String productId, long lastUpdated, History history, Candidate flip, List<Level> bids, List<Level> asks) {}

    public record History(Double medianSpread24h, Double medianMid24h, Double medianMid7d, Double bidChurnPerHour, Double askChurnPerHour,
            Double coverageHours) {}

    public record Level(double price, long amount, int orders) {}

    public record Flips(List<Candidate> flips, long lastUpdated) {}

    public record Notice(long seq, long at, String kind, String productId, String flipId, Double coins, String message) {}

    public record Notices(long boot, long last, List<Notice> notices) {}

    public record Window(int flips, int wins, double profit, double volume) {}

    public record Profit(Map<String, Window> windows) {}

    public record ControlResult(boolean ok, Control control) {}

    public record ErrorBody(String message) {}
}
