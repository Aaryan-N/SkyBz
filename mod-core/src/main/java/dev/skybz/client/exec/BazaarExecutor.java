package dev.skybz.client.exec;

import dev.skybz.client.exec.GamePort.Menu;
import dev.skybz.client.exec.GamePort.Slot;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Carries out the backend's commands in Hypixel's Bazaar menus, on the game thread, one click at a time.
 *
 * <p>Fail closed: every step has a deadline; after each click it waits for the menu to change before looking again;
 * any screen it does not expect ends the command. Before the final click it checks the confirm screen's price, amount
 * and total against the command and against the player's own limits (which the backend cannot change). When it cannot
 * tell whether something happened in game it answers "unknown", which stops the backend until someone checks.
 *
 * <p>Modes: OFF (the default at every start), ASSIST (it does everything except the final click that places an order
 * or sells instantly: the player clicks that), AUTO.
 */
public final class BazaarExecutor {
    public enum Mode {
        OFF,
        ASSIST,
        AUTO
    }

    /**
     * The player's limits and pacing. Delays are SkyFlip AutoBuy's: base +/- a uniform variance, drawn again for every
     * action. A click waits {@code clickDelayMs} from when its menu appeared; commands are {@code commandDelayMs} apart.
     */
    public record Guards(double maxOrderCoins, double purseReserve, int maxCommandsPerHour, int clickDelayMs, int clickDelayVarianceMs,
            int commandDelayMs, int commandDelayVarianceMs, long stepMs, long assistMs, int stopAfterFailures) {
        public Guards(double maxOrderCoins, double purseReserve, int maxCommandsPerHour) {
            this(maxOrderCoins, purseReserve, maxCommandsPerHour, 290, 110, 0, 0, STEP_MS, ASSIST_MS, 0);
        }
    }

    static final long STEP_MS = 6_000;
    static final long CHAT_MS = 8_000;
    static final long ASSIST_MS = 90_000;
    /** After the player leaves the confirm screen in ASSIST, how long to wait for Hypixel's message. */
    static final long ASSIST_LEFT_MS = 3_000;

    private final GamePort port;
    private final Supplier<Guards> guards;
    private final Consumer<String> say;
    private final Journal journal;
    private final Random random;

    private volatile Mode mode = Mode.OFF;
    private final AtomicReference<Exec.Command> offered = new AtomicReference<>();
    public final ConcurrentLinkedQueue<Exec.Result> results = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> chatIn = new ConcurrentLinkedQueue<>();
    public final AtomicLong fillHints = new AtomicLong();
    /**
     * Bazaar messages no command caused, for the backend: every fill notice, and whatever the player does by hand
     * (cancel, claim, place, flip), so it always knows where each order is. Sent in order until the backend has them.
     */
    public final ConcurrentLinkedQueue<Exec.Observation> observations = new ConcurrentLinkedQueue<>();
    private final String session = Long.toHexString(System.nanoTime() ^ Double.doubleToLongBits(Math.random()));

    /** This game launch's id: new every time the game starts (the backend restarts its equity count from it). */
    public String session() {
        return session;
    }
    private volatile long observed;
    /** Until when a message still belongs to the command that just ended (Hypixel can be a moment late). */
    private long jobEchoUntil;
    static final long JOB_ECHO_MS = 3_000;
    /** Counts each time Assist hands a confirm screen to the player (the game pings on a change). */
    public final AtomicLong assistPings = new AtomicLong();
    private final Deque<Long> started = new ArrayDeque<>();
    private Job job;
    /** The last answers, so a command sent again (its answer was lost) is answered again, not done twice. */
    private final List<Exec.Result> answered = new ArrayList<>();
    /** The command each of {@link #answered} answered. */
    private final List<Exec.Command> answeredFor = new ArrayList<>();
    /** The command being answered by {@link #finish}. */
    private Exec.Command answering;

    // What the heartbeat reports, refreshed every tick.
    public volatile Double purse;
    public volatile boolean skyblock;
    public volatile Boolean cookie;
    public volatile String player;
    public volatile boolean idle;
    public volatile String message;
    /** Empty main inventory slots (-1: unknown). */
    public volatile int freeSlots = -1;
    /** Items in the stash: a count from Hypixel's messages, -1 when some went there but the count is unknown, 0 none. */
    public volatile long stash;
    /** Pick the stash up by itself between commands (set from the player's settings). */
    public volatile boolean pickupStash = true;
    /** Free slots the stash pickup needs before it tries. */
    public volatile int stashMinFreeSlots = 4;
    private long stashTriedAt = Long.MIN_VALUE / 2;
    static final long STASH_RETRY_MS = 45_000;

    public BazaarExecutor(GamePort port, Supplier<Guards> guards, Consumer<String> say, Journal journal, Random random) {
        this.port = port;
        this.guards = guards;
        this.say = say;
        this.journal = journal;
        this.random = random;
    }

    public Journal journal() {
        return journal;
    }

    /** SkyCoord is handing the game over: finish the command in hand, take no new one. */
    public volatile boolean holdNew;

    public Mode mode() {
        return mode;
    }

    /** Switching off ends the command being carried out at the next tick. */
    public void setMode(Mode m) {
        mode = m;
        journal.write("mode", m.name(), null);
    }

    /** Tells the backend (and so the Discord feed) about a staff check ("staff") or a rest break ("rest"). */
    public void report(String kind, String text) {
        observations.add(new Exec.Observation(session, ++observed, kind, null, text, null, null, null));
    }

    /** Working in the Bazaar menus, or just finished (Hypixel's last screen can come a moment late). */
    public boolean acting(long now) {
        return job != null || now < jobEchoUntil;
    }

    public boolean busy() {
        return job != null;
    }

    /** Ready for a new command: switched on, nothing in hand, no answer waiting to be sent, and no menu open. */
    public boolean wantsWork() {
        return mode != Mode.OFF && !holdNew && job == null && offered.get() == null && results.isEmpty() && idle && skyblock;
    }

    /** From the network thread. */
    public void offer(Exec.Command c) {
        offered.set(c);
    }

    /** From the chat listener (any thread). */
    public void onChat(String line) {
        String l = BazaarText.clean(line);
        if (BazaarText.fillHint(l)) {
            fillHints.incrementAndGet();
        }
        chatIn.add(l);
    }

    /** Called every client tick on the game thread. */
    public void tick(long now) {
        clock = now;
        if (!port.ready()) {
            idle = false;
            skyblock = false;
            return;
        }
        Menu m = port.menu();
        idle = m == null;
        skyblock = port.onSkyBlock();
        purse = port.purse();
        cookie = port.boosterCookie();
        player = port.playerName();
        freeSlots = port.freeSlots();
        List<String> chat = new ArrayList<>();
        for (String l; (l = chatIn.poll()) != null; ) {
            chat.add(l);
        }
        journal.record(m, chat);
        for (String l : chat) {
            Long st = BazaarText.stash(l);
            if (st != null && (st >= 0 || stash == 0)) {
                stash = st;
            }
            if (BazaarText.stashBlocked(l)) {
                // Inventory full: wait for the next try rather than asking again at once.
                stashTriedAt = now;
            }
            BazaarText.Seen seen = BazaarText.seen(l);
            if (seen == null) {
                continue;
            }
            // Fill notices are never a command's doing; the rest are, while one runs (or has just ended).
            boolean ours = !"filled".equals(seen.kind()) && (job != null || now < jobEchoUntil);
            journal.write("seen", (ours ? "command: " : "by hand: ") + l, null);
            if (!ours) {
                observations.add(new Exec.Observation(session, ++observed, seen.kind(), seen.side(), seen.name(), seen.amount(), seen.coins(),
                        seen.price()));
            }
        }
        if (job != null) {
            job.chat.addAll(chat);
            if (mode == Mode.OFF) {
                job.fail("switched off by the player", now);
            } else {
                job.tick(m, now);
            }
            return;
        }
        // Never start while you have a menu open: the command waits until you close it (not a failure).
        if (now < nextCommandAt || mode == Mode.OFF || m != null) {
            return;
        }
        // Items that didn't fit (a cancelled part-filled order claims what it bought) wait in the stash: pick them up
        // between commands, when there is room, so they can be listed. Like a player clicking the chat reminder.
        if (stashPickupDue(now)) {
            stashTriedAt = now;
            port.sendCommand("pickupstash");
            Guards pacing = guards.get();
            nextCommandAt = now + vary(pacing.commandDelayMs(), pacing.commandDelayVarianceMs());
            journal.write("command", "pickupstash (" + (stash < 0 ? "some" : stash) + " stashed, " + freeSlots + " free slots)", null);
            return;
        }
        Exec.Command c = offered.getAndSet(null);
        if (c == null) {
            return;
        }
        // A command sent again because its answer was lost gets the same answer, not done twice. Only the very same
        // command: after a backend restart its numbers start again, and an old answer must never stand for a new one.
        for (int i = 0; i < answered.size(); i++) {
            if (answered.get(i).seq() == c.seq() && answeredFor.get(i).equals(c)) {
                results.add(answered.get(i));
                return;
            }
        }
        answering = c;
        String refused = refuse(c, now);
        if (refused != null) {
            finish(new Exec.Result(c.seq(), "rejected", refused, null, null, null, null, null, null));
            say.accept("Refused " + c.kind() + " " + nameOf(c) + ": " + refused);
            return;
        }
        started.addLast(now);
        job = new Job(c, now);
        journal.write("command", c.kind() + " " + nameOf(c), c);
    }

    /** Whether to send /pickupstash now: something is stashed, there is room, and it has not just tried. */
    boolean stashPickupDue(long now) {
        return pickupStash && stash != 0 && freeSlots >= stashMinFreeSlots && now - stashTriedAt >= STASH_RETRY_MS;
    }

    private static String nameOf(Exec.Command c) {
        return c.name() == null ? "" : c.name();
    }

    /** Checks before touching the game. */
    private String refuse(Exec.Command c, long now) {
        Guards g = guards.get();
        while (!started.isEmpty() && now - started.peekFirst() > 3_600_000) {
            started.removeFirst();
        }
        if (started.size() >= g.maxCommandsPerHour()) {
            return "more than " + g.maxCommandsPerHour() + " commands in the last hour (your limit)";
        }
        if (!skyblock) {
            return "not in SkyBlock";
        }
        if (Boolean.FALSE.equals(cookie)) {
            return "no Cookie Buff (the Bazaar needs it away from the Hub)";
        }
        if (!"sync".equals(c.kind()) && (c.name() == null || c.name().isBlank())) {
            return "no product name";
        }
        if ("claim".equals(c.kind()) && c.buy() && freeSlots == 0) {
            return "your inventory is full (0 free slots): list or move items first";
        }
        boolean places = "place".equals(c.kind()) || "reprice".equals(c.kind());
        if (places && c.buy()) {
            double price = "reprice".equals(c.kind()) ? orZero(c.newPrice()) : orZero(c.price());
            long amount = c.amount() == null ? 0 : c.amount() - ("reprice".equals(c.kind()) ? orZero(c.gameFilled()) : 0);
            double total = price * amount;
            if (total > g.maxOrderCoins()) {
                return String.format("order of %,.0f coins is above your limit of %,.0f", total, g.maxOrderCoins());
            }
            if (purse == null) {
                return "cannot read your purse from the sidebar";
            }
            if (purse - total < g.purseReserve()) {
                return String.format("would leave %,.0f coins, below your reserve of %,.0f", purse - total, g.purseReserve());
            }
        }
        return null;
    }

    private static double orZero(Double d) {
        return d == null ? 0 : d;
    }

    private static long orZero(Long d) {
        return d == null ? 0 : d;
    }

    private void finish(Exec.Result r) {
        Guards pacing = guards.get();
        nextCommandAt = clock + vary(pacing.commandDelayMs(), pacing.commandDelayVarianceMs());
        if ("done".equals(r.outcome()) || "cancelled".equals(r.outcome())) {
            failuresInRow = 0;
        } else {
            failuresInRow++;
            int limit = guards.get().stopAfterFailures();
            if (limit > 0 && failuresInRow >= limit && mode != Mode.OFF) {
                mode = Mode.OFF;
                say.accept("Executor OFF: " + failuresInRow + " commands in a row failed or were refused. Check the Executor page.");
                journal.write("mode", "OFF (failures)", null);
            }
        }
        results.add(r);
        if (answering != null && answering.seq() == r.seq()) {
            answered.add(r);
            answeredFor.add(answering);
            while (answered.size() > 20) {
                answered.remove(0);
                answeredFor.remove(0);
            }
        }
        journal.write("result", r.outcome() + (r.reason() == null ? "" : ": " + r.reason()), r);
    }

    /** The wait before the next action: the click delay +/- its variance, never below zero (AutoBuy's formula). */
    long gap() {
        Guards g = guards.get();
        return vary(g.clickDelayMs(), g.clickDelayVarianceMs());
    }

    long vary(long d, long v) {
        return v <= 0 ? Math.max(0, d) : Math.max(0, d - v) + (long) (random.nextDouble() * (Math.min(v, d) + v + 1));
    }

    /** No new command before this: the pause between commands, drawn when the last one ended. */
    private long nextCommandAt;

    /** The time of the current tick. */
    private long clock;

    /** Commands that failed or were refused in a row (a success resets it). */
    private int failuresInRow;

    public int failuresInRow() {
        return failuresInRow;
    }

    // ---- one command -----------------------------------------------------------------------------------------------

    /** Ends a command: {@code uncertain} makes it "unknown". */
    static final class Fail extends Exception {
        private static final long serialVersionUID = 1L;
        final boolean uncertain;

        Fail(String why, boolean uncertain) {
            super(why, null, false, false);
            this.uncertain = uncertain;
        }
    }

    /** A step: true when done (go to the next one), false to look again next tick. */
    interface Step {
        boolean run(Job j, Menu m, long now) throws Fail;
    }

    final class Job {
        final Exec.Command c;
        final String name;
        final List<Step> steps = new ArrayList<>();
        final List<String> chat = new ArrayList<>();
        int at;
        long stepStart;
        long timeout = guards.get().stepMs();
        /** Set by a step for the step after it (waiting for a chat message takes longer than a menu). */
        long nextTimeout;
        String waiting = "";
        long notBefore;
        /** The menu last seen, since when, and how long to look at it before acting. */
        String seenSig = "";
        long seenAt;
        long readMs;
        /** Signature of the menu when we last acted; we wait until it changes. */
        String actedOn;
        long actedAt;
        int clicks;
        /** Clicks in the current step only (a re-bid has already clicked several times before it opens the product). */
        int stepClicks;
        /** An irreversible click has been made: failures from here on are "unknown". */
        boolean uncertain;
        boolean cancelledOld;
        boolean confirmedFlip;
        boolean signWritten;
        boolean gone;
        boolean assistLeft;
        long assistLeftAt;
        Integer slot;
        long filled = -1;
        long claimed;
        long lastClaimAt;
        Long sold;
        Double coins;
        Long placed;
        Exec.Sync sync;

        Job(Exec.Command c, long now) {
            this.c = c;
            this.name = nameOf(c);
            this.stepStart = now;
            this.notBefore = now + gap();
            plan();
        }

        private void plan() {
            switch (c.kind()) {
                case "place" -> place(c.buy(), orZero(c.price()), orZero(c.amount()));
                case "reprice" -> {
                    cancel();
                    steps.add((j, m, now) -> {
                        j.cancelledOld = true;
                        j.uncertain = false;
                        return close(m, now);
                    });
                    steps.add((j, m, now) -> {
                        long left = orZero(c.amount()) - Math.max(0, j.filled);
                        if (left <= 0) {
                            j.placed = 0L;
                            j.steps.subList(j.at + 1, j.steps.size()).clear();
                        }
                        return true;
                    });
                    place(c.buy(), orZero(c.newPrice()), -1);
                }
                case "cancel" -> cancel();
                case "flip" -> flip();
                case "claim" -> claim();
                case "instaSell" -> instaSell();
                case "sync" -> syncOrders();
                default -> steps.add((j, m, now) -> {
                    throw new Fail("unknown command " + c.kind(), false);
                });
            }
            steps.add((j, m, now) -> close(m, now));
        }

        // -- building blocks --

        private void command(String cmd) {
            steps.add((j, m, now) -> {
                if (m != null) {
                    // Our own menu from an earlier step (a re-bid cancels in Manage Orders, then opens the product):
                    // close it and send the command once it is gone. Yours: wait for you to close it.
                    if (j.at > 0) {
                        j.waiting = "its menu to close";
                        port.closeMenu();
                    } else {
                        j.waiting = "you to close your menu";
                    }
                    return false;
                }
                port.sendCommand(cmd);
                j.acted(m, now);
                return true;
            });
        }

        private boolean click(Menu m, Slot s, long now) {
            if (clicks > 40) {
                return false;
            }
            if (port.clickSlot(m, s.index())) {
                clicks++;
                stepClicks++;
                acted(m, now);
                return true;
            }
            return false;
        }

        void acted(Menu m, long now) {
            actedOn = sig(m);
            actedAt = now;
            notBefore = now + gap();
        }

        private void button(String label) {
            steps.add((j, m, now) -> {
                j.waiting = "the " + label + " button";
                Slot s = m == null ? null : m.button(label);
                return s != null && j.click(m, s, now);
            });
        }

        private void title(String part) {
            steps.add((j, m, now) -> {
                j.waiting = "the '" + part + "' menu";
                return m != null && m.ready() && m.titleHas(part);
            });
        }

        private void sign(Supplier<String> text) {
            steps.add((j, m, now) -> {
                j.waiting = "the sign";
                if (m == null || !m.sign()) {
                    return false;
                }
                if (!port.writeSign(text.get())) {
                    throw new Fail("could not write on the sign", false);
                }
                j.acted(m, now);
                return true;
            });
        }

        private void openProduct() {
            command("bz " + name);
            steps.add((j, m, now) -> {
                j.waiting = "the " + name + " page";
                // Search results, a click and the page itself, each read like a player: more than one menu's time.
                j.timeout = Math.max(j.timeout, 3 * guards.get().stepMs());
                if (m == null || !m.ready() || m.sign()) {
                    return false;
                }
                if (m.button(BazaarText.CREATE_BUY_ORDER) != null && (m.titleHas(name) || BazaarText.hasWords(m.title(), name) || named(m, name) != null)) {
                    return true;
                }
                Slot s = named(m, name);
                if (s != null && j.stepClicks < 3) {
                    j.click(m, s, now);
                }
                return false;
            });
        }

        private Slot named(Menu m, String n) {
            // The item's own id first (search results carry it; shards do not), then the name.
            for (Slot s : m.slots()) {
                if (!s.inventory() && s.itemId() != null && s.itemId().equalsIgnoreCase(c.productId())) {
                    return s;
                }
            }
            for (Slot s : m.slots()) {
                if (!s.inventory() && BazaarText.sameName(s.name(), n)) {
                    return s;
                }
            }
            return null;
        }

        private void place(boolean buy, double price, long fixedAmount) {
            // A reprice works out what is left only after cancelling, so the amount is read when the step runs.
            Supplier<Long> asked = () -> fixedAmount >= 0 ? fixedAmount : orZero(c.amount()) - Math.max(0, filled);
            // A sell offer lists every one of the item in the inventory: when fewer are there than asked (the rest
            // went to the stash), it lists those and reports the smaller amount; the backend holds the rest back.
            long[] listing = {-1};
            Supplier<Long> amount = () -> listing[0] >= 0 ? listing[0] : asked.get();
            openProduct();
            if (buy) {
                button(BazaarText.CREATE_BUY_ORDER);
                title(BazaarText.TITLE_AMOUNT);
                button(BazaarText.CUSTOM_AMOUNT);
                sign(() -> Long.toString(amount.get()));
                title(BazaarText.TITLE_BUY_PRICE);
            } else {
                steps.add((j, m, now) -> {
                    int have = port.inventoryCount(c.productId(), name);
                    long want = asked.get();
                    if (have <= 0) {
                        throw new Fail("none in your inventory" + (stash > 0 ? " (the stash holds " + stash + " items)" : ""), false);
                    }
                    // More than asked is fine up to the flip's own held items (the backend adds them to the offer).
                    if (have > want + Math.max(0, orZero(c.extra()))) {
                        throw new Fail("a sell offer lists all " + have + " in your inventory, but the order is for " + want
                                + " (move the extra out of the inventory)", false);
                    }
                    listing[0] = have;
                    return true;
                });
                button(BazaarText.CREATE_SELL_OFFER);
                title(BazaarText.TITLE_SELL_PRICE);
            }
            button(BazaarText.CUSTOM_PRICE);
            sign(() -> BazaarText.priceText(price));
            title(buy ? BazaarText.TITLE_CONFIRM_BUY : BazaarText.TITLE_CONFIRM_SELL);
            steps.add((j, m, now) -> j.confirm(m, now, buy, price, amount.get()));
            steps.add((j, m, now) -> j.awaitSetup(m, now, amount.get()));
        }

        /** Checks the confirm screen against the command and the player's limits, then clicks (AUTO) or hands over (ASSIST). */
        boolean confirm(Menu m, long now, boolean buy, double price, long amount) throws Fail {
            Slot s = null;
            for (Slot x : need(m).slots()) {
                if (!x.inventory() && BazaarText.pricePerUnit(x.lore()) != null) {
                    s = x;
                    break;
                }
            }
            if (s == null) {
                throw new Fail("confirm screen not recognised (no 'Price per unit')", false);
            }
            double shown = BazaarText.pricePerUnit(s.lore());
            if (Math.abs(shown - price) > 0.05) {
                throw new Fail(String.format("confirm shows %.1f per item, expected %.1f", shown, price), false);
            }
            Long n = BazaarText.amount(s.lore());
            if (n != null && n != amount) {
                throw new Fail("confirm shows " + n + " items, expected " + amount, false);
            }
            Double total = BazaarText.total(s.lore());
            double t = total != null ? total : price * amount;
            if (buy) {
                Guards g = guards.get();
                if (t > g.maxOrderCoins()) {
                    throw new Fail(String.format("total %,.0f is above your limit of %,.0f", t, g.maxOrderCoins()), false);
                }
                if (c.maxCoins() != null && t > c.maxCoins() * 1.001 + 1) {
                    throw new Fail(String.format("total %,.0f is above the %,.0f the backend allowed", t, c.maxCoins()), false);
                }
                Double p = port.purse();
                if (p == null || p - t < g.purseReserve()) {
                    throw new Fail("would go below your purse reserve", false);
                }
            }
            boolean named = m.titleHas(name) || BazaarText.hasWords(m.title(), name) || BazaarText.sameName(s.name(), name);
            for (String l : s.lore()) {
                named |= l.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT));
            }
            if (!named) {
                throw new Fail("confirm screen is not for " + name, false);
            }
            placed = amount;
            chat.clear();
            if (mode == Mode.AUTO) {
                if (!click(m, s, now)) {
                    return false;
                }
                uncertain = true;
            } else {
                say.accept("Check and click to confirm: " + (buy ? "buy order " : "sell offer ") + amount + "x " + name + " at " + BazaarText.priceText(price));
                assistPings.incrementAndGet();
            }
            nextTimeout = mode == Mode.AUTO ? CHAT_MS : guards.get().assistMs();
            return true;
        }

        boolean awaitSetup(Menu m, long now, long amount) throws Fail {
            waiting = "Hypixel's 'Setup!' message";
            for (String l : chat) {
                if (BazaarText.refusal(l)) {
                    throw new Fail("Hypixel said: " + l, false);
                }
                if (BazaarText.setup(l)) {
                    uncertain = false;
                    return true;
                }
            }
            chat.clear();
            if (mode == Mode.ASSIST) {
                boolean onConfirm = m != null && (m.titleHas(BazaarText.TITLE_CONFIRM_BUY) || m.titleHas(BazaarText.TITLE_CONFIRM_SELL));
                if (!onConfirm && !assistLeft) {
                    assistLeft = true;
                    assistLeftAt = now;
                }
                if (assistLeft && now - assistLeftAt > ASSIST_LEFT_MS) {
                    throw new Fail("you left the confirm screen and Hypixel sent no 'Setup!' message", true);
                }
            }
            return false;
        }

        private void manageOrders() {
            command("bz");
            button(BazaarText.MANAGE_ORDERS);
            title(BazaarText.TITLE_ORDERS);
        }

        private Slot findOrder(Menu m) {
            String side = c.buy() ? "BUY" : "SELL";
            for (Slot s : m.slots()) {
                if (s.inventory()) {
                    continue;
                }
                String[] on = BazaarText.orderName(s.name());
                Double p = BazaarText.pricePerUnit(s.lore());
                Long a = BazaarText.amount(s.lore());
                if (on != null && on[0].equals(side) && BazaarText.sameName(on[1], name) && p != null && Math.abs(p - orZero(c.price())) < 0.05 && (a == null || a.equals(c.amount()))) {
                    return s;
                }
            }
            return null;
        }

        private void readOrder() {
            steps.add((j, m, now) -> {
                Slot s = j.findOrder(need(m));
                if (s == null) {
                    throw new Fail((c.buy() ? "buy order" : "sell offer") + " for " + name + " at " + BazaarText.priceText(orZero(c.price())) + " is not in Manage Orders", false);
                }
                long[] f = BazaarText.filled(s.lore());
                j.filled = f == null ? orZero(c.gameFilled()) : f[0];
                j.slot = s.index();
                return true;
            });
        }

        /** Counts "Claimed ..." messages for this product. */
        private void countClaims(long now) {
            for (String l : chat) {
                long n = c.buy() ? BazaarText.claimedItems(l, name) : BazaarText.claimedSold(l, name);
                if (n > 0) {
                    claimed += n;
                    lastClaimAt = now;
                }
            }
        }

        private void claim() {
            manageOrders();
            readOrder();
            steps.add((j, m, now) -> {
                Slot s = j.findOrder(need(m));
                if (s == null) {
                    throw new Fail("the order moved", false);
                }
                j.chat.clear();
                return j.click(m, s, now);
            });
            steps.add((j, m, now) -> {
                j.waiting = "Hypixel's 'Claimed' message";
                for (String l : j.chat) {
                    if (BazaarText.refusal(l)) {
                        throw new Fail("Hypixel said: " + l, false);
                    }
                }
                j.countClaims(now);
                j.chat.clear();
                if (j.claimed > 0) {
                    return now - j.lastClaimAt > 700;
                }
                // Nothing to claim: the click opened the order's options instead.
                return m != null && m.titleHas(BazaarText.TITLE_ORDER_OPTIONS);
            });
        }

        private void cancel() {
            manageOrders();
            readOrder();
            // Clicking an order with something to claim claims it; clicking again opens its options.
            steps.add((j, m, now) -> {
                j.waiting = "the order's options";
                for (String l : j.chat) {
                    if (BazaarText.refusal(l)) {
                        throw new Fail("Hypixel said: " + l, false);
                    }
                }
                j.countClaims(now);
                j.chat.clear();
                if (m == null) {
                    throw new Fail("the menu closed", false);
                }
                if (m.titleHas(BazaarText.TITLE_ORDER_OPTIONS)) {
                    return true;
                }
                if (!m.titleHas(BazaarText.TITLE_ORDERS) || now - j.actedAt < 1_200) {
                    return false;
                }
                Slot s = j.findOrder(m);
                if (s == null) {
                    if (j.claimed > 0) {
                        // Filled completely and claimed: nothing left to cancel.
                        j.gone = true;
                        return true;
                    }
                    throw new Fail("the order is gone from Manage Orders", false);
                }
                if (j.stepClicks > 6) {
                    throw new Fail("the order's options never opened", false);
                }
                j.click(m, s, now);
                return false;
            });
            steps.add((j, m, now) -> {
                if (j.gone) {
                    return true;
                }
                j.waiting = "the " + BazaarText.CANCEL_ORDER + " button";
                Slot s = m == null ? null : m.button(BazaarText.CANCEL_ORDER);
                if (s != null) {
                    j.chat.clear();
                    if (j.click(m, s, now)) {
                        j.uncertain = true;
                        j.nextTimeout = CHAT_MS;
                        return true;
                    }
                }
                return false;
            });
            steps.add((j, m, now) -> {
                if (j.gone) {
                    return true;
                }
                j.waiting = "Hypixel's 'Cancelled!' message";
                for (String l : j.chat) {
                    if (BazaarText.refusal(l)) {
                        throw new Fail("Hypixel said: " + l, false);
                    }
                    if (BazaarText.cancelled(l)) {
                        j.uncertain = false;
                        return true;
                    }
                }
                j.chat.clear();
                return false;
            });
        }

        /**
         * Flip Order: a completely filled buy order becomes a sell offer at {@code newPrice} without claiming. Manage
         * Orders → right-click the order (a left click would claim it) → Order options → Flip Order → price on the
         * sign. Assist stops at Order options and asks the player to click Flip Order and enter the price.
         */
        private void flip() {
            manageOrders();
            readOrder();
            steps.add((j, m, now) -> {
                j.waiting = "the order's options";
                if (m == null) {
                    throw new Fail("the menu closed", false);
                }
                if (m.titleHas(BazaarText.TITLE_ORDER_OPTIONS)) {
                    return true;
                }
                if (!m.titleHas(BazaarText.TITLE_ORDERS) || (j.clicks > 0 && now - j.actedAt < 1_200)) {
                    return false;
                }
                Slot s = j.findOrder(m);
                if (s == null) {
                    throw new Fail("the buy order for " + name + " is gone from Manage Orders", false);
                }
                long[] f = BazaarText.filled(s.lore());
                if (f != null && f[0] < f[1]) {
                    throw new Fail("the buy order is not completely filled (" + f[0] + "/" + f[1] + "), so it can't be flipped", false);
                }
                if (j.stepClicks > 4) {
                    throw new Fail("the order's options never opened", false);
                }
                if (port.rightClickSlot(m, s.index())) {
                    j.clicks++;
                    j.stepClicks++;
                    j.acted(m, now);
                }
                return false;
            });
            double price = orZero(c.newPrice());
            steps.add((j, m, now) -> {
                j.waiting = "the " + BazaarText.FLIP_ORDER + " button";
                if (m == null || !m.titleHas(BazaarText.TITLE_ORDER_OPTIONS)) {
                    return false;
                }
                Slot s = null;
                for (Slot x : m.slots()) {
                    if (!x.inventory() && x.name().contains(BazaarText.FLIP_ORDER)) {
                        s = x;
                    }
                }
                if (s == null) {
                    if (now - j.stepStart > 2_000) {
                        throw new Fail("no Flip Order button: Hypixel won't flip this order", false);
                    }
                    return false;
                }
                for (String l : s.lore()) {
                    if (l.toLowerCase(Locale.ROOT).contains("can't be flipped")) {
                        throw new Fail("Hypixel: " + l.trim(), false);
                    }
                }
                j.chat.clear();
                if (mode == Mode.AUTO) {
                    return j.click(m, s, now);
                }
                say.accept("Click Flip Order and enter " + BazaarText.priceText(price) + " to list " + name);
                assistPings.incrementAndGet();
                j.nextTimeout = guards.get().assistMs();
                return true;
            });
            // Until Hypixel says "Order Flipped!": AUTO writes the price on the sign; a confirm screen, if one comes,
            // is checked like any other.
            steps.add((j, m, now) -> {
                j.waiting = j.signWritten || mode != Mode.AUTO ? "Hypixel's 'Order Flipped!' message" : "the price sign";
                for (String l : j.chat) {
                    if (BazaarText.refusal(l)) {
                        throw new Fail("Hypixel said: " + l, j.uncertain);
                    }
                    if (BazaarText.flipped(l)) {
                        j.uncertain = false;
                        j.placed = orZero(c.amount());
                        return true;
                    }
                }
                j.chat.clear();
                if (m != null && m.titleHas(BazaarText.TITLE_CONFIRM_SELL) && !j.confirmedFlip) {
                    j.confirmedFlip = j.confirm(m, now, false, price, orZero(c.amount()));
                    j.timeout = Math.max(j.timeout, (now - j.stepStart) + j.nextTimeout);
                    j.nextTimeout = 0;
                    return false;
                }
                if (mode == Mode.AUTO && !j.signWritten && m != null && m.sign()) {
                    if (!port.writeSign(BazaarText.priceText(price))) {
                        throw new Fail("could not write on the sign", false);
                    }
                    j.signWritten = true;
                    j.uncertain = true;
                    j.acted(m, now);
                    j.timeout = Math.max(j.timeout, (now - j.stepStart) + CHAT_MS);
                }
                return false;
            });
        }

        private void instaSell() {
            openProduct();
            steps.add((j, m, now) -> {
                int have = port.inventoryCount(c.productId(), name);
                if (have != orZero(c.amount())) {
                    throw new Fail("Sell Instantly sells all " + have + " in your inventory, but the command is for " + c.amount(), false);
                }
                Slot s = need(m).button(BazaarText.SELL_INSTANTLY);
                if (s == null) {
                    throw new Fail("no Sell Instantly button", false);
                }
                j.chat.clear();
                if (mode == Mode.AUTO) {
                    if (!j.click(m, s, now)) {
                        return false;
                    }
                    j.uncertain = true;
                    j.nextTimeout = CHAT_MS;
                } else {
                    say.accept("Click Sell Instantly to sell " + c.amount() + "x " + name);
                    j.nextTimeout = guards.get().assistMs();
                }
                return true;
            });
            steps.add((j, m, now) -> {
                j.waiting = "Hypixel's 'Sold' message";
                for (String l : j.chat) {
                    if (BazaarText.refusal(l)) {
                        throw new Fail("Hypixel said: " + l, false);
                    }
                    double[] s = BazaarText.sold(l, name);
                    if (s != null) {
                        j.sold = (long) s[0];
                        j.coins = s[1];
                        j.uncertain = false;
                        return true;
                    }
                }
                j.chat.clear();
                if (mode == Mode.ASSIST && m == null) {
                    if (!j.assistLeft) {
                        j.assistLeft = true;
                        j.assistLeftAt = now;
                    } else if (now - j.assistLeftAt > ASSIST_LEFT_MS) {
                        throw new Fail("you closed the Bazaar and Hypixel sent no 'Sold' message", true);
                    }
                }
                return false;
            });
        }

        private void syncOrders() {
            manageOrders();
            steps.add((j, m, now) -> {
                List<Exec.SyncOrder> out = new ArrayList<>();
                for (Slot s : need(m).slots()) {
                    String[] on = s.inventory() ? null : BazaarText.orderName(s.name());
                    if (on == null) {
                        continue;
                    }
                    Double p = BazaarText.pricePerUnit(s.lore());
                    Long a = BazaarText.amount(s.lore());
                    long[] f = BazaarText.filled(s.lore());
                    if (p == null || a == null) {
                        throw new Fail("cannot read the order " + s.name() + " in Manage Orders", false);
                    }
                    out.add(new Exec.SyncOrder(on[0].equals("BUY") ? "buy" : "sell", on[1], p, a, f == null ? 0 : f[0]));
                }
                java.util.Map<String, Long> items = port.inventoryItems();
                List<Exec.ItemCount> inv = items == null ? null
                        : items.entrySet().stream().map(e -> new Exec.ItemCount(e.getKey(), e.getValue())).toList();
                j.sync = new Exec.Sync(out, port.purse(), inv);
                return true;
            });
        }

        private Menu need(Menu m) throws Fail {
            if (m == null) {
                throw new Fail("the menu closed", uncertain);
            }
            return m;
        }

        private boolean close(Menu m, long now) {
            if (m != null) {
                port.closeMenu();
                acted(m, now);
                return false;
            }
            return true;
        }

        // -- running --

        void tick(Menu m, long now) {
            try {
                if (now < notBefore) {
                    return;
                }
                if (now - stepStart > timeout) {
                    throw new Fail("timed out waiting for " + (waiting.isEmpty() ? "the game" : waiting), uncertain);
                }
                if (actedOn != null) {
                    if (actedOn.equals(sig(m)) && now - actedAt < timeout) {
                        return;
                    }
                    actedOn = null;
                }
                if (m != null && !m.ready()) {
                    return;
                }
                // A player reads a menu before acting on it: every new menu (or sign, or none) gets a fresh wait.
                String seen = m == null ? "none" : m.title() + "|" + m.containerId() + "|" + m.sign();
                if (!seen.equals(seenSig)) {
                    seenSig = seen;
                    seenAt = now;
                    readMs = gap();
                }
                if (now - seenAt < readMs) {
                    return;
                }
                // A menu we did not open (the player's inventory, a chest) or one from another feature: stop.
                if (m != null && at > 0 && !m.sign() && !ours(m)) {
                    throw new Fail("an unexpected menu opened: '" + m.title() + "'" + (uncertain ? " (if it is Hypixel's warning about a price"
                            + " far from the usual one, nothing was placed: close it, check Manage Orders and resume)" : ""), uncertain);
                }
                while (at < steps.size()) {
                    if (!steps.get(at).run(this, m, now)) {
                        return;
                    }
                    at++;
                    stepStart = now;
                    stepClicks = 0;
                    waiting = "";
                    timeout = nextTimeout > 0 ? nextTimeout : guards.get().stepMs();
                    nextTimeout = 0;
                    if (actedOn != null) {
                        return;
                    }
                }
                done();
            } catch (Fail f) {
                fail(f.getMessage(), f.uncertain, now);
            }
        }

        private boolean ours(Menu m) {
            return m.titleHas("Bazaar")
                    || m.titleHas(name)
                    || m.titleHas(BazaarText.TITLE_AMOUNT)
                    || m.titleHas(BazaarText.TITLE_BUY_PRICE)
                    || m.titleHas(BazaarText.TITLE_SELL_PRICE)
                    || m.titleHas(BazaarText.TITLE_CONFIRM_BUY)
                    || m.titleHas(BazaarText.TITLE_CONFIRM_SELL)
                    || m.titleHas(BazaarText.TITLE_ORDER_OPTIONS)
                    || m.titleHas("\u279C");
        }

        private Exec.Result result(String outcome, String reason) {
            return new Exec.Result(c.seq(), outcome, reason, filled >= 0 ? filled : null, claimed > 0 ? claimed : null, sold, coins, placed, sync);
        }

        private void done() {
            job = null;
            jobEchoUntil = clock + JOB_ECHO_MS;
            String outcome = "done";
            finish(result(outcome, gone ? "filled completely before it could be cancelled" : null));
        }

        void fail(String why, long now) {
            fail(why, uncertain, now);
        }

        void fail(String why, boolean unsure, long now) {
            job = null;
            jobEchoUntil = now + JOB_ECHO_MS;
            if (port.menu() != null) {
                port.closeMenu();
            }
            String outcome = unsure ? "unknown" : cancelledOld ? "cancelled" : "rejected";
            if (!unsure) {
                placed = null;
            }
            finish(result(outcome, why));
            say.accept((unsure ? "Not sure it worked, reading Manage Orders to settle it: " : "Could not ") + c.kind() + " " + name + ": " + why);
            message = why;
        }
    }

    static String sig(Menu m) {
        return m == null ? "none" : m.title() + "|" + m.containerId() + "|" + m.revision() + "|" + m.sign();
    }

    /** What the executor is doing, for the UI. */
    public String activity() {
        Job j = job;
        if (j != null) {
            return j.c.kind() + " " + j.name + (j.waiting.isEmpty() ? "" : ": waiting for " + j.waiting);
        }
        if (mode == Mode.OFF) {
            return "off";
        }
        if (!skyblock) {
            return "waiting for SkyBlock";
        }
        return idle ? "ready" : "waiting for you to close the menu";
    }
}
