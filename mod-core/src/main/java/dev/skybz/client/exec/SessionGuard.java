package dev.skybz.client.exec;

import dev.skybz.client.config.ClientConfig;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * SkyFlip AutoBuy's protections around the executor, wired as AutoBuy wires them: its {@link StaffCheck} stops the
 * executor the moment a staff macro check shows (camera turned, block or cage placed, hotbar or menu changed, teleport)
 * and its {@link RestCycle} takes breaks like a player (log out, log back in, go to the island, switch back on).
 * Hypixel's reboot and AFK-lobby messages are handled as AutoBuy handles them. Called on the client thread.
 */
public final class SessionGuard {
    /** What the guard needs from the game. */
    public interface Game {
        boolean ready();

        boolean inSkyBlock();

        boolean onIsland();

        /** The player pressed a key or moved the mouse since the last call. */
        boolean userInput();

        StaffCheck.Snapshot snapshot(boolean acting);

        void command(String command);

        /** Logs out now (after this tick), remembering the server to come back to. */
        void disconnect(String why);

        /** Connects to the server logged out of. */
        void reconnect();

        /** Loud, even with sounds off: the player has to react. */
        void alarm();
    }

    private final BazaarExecutor executor;
    private final Supplier<ClientConfig> config;
    private final Consumer<String> say;
    private final Game game;
    private final StaffCheck staff = new StaffCheck();
    private final RestCycle rest;

    /** The mode the player switched the executor on in; null once they (or a stop) switched it off. */
    private BazaarExecutor.Mode session;
    private BazaarExecutor.Mode lastMode = BazaarExecutor.Mode.OFF;
    /** The guard itself switched the executor off (for a break): the session goes on. */
    private boolean offForBreak;
    private int islandTries;
    private long transferExpectedAt = Long.MIN_VALUE / 2;
    /** SkyCoord's staff-check hook (it stops every mod and sounds one alarm); null without SkyCoord. */
    public volatile Consumer<String> onStaffCheck;
    /**
     * SkyCoord runs the session's protections itself, once for both sides (the staff check, Anti-AFK, breaks, the way
     * back to the island): this guard's own staff check, rest cycle and AFK-lobby break stay off so nothing runs twice.
     */
    public volatile boolean guardedBySkyCoord;
    /** The last staff check seen, for the window. */
    private String lastStaffCheck;

    public SessionGuard(BazaarExecutor executor, Supplier<ClientConfig> config, Consumer<String> say, Game game, RestCycle rest) {
        this.executor = executor;
        this.config = config;
        this.say = say;
        this.game = game;
        this.rest = rest;
    }

    public SessionGuard(BazaarExecutor executor, Supplier<ClientConfig> config, Consumer<String> say, Game game) {
        this(executor, config, say, game, new RestCycle());
    }

    public RestCycle rest() {
        return rest;
    }

    public String lastStaffCheck() {
        return lastStaffCheck;
    }

    /** The executor's session (switched on by the player, perhaps resting now), or null. */
    public BazaarExecutor.Mode session() {
        return session;
    }

    public void tick(long now) {
        ClientConfig c = config.get();
        BazaarExecutor.Mode mode = executor.mode();
        if (mode != BazaarExecutor.Mode.OFF) {
            session = mode;
            offForBreak = false;
        } else if (lastMode != BazaarExecutor.Mode.OFF && !offForBreak) {
            // Switched off by the player, the stop key or too many failures: the session is over.
            session = null;
        }
        lastMode = mode;

        if (guardedBySkyCoord) {
            staff.reset();
            if (rest.phase() != RestCycle.Phase.OFF) {
                rest.cancel("SKYCOORD TAKES THE BREAKS");
            }
            return;
        }
        boolean ready = game.ready();
        boolean input = ready && game.userInput();
        Set<StaffCheck.Kind> kinds = StaffCheck.enabled(c);
        if (ready && mode != BazaarExecutor.Mode.OFF && !kinds.isEmpty()) {
            StaffCheck.Kind kind = staff.tick(game.snapshot(executor.acting(now)), input, now, kinds);
            if (kind != null) {
                staffCheckSeen(kind, now);
                return;
            }
        } else {
            staff.reset();
        }
        restCycle(now, c, ready);
    }

    private void staffCheckSeen(StaffCheck.Kind kind, long now) {
        executor.setMode(BazaarExecutor.Mode.OFF);
        session = null;
        lastMode = BazaarExecutor.Mode.OFF;
        staff.reset();
        rest.cancel("STAFF CHECK");
        lastStaffCheck = kind.label + " (" + java.time.LocalTime.now().withNano(0) + ")";
        executor.journal().write("staff", kind.name() + " " + staff.detail(), null);
        executor.report("staff", "Possible staff check: " + kind.label + ". The executor is OFF until you switch it back on."
                + (staff.detail().isEmpty() ? "" : " (" + staff.detail() + ")"));
        say.accept("§c§lPossible staff check (" + kind.label + "): executor OFF. §r§cAnswer it yourself; switch the executor back on when it is over.");
        Consumer<String> hook = onStaffCheck;
        if (hook != null) {
            hook.accept(kind.label);
        } else {
            game.alarm();
        }
    }

    private void restCycle(long now, ClientConfig c, boolean ready) {
        RestCycle.Phase before = rest.phase();
        boolean inSkyBlock = ready && game.inSkyBlock();
        RestCycle.Action action = rest.tick(now, c, session != null, !executor.busy(), executor.busy(), ready, inSkyBlock,
                inSkyBlock && game.onIsland(), executor.mode() != BazaarExecutor.Mode.OFF);
        if (before == RestCycle.Phase.OFF && rest.phase() == RestCycle.Phase.FLIPPING) {
            say.accept("Rest cycle: break in " + duration(rest.deadline() - now) + ".");
        }
        if (before == RestCycle.Phase.FLIPPING && rest.phase() == RestCycle.Phase.STOPPING) {
            say.accept("Rest cycle: break time. Logging out once the current command is done.");
        }
        if (before == RestCycle.Phase.JOINING && rest.phase() == RestCycle.Phase.FLIPPING) {
            executor.report("rest", "Back from the break and switched on. Next break in " + duration(rest.deadline() - now) + ".");
            say.accept("Rest cycle: back and switched on. Next break in " + duration(rest.deadline() - now) + ".");
        }
        switch (action) {
            case NONE -> {}
            case DISCONNECT -> logOutForBreak(now, "Rest cycle: logging out");
            case CONNECT -> game.reconnect();
            case JOIN_SKYBLOCK -> game.command("skyblock");
            case GO_TO_ISLAND -> {
                // /privateisland first; /is (the short form) if the first did not get there. The warp is no teleport check.
                String cmd = ++islandTries % 2 == 1 ? "privateisland" : "is";
                staff.expectTransfer(now);
                transferExpectedAt = now;
                game.command(cmd);
            }
            case ARM -> {
                islandTries = 0;
                if (session != null) {
                    executor.setMode(session);
                    lastMode = session;
                }
            }
            case GIVE_UP -> {
                executor.report("rest", "Rest cycle gave up: " + rest.reason().toLowerCase(java.util.Locale.ROOT) + ".");
                say.accept("Rest cycle stopped: " + rest.reason().toLowerCase(java.util.Locale.ROOT) + ".");
            }
        }
    }

    private void logOutForBreak(long now, String what) {
        offForBreak = true;
        executor.setMode(BazaarExecutor.Mode.OFF);
        staff.reset();
        islandTries = 0;
        say.accept(what + " for " + duration(rest.deadline() - now) + ".");
        executor.report("rest", what + " for " + duration(rest.deadline() - now) + ".");
        game.disconnect("Taking a break");
    }

    /**
     * Hypixel's messages around reboots and the AFK lobby (formatting codes removed). A transfer it announces is not
     * a staff check; being sent to the AFK lobby while the executor runs logs out for a short break.
     */
    public void onChat(String text, long now) {
        if (guardedBySkyCoord) {
            return;
        }
        if (StaffCheck.restartNotice(text)) {
            transferExpectedAt = now;
            return;
        }
        boolean evacuation = StaffCheck.evacuation(text);
        if (evacuation || StaffCheck.sendingToServer(text) && now - transferExpectedAt < 120_000) {
            staff.expectTransfer(now);
            return;
        }
        if (RestCycle.isAfkLobbyMessage(text) && rest.afkLobby(now, session != null) == null) {
            logOutForBreak(now, "Sent to the AFK lobby: logging out");
        }
    }

    /** Where the rest cycle is, for the window. */
    public String restStatus(long now) {
        if (guardedBySkyCoord) {
            return "SkyCoord takes the breaks";
        }
        long left = rest.deadline() - now;
        return switch (rest.phase()) {
            case OFF -> rest.reason().isEmpty() ? (config.get().restCycle ? "Waiting for the executor" : "Off") : "Off: " + rest.reason().toLowerCase(java.util.Locale.ROOT);
            case FLIPPING -> "Running, break in " + duration(left);
            case STOPPING -> "Finishing the current command before the break";
            case RESTING -> "On a break, back in " + duration(left);
            case CONNECTING -> "Logging back in";
            case JOINING -> "Joining SkyBlock to switch back on";
        };
    }

    static String duration(long ms) {
        long m = Math.max(0, ms) / 60_000;
        return m >= 60 ? m / 60 + "h " + m % 60 + "m" : m + "m";
    }
}
