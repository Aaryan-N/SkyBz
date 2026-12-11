package dev.skybz.client.exec;

import static org.junit.jupiter.api.Assertions.*;

import dev.skybz.client.config.ClientConfig;
import dev.skybz.client.exec.RestCycle.Action;
import dev.skybz.client.exec.RestCycle.Phase;



import java.util.Random;
import org.junit.jupiter.api.Test;

class RestCycleTest {
    static final long MIN = 60_000;

    static ClientConfig config() {
        var c = new ClientConfig();
        c.restCycle = true;
        c.restFlipMinutes = 240;
        c.restFlipVarianceMinutes = 30;
        c.restBreakMinutes = 120;
        c.restBreakVarianceMinutes = 20;
        return c;
    }

    @Test void fullCycle() {
        var c = config();
        var r = new RestCycle(new Random(1));
        long t = 0;
        assertEquals(Action.NONE, r.tick(t, c, true, true, false, true, true, true));
        assertEquals(Phase.FLIPPING, r.phase());
        long stretch = r.deadline() - t;
        assertTrue(stretch >= 210 * MIN && stretch <= 271 * MIN, "stretch " + stretch);

        t = r.deadline();
        // Busy at break time: waits until idle.
        assertEquals(Action.NONE, r.tick(t, c, true, false, true, true, true, true));
        assertEquals(Phase.STOPPING, r.phase());
        assertEquals(Action.NONE, r.tick(t + 1000, c, true, false, true, true, true, true));
        assertEquals(Action.DISCONNECT, r.tick(t + 2000, c, true, true, false, true, true, true));
        assertEquals(Phase.RESTING, r.phase());
        long rest = r.deadline() - (t + 2000);
        assertTrue(rest >= 100 * MIN && rest <= 141 * MIN, "rest " + rest);
        assertTrue(r.away());

        // Still in the world for a moment while logging out: not the player joining.
        assertEquals(Action.NONE, r.tick(t + 2050, c, false, true, false, true, true, false));
        assertEquals(Phase.RESTING, r.phase());

        t = r.deadline();
        assertEquals(Action.CONNECT, r.tick(t, c, false, true, false, false, false, false));
        assertEquals(Phase.CONNECTING, r.phase());
        // A failed connection is tried again.
        assertEquals(Action.NONE, r.tick(t + 1000, c, false, true, false, false, false, false));
        assertEquals(Action.CONNECT, r.tick(t + RestCycle.CONNECT_RETRY_MS, c, false, true, false, false, false, false));

        t += RestCycle.CONNECT_RETRY_MS + 1000;
        assertEquals(Action.NONE, r.tick(t, c, false, true, false, true, false, false));
        assertEquals(Phase.JOINING, r.phase());
        // In the lobby: /skyblock after a moment.
        assertEquals(Action.NONE, r.tick(t + 1000, c, false, true, false, true, false, false));
        assertEquals(Action.JOIN_SKYBLOCK, r.tick(t + RestCycle.SKYBLOCK_AFTER_MS, c, false, true, false, true, false, false));
        // In SkyBlock: arms only after settling.
        long sb = t + RestCycle.SKYBLOCK_AFTER_MS + 1000;
        assertEquals(Action.NONE, r.tick(sb, c, false, true, false, true, true, false));
        assertEquals(Action.ARM, r.tick(sb + RestCycle.SETTLE_MAX_MS, c, false, true, false, true, true, false));
        // Arming failed: retried.
        assertEquals(Action.NONE, r.tick(sb + RestCycle.SETTLE_MAX_MS + 1000, c, false, true, false, true, true, false));
        assertEquals(Action.ARM, r.tick(sb + RestCycle.SETTLE_MAX_MS + RestCycle.ARM_RETRY_MS, c, false, true, false, true, true, false));
        // Armed: the next stretch starts.
        assertEquals(Action.NONE, r.tick(sb + RestCycle.SETTLE_MAX_MS + RestCycle.ARM_RETRY_MS + 50, c, true, true, false, true, true, true));
        assertEquals(Phase.FLIPPING, r.phase());
    }

    /** tick with the island argument: (now, session, idle, inWorld, inSkyBlock, onIsland, armed), never buying. */
    static Action at(RestCycle r, ClientConfig c, long t, boolean session, boolean inWorld, boolean inSkyBlock, boolean onIsland, boolean armed) {
        return r.tick(t, c, session, true, false, inWorld, inSkyBlock, onIsland, armed);
    }

    @Test void afkLobbyLogsOutForFiveMinutesThenComesBackToTheIsland() {
        var c = config();
        c.restCycle = false; // also with the rest cycle off
        var r = new RestCycle(new Random(3));
        assertEquals("NOT FLIPPING", r.afkLobby(0, false), "the player's own idling is left alone");
        assertNull(r.afkLobby(1000, true));
        assertEquals(Phase.RESTING, r.phase());
        assertEquals(1000 + RestCycle.AFK_BREAK_MS, r.deadline());
        assertEquals("ALREADY AWAY", r.afkLobby(1100, false), "the second AFK message changes nothing");

        long t = r.deadline();
        assertEquals(Action.CONNECT, at(r, c, t, false, false, false, false, false));
        t += 1000;
        assertEquals(Action.NONE, at(r, c, t, false, true, false, false, false));
        assertEquals(Phase.JOINING, r.phase());
        assertEquals(Action.JOIN_SKYBLOCK, at(r, c, t + RestCycle.SKYBLOCK_AFTER_MS, false, true, false, false, false));
        // In SkyBlock, in the hub: /privateisland a moment later, never arming there.
        long sb = t + RestCycle.SKYBLOCK_AFTER_MS + 1000;
        assertEquals(Action.NONE, at(r, c, sb, false, true, true, false, false));
        assertEquals(Action.GO_TO_ISLAND, at(r, c, sb + RestCycle.ISLAND_AFTER_MS, false, true, true, false, false));
        assertEquals(Action.NONE, at(r, c, sb + RestCycle.ISLAND_AFTER_MS + 1000, false, true, true, false, false), "waits for the warp");
        // On the island: settles, then arms.
        long island = sb + RestCycle.ISLAND_AFTER_MS + 5000;
        assertEquals(Action.NONE, at(r, c, island, false, true, true, true, false));
        assertEquals(Action.ARM, at(r, c, island + RestCycle.SETTLE_MAX_MS, false, true, true, true, false));
        // Armed with the rest cycle off: back to normal, no next break.
        assertEquals(Action.NONE, at(r, c, island + RestCycle.SETTLE_MAX_MS + 50, true, true, true, true, true));
        assertEquals(Phase.OFF, r.phase());
    }

    @Test void islandWarpIsRetriedThenArmsAnyway() {
        var c = config();
        var r = new RestCycle(new Random(4));
        assertNull(r.afkLobby(0, true));
        long t = r.deadline();
        at(r, c, t, false, false, false, false, false);
        at(r, c, t + 1000, false, true, true, false, false);
        assertEquals(Phase.JOINING, r.phase());
        long sb = t + 2000;
        at(r, c, sb, false, true, true, false, false);
        int warps = 0;
        Action last = Action.NONE;
        for (long now = sb; now < sb + 120_000 && last != Action.ARM; now += 1000) {
            last = at(r, c, now, false, true, true, false, false);
            if (last == Action.GO_TO_ISLAND) warps++;
        }
        assertEquals(RestCycle.ISLAND_ATTEMPTS, warps);
        assertEquals(Action.ARM, last, "never stuck: arms where it is after the last try");
    }

    @Test void afkLobbyMessages() {
        assertTrue(RestCycle.isAfkLobbyMessage("You are being transferred to the Prototype Lobby for being AFK!"));
        assertTrue(RestCycle.isAfkLobbyMessage("You are being transferred to the Limbo for being AFK!"));
        assertTrue(RestCycle.isAfkLobbyMessage("You are AFK. Move around to return from AFK."));
        assertFalse(RestCycle.isAfkLobbyMessage("[MVP+] someone: You are AFK. Move around to return from AFK."));
        assertFalse(RestCycle.isAfkLobbyMessage("[SkyFlip AutoBuy] Anti-AFK running"));
        assertFalse(RestCycle.isAfkLobbyMessage(null));
    }

    @Test void neverLogsOutMidPurchase() {
        var c = config();
        var r = new RestCycle(new Random(2));
        r.tick(0, c, true, true, false, true, true, true);
        long t = r.deadline();
        r.tick(t, c, true, false, true, true, true, true);
        assertEquals(Action.NONE, r.tick(t + RestCycle.STOP_WAIT_MS + 1, c, true, false, true, true, true, true));
        // Only a queue or listing left after the wait: logs out anyway.
        assertEquals(Action.DISCONNECT, r.tick(t + RestCycle.STOP_WAIT_MS + 2, c, true, false, false, true, true, true));
    }

    @Test void playerStopsTheCycle() {
        var c = config();
        var r = new RestCycle(new Random(3));
        r.tick(0, c, true, true, false, true, true, true);
        r.tick(1000, c, false, true, false, true, true, false);
        assertEquals(Phase.OFF, r.phase());
        assertEquals("SESSION STOPPED", r.reason());

        // Joining a server during the break.
        r.tick(2000, c, true, true, false, true, true, true);
        long t = r.deadline();
        r.tick(t, c, true, true, false, true, true, true);
        assertEquals(Action.DISCONNECT, r.tick(t + 1, c, true, true, false, true, true, true));
        r.tick(t + 2, c, false, true, false, false, false, false);
        r.tick(t + RestCycle.LEAVE_MS + 10, c, false, true, false, true, false, false);
        assertEquals(Phase.OFF, r.phase());
        assertEquals("JOINED BY THE PLAYER", r.reason());

        // Turned off in the settings.
        r.tick(t + 2 * MIN, c, true, true, false, true, true, true);
        c.restCycle = false;
        r.tick(t + 3 * MIN, c, true, true, false, true, true, true);
        assertEquals(Phase.OFF, r.phase());
    }

    @Test void givesUpAfterFailedReconnects() {
        var c = config();
        var r = new RestCycle(new Random(4));
        r.tick(0, c, true, true, false, true, true, true);
        long t = r.deadline();
        r.tick(t, c, true, true, false, true, true, true);
        r.tick(t + 1, c, true, true, false, true, true, true);
        t = r.deadline();
        assertEquals(Action.CONNECT, r.tick(t, c, false, true, false, false, false, false));
        for (int i = 1; i < RestCycle.CONNECT_ATTEMPTS; i++)
            assertEquals(Action.CONNECT, r.tick(t + i * RestCycle.CONNECT_RETRY_MS, c, false, true, false, false, false, false));
        assertEquals(Action.GIVE_UP, r.tick(t + RestCycle.CONNECT_ATTEMPTS * RestCycle.CONNECT_RETRY_MS, c, false, true, false, false, false, false));
        assertEquals(Phase.OFF, r.phase());
    }

    @Test void restNowWithTheCycleOff() {
        var c = config();
        c.restCycle = false;
        var r = new RestCycle(new Random(4));
        long t = 0;
        assertNotNull(r.restNow(t, 30, false), "needs an armed session");
        assertNull(r.restNow(t, 30, true));
        assertEquals(Phase.STOPPING, r.phase());
        assertEquals(Action.DISCONNECT, r.tick(t + 1000, c, true, true, false, true, true, true));
        assertEquals(Phase.RESTING, r.phase());
        assertEquals(30 * MIN, r.deadline() - (t + 1000));
        // A new length during the break counts from now.
        assertNull(r.restNow(t + 2000, 10, false));
        assertEquals(t + 2000 + 10 * MIN, r.deadline());
        // Back early: logs in at once.
        assertNull(r.backNow(t + 3000, c));
        assertEquals(Action.CONNECT, r.tick(t + 3000, c, false, true, false, false, false, false));
        assertEquals(Action.NONE, r.tick(t + 4000, c, false, true, false, true, true, false));
        assertEquals(Phase.JOINING, r.phase());
        // Once armed again it stops instead of scheduling the next break.
        r.tick(t + 5000, c, true, true, false, true, true, true);
        assertEquals(Phase.OFF, r.phase());
        assertEquals(Action.NONE, r.tick(t + 6000, c, true, true, false, true, true, true));
        assertEquals(Phase.OFF, r.phase());
        assertEquals("NOT ON A BREAK", r.backNow(t + 7000, c));
    }

    @Test void restNowWithTheCycleOnUsesTheConfiguredBreak() {
        var c = config();
        var r = new RestCycle(new Random(5));
        r.tick(0, c, true, true, false, true, true, true);
        assertEquals(Phase.FLIPPING, r.phase());
        assertNull(r.restNow(1000, 0, true));
        // Busy: waits, and calling it off goes back to flipping with a fresh stretch.
        assertEquals(Action.NONE, r.tick(2000, c, true, false, true, true, true, true));
        assertNull(r.backNow(3000, c));
        assertEquals(Phase.FLIPPING, r.phase());
        assertNull(r.restNow(4000, 0, true));
        assertEquals(Action.DISCONNECT, r.tick(5000, c, true, true, false, true, true, true));
        long rest = r.deadline() - 5000;
        assertTrue(rest >= 100 * MIN && rest <= 141 * MIN, "rest " + rest);
        assertEquals("ALREADY ON A BREAK", r.restNow(6000, 0, false));
    }

    @Test void delayedStartWhileDisarmed() {
        var c = config();
        c.restCycle = false;
        var r = new RestCycle(new Random(6));
        long t = 0;
        assertNotNull(r.restUntil(t, t, false), "time already passed");
        assertNull(r.restUntil(t, t + 120 * MIN, false));
        // Disarmed: logs out on the next tick, no armed session needed.
        assertEquals(Action.DISCONNECT, r.tick(t + 1000, c, false, true, false, true, true, false));
        assertEquals(t + 120 * MIN, r.deadline());
        assertEquals(Action.NONE, r.tick(t + 60 * MIN, c, false, true, false, false, false, false));
        assertEquals(Action.CONNECT, r.tick(t + 120 * MIN, c, false, true, false, false, false, false));
        r.tick(t + 121 * MIN, c, false, true, false, true, true, false);
        assertEquals(Phase.JOINING, r.phase());
        // Arms once settled in SkyBlock, then flips on with the rest cycle off.
        assertEquals(Action.ARM, r.tick(t + 122 * MIN, c, false, true, false, true, true, false));
        r.tick(t + 123 * MIN, c, true, true, false, true, true, true);
        assertEquals(Phase.OFF, r.phase());
    }

    @Test void delayedStartWhileArmedWaitsThenFollowsTheCycle() {
        var c = config();
        var r = new RestCycle(new Random(7));
        r.tick(0, c, true, true, false, true, true, true);
        assertNull(r.restUntil(1000, 100 * MIN, true));
        assertEquals(Action.NONE, r.tick(2000, c, true, false, true, true, true, true), "busy buying");
        assertEquals(Action.DISCONNECT, r.tick(3000, c, true, true, false, true, true, true));
        assertEquals(100 * MIN, r.deadline());
        // A new time during the wait moves it.
        assertNull(r.restUntil(4000, 90 * MIN, false));
        assertEquals(90 * MIN, r.deadline());
        assertEquals(Action.CONNECT, r.tick(90 * MIN, c, false, true, false, false, false, false));
        r.tick(91 * MIN, c, false, true, false, true, true, false);
        r.tick(92 * MIN, c, true, true, false, true, true, true);
        assertEquals(Phase.FLIPPING, r.phase(), "rest cycle on: carries on as usual");
    }

    @Test void disarmedStartCalledOff() {
        var c = config();
        var r = new RestCycle(new Random(8));
        assertNull(r.restUntil(0, 60 * MIN, false));
        assertNull(r.backNow(1000, c));
        assertEquals(Phase.OFF, r.phase());
    }

    @Test void startTimes() {
        var zone = java.time.ZoneId.of("Australia/Sydney");
        var now = java.time.ZonedDateTime.of(2026, 11, 4, 22, 0, 30, 0, zone);
        assertEquals(java.time.ZonedDateTime.of(2026, 11, 5, 0, 0, 0, 0, zone), RestCycle.startAt("00:00", now));
        assertEquals(RestCycle.startAt("00:00", now), RestCycle.startAt("12am", now));
        assertEquals(RestCycle.startAt("00:00", now), RestCycle.startAt("midnight", now));
        assertEquals(java.time.ZonedDateTime.of(2026, 11, 4, 23, 30, 0, 0, zone), RestCycle.startAt("11:30pm", now));
        assertEquals(java.time.ZonedDateTime.of(2026, 11, 5, 6, 0, 0, 0, zone), RestCycle.startAt("6am", now));
        assertEquals(java.time.ZonedDateTime.of(2026, 11, 5, 22, 0, 0, 0, zone), RestCycle.startAt("22:00", now), "just passed: tomorrow");
        assertEquals(now.plusMinutes(90), RestCycle.startAt("1h30m", now));
        assertEquals(now.plusMinutes(120), RestCycle.startAt("2h", now));
        assertEquals(now.plusMinutes(45), RestCycle.startAt("45m", now));
        for (String bad : new String[]{"", "25:00", "13pm", "0am", "12:60", "soon", "0m", "12"})
            assertNull(RestCycle.startAt(bad, now), bad);
    }

    /** SkyBz's config clamps instead of refusing: every stretch stays at least 10 minutes and every break 5. */
    @Test void validation() {
        var c = config();
        c.restFlipVarianceMinutes = 235;
        c.normalized();
        assertEquals(230, c.restFlipVarianceMinutes);
        c = config();
        c.restBreakMinutes = 4;
        c.normalized();
        assertEquals(5, c.restBreakMinutes);
        assertTrue(c.restBreakMinutes - c.restBreakVarianceMinutes >= 5);
    }
}
