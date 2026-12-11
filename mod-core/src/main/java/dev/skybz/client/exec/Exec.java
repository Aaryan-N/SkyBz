package dev.skybz.client.exec;

import java.util.List;

/** The executor's messages to and from the backend ({@code /api/v1/executor/...}). */
public final class Exec {
    private Exec() {}

    /** One thing to do in the Bazaar. Amounts are those of the order as the game shows it. */
    public record Command(
            long seq,
            String kind,
            String flipId,
            String orderId,
            String productId,
            String name,
            String side,
            Double price,
            Double newPrice,
            Long amount,
            Long gameFilled,
            Double maxCoins,
            long issuedAt,
            /* Sell place/reprice: how many more than asked the offer may list (the flip's own items, held beside it). */
            Long extra) {
        public boolean buy() {
            return "buy".equals(side);
        }
    }

    public record Next(Command command) {}

    public record SyncOrder(String side, String name, double price, long amount, long filled) {}

    /** Items in the inventory: SkyBlock id when the item has one, else its name. */
    public record ItemCount(String name, long count) {}

    /** Manage Orders as read, the purse, and the inventory (null when unknown) so held items can be checked. */
    public record Sync(List<SyncOrder> orders, Double purse, List<ItemCount> inventory) {}

    /**
     * What happened. Outcome: done; rejected (nothing changed in game); cancelled (reprice: the old order is gone, the
     * new one was not placed); unknown (the executor cannot tell, so the backend stops until someone checks).
     */
    public record Result(
            long seq,
            String outcome,
            String reason,
            Long filled,
            Long claimed,
            Long sold,
            Double coins,
            Long placed,
            Sync sync) {}

    public record Heartbeat(
            String mode,
            Double purse,
            String player,
            boolean skyblock,
            Boolean cookie,
            String version,
            long fillHints,
            boolean busy,
            String message,
            Integer freeSlots,
            Long stash,
            String session) {}

    /**
     * A Bazaar message no command caused (a fill notice, or something the player did by hand), numbered per game
     * session so the backend applies each one once. Kind: filled, cancelled, claimed, setup, flipped.
     */
    public record Observation(String session, long seq, String kind, String side, String name, Long amount, Double coins, Double price) {}

    /** The backend's answer to a heartbeat. */
    public record Status(Boolean live, String mode, Boolean killed, String fault, Integer queued) {}
}
