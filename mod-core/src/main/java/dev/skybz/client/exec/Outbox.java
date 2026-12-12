package dev.skybz.client.exec;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * What the game showed (fills, sales, orders by hand) that the backend has not taken yet, kept on disk as well as in
 * memory, so a fill seen while the backend is stopped (SkyCoord gave the game to the Auction House) or unreachable
 * survives a game restart and is sent when the backend is back. {@code config/skybz/outbox.jsonl}, one observation per
 * line, rewritten whole and atomically whenever the queue changes; empty when everything has been sent.
 *
 * <p>Repeats are harmless: the backend ignores an observation it has already had in the same session, and a replayed
 * one from an earlier session only re-states a fill the manager also reads from Manage Orders when it catches up.
 */
public final class Outbox {
    private static final Gson GSON = new Gson();
    private final Path file;
    private List<Exec.Observation> saved = List.of();

    /** @param dir the folder, or null for none (tests) */
    public Outbox(Path dir) {
        this.file = dir == null ? null : dir.resolve("outbox.jsonl");
    }

    /** What an earlier run left unsent, oldest first. A damaged line is skipped, not fatal. */
    public List<Exec.Observation> load() {
        List<Exec.Observation> out = new ArrayList<>();
        if (file == null || !Files.exists(file)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    Exec.Observation ob = GSON.fromJson(line, Exec.Observation.class);
                    if (ob != null && ob.kind() != null) {
                        out.add(ob);
                    }
                } catch (RuntimeException ignored) {
                    // One bad line loses one line.
                }
            }
        } catch (IOException ignored) {
            // Unreadable: start empty; the journal still has every line seen.
        }
        saved = List.copyOf(out);
        return out;
    }

    /** Writes the queue when it differs from what is on disk. */
    public void save(List<Exec.Observation> pending) {
        if (file == null || pending.equals(saved)) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling("outbox.jsonl.tmp");
            StringBuilder b = new StringBuilder();
            for (Exec.Observation ob : pending) {
                b.append(GSON.toJson(ob)).append('\n');
            }
            Files.writeString(tmp, b.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            saved = List.copyOf(pending);
        } catch (IOException ignored) {
            // Kept in memory still; tried again next round.
        }
    }
}
