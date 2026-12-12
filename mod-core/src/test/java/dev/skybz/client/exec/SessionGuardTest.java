package dev.skybz.client.exec;

import static org.junit.jupiter.api.Assertions.*;

import dev.skybz.client.config.ClientConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SessionGuardTest {
    /** A player standing still on their island; tests move them about. */
    final class Game implements SessionGuard.Game {
        boolean ready = true;
        boolean input;
        double x = 0.5;
        float yaw;
        int slot;
        final List<String> commands = new ArrayList<>();
        int disconnects;
        int reconnects;
        int alarms;

        @Override
        public boolean ready() {
            return ready;
        }

        @Override
        public boolean inSkyBlock() {
            return true;
        }

        @Override
        public boolean onIsland() {
            return true;
        }

        @Override
        public boolean userInput() {
            boolean i = input;
            input = false;
            return i;
        }

        @Override
        public StaffCheck.Snapshot snapshot(boolean acting) {
            return new StaffCheck.Snapshot("world", x, 64, 0.5, 0, 0, 0, 0.1, 1.02, yaw, 0, slot, (int) Math.floor(x), 64, 0, 0, null, false, false);
        }

        @Override
        public void command(String command) {
            commands.add(command);
        }

        @Override
        public void disconnect(String why) {
            disconnects++;
            ready = false;
        }

        @Override
        public void reconnect() {
            reconnects++;
        }

        @Override
        public void alarm() {
            alarms++;
        }
    }

    final Game game = new Game();
    final ClientConfig config = new ClientConfig();
    final List<String> said = new ArrayList<>();
    final BazaarExecutor executor = new BazaarExecutor(new BazaarExecutorTest().game, () -> new BazaarExecutor.Guards(1e6, 0, 100), s -> {}, Journal.none(),
            new Random(1));
    final SessionGuard guard = new SessionGuard(executor, () -> config, said::add, game, new RestCycle(new Random(2)));
    long now = 100_000;

    void ticks(int n) {
        for (int i = 0; i < n; i++) {
            now += 50;
            guard.tick(now);
        }
    }

    @Test
    void a_camera_turn_nobody_made_stops_the_executor() {
        executor.setMode(BazaarExecutor.Mode.AUTO);
        ticks(5);
        game.yaw = 90;
        ticks(1);
        assertEquals(BazaarExecutor.Mode.OFF, executor.mode());
        assertNull(guard.session());
        assertEquals(1, game.alarms);
        assertTrue(said.get(said.size() - 1).contains("camera rotated"), said.toString());
        Exec.Observation ob = executor.observations.poll();
        assertNotNull(ob, "the backend (and Discord) hears about it");
        assertEquals("staff", ob.kind());
        assertTrue(ob.name().contains("camera rotated"));
    }

    @Test
    void the_players_own_mouse_explains_it() {
        executor.setMode(BazaarExecutor.Mode.AUTO);
        ticks(5);
        game.input = true;
        game.yaw = 90;
        ticks(1);
        assertEquals(BazaarExecutor.Mode.AUTO, executor.mode());
    }

    @Test
    void a_teleport_and_a_hotbar_change_stop_it_too() {
        executor.setMode(BazaarExecutor.Mode.ASSIST);
        ticks(5);
        game.x = 40;
        ticks(1);
        assertEquals(BazaarExecutor.Mode.OFF, executor.mode());
        executor.setMode(BazaarExecutor.Mode.ASSIST);
        ticks(5);
        game.slot = 3;
        ticks(1);
        assertEquals(BazaarExecutor.Mode.OFF, executor.mode());
    }

    @Test
    void a_server_reboot_transfer_is_not_a_staff_check() {
        executor.setMode(BazaarExecutor.Mode.AUTO);
        ticks(5);
        guard.onChat("Evacuating to Hub...", now);
        game.x = 300;
        ticks(1);
        assertEquals(BazaarExecutor.Mode.AUTO, executor.mode());
    }

    @Test
    void under_skycoord_its_own_staff_check_and_breaks_stay_off() {
        guard.guardedBySkyCoord = true;
        config.restCycle = true;
        config.restFlipMinutes = 10;
        config.restFlipVarianceMinutes = 0;
        executor.setMode(BazaarExecutor.Mode.AUTO);
        ticks(5);
        game.yaw = 90;
        ticks(1);
        assertEquals(BazaarExecutor.Mode.AUTO, executor.mode(), "SkyCoord's staff check covers the Bazaar");
        assertEquals(0, game.alarms);
        now += 11 * 60_000;
        ticks(2);
        assertEquals(0, game.disconnects, "SkyCoord takes the breaks");
        assertEquals(RestCycle.Phase.OFF, guard.rest().phase());
        guard.onChat("You are AFK. Move around to return from AFK.", now);
        assertEquals(0, game.disconnects);
    }

    @Test
    void a_rest_break_logs_out_and_comes_back_switched_on() {
        config.restCycle = true;
        config.restFlipMinutes = 10;
        config.restFlipVarianceMinutes = 0;
        config.restBreakMinutes = 5;
        config.restBreakVarianceMinutes = 0;
        // Staff checks would fire on the reconnect's world change in this fake; the break is what is tested here.
        config.staffCheckTeleport = false;
        executor.setMode(BazaarExecutor.Mode.AUTO);
        ticks(1);
        assertEquals(RestCycle.Phase.FLIPPING, guard.rest().phase());
        now += 11 * 60_000;
        ticks(2);
        assertEquals(1, game.disconnects);
        assertTrue(executor.observations.stream().anyMatch(o -> "rest".equals(o.kind())), "the break is reported");
        assertEquals(BazaarExecutor.Mode.OFF, executor.mode());
        assertEquals(BazaarExecutor.Mode.AUTO, guard.session(), "a break keeps the session");
        now += 7 * 60_000;
        ticks(1);
        assertEquals(1, game.reconnects);
        game.ready = true;
        ticks(1);
        now += RestCycle.SETTLE_MAX_MS + 1;
        ticks(2);
        assertEquals(BazaarExecutor.Mode.AUTO, executor.mode(), "switched back on after the break");
    }

    @Test
    void switching_off_by_hand_ends_the_session() {
        executor.setMode(BazaarExecutor.Mode.AUTO);
        ticks(1);
        executor.setMode(BazaarExecutor.Mode.OFF);
        ticks(1);
        assertNull(guard.session());
    }
}
