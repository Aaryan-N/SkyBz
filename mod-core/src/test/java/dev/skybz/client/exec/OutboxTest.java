package dev.skybz.client.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OutboxTest {
    @TempDir
    Path dir;

    private static Exec.Observation fill(long seq) {
        return new Exec.Observation("s1", seq, "filled", "buy", "Enchanted Diamond", 64L, 1000.0, null);
    }

    @Test
    void unsent_fills_survive_a_restart_in_order() {
        new Outbox(dir).save(List.of(fill(1), fill(2)));
        assertEquals(List.of(fill(1), fill(2)), new Outbox(dir).load());
    }

    @Test
    void everything_sent_leaves_nothing_behind() {
        Outbox o = new Outbox(dir);
        o.save(List.of(fill(1)));
        o.save(List.of());
        assertEquals(List.of(), new Outbox(dir).load());
    }

    @Test
    void a_damaged_line_loses_only_that_line() throws Exception {
        Files.writeString(dir.resolve("outbox.jsonl"), "{broken\n" + new com.google.gson.Gson().toJson(fill(3)) + "\n");
        assertEquals(List.of(fill(3)), new Outbox(dir).load());
    }
}
