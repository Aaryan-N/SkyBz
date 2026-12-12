package dev.skybz.client.exec;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;

/**
 * The executor's records, under {@code config/skybz}:
 *
 * <ul>
 *   <li>{@code executor-journal.jsonl}: every command, result and mode change, one JSON object per line;
 *   <li>{@code menus.log} (record mode only): every menu the game opens, with its items and lore, and every chat
 *       line, for checking the words in {@link BazaarText} against the real game.
 * </ul>
 */
public class Journal {
    static final long MAX_BYTES = 5_000_000;
    private static final Gson GSON = new Gson();

    private final Path dir;
    private volatile boolean recording;
    private String lastMenu = "";

    public Journal(Path dir) {
        this.dir = dir;
    }

    /** The folder the records go in; null for none. */
    public Path dir() {
        return dir;
    }

    /** A journal that keeps nothing (tests). */
    public static Journal none() {
        return new Journal(null);
    }

    public boolean recording() {
        return recording;
    }

    public void setRecording(boolean on) {
        recording = on;
        lastMenu = "";
        if (on) {
            append("menus.log", "==== recording started " + Instant.now() + "\n");
        }
    }

    public void write(String event, String text, Object detail) {
        JsonObject o = new JsonObject();
        o.addProperty("at", System.currentTimeMillis());
        o.addProperty("event", event);
        o.addProperty("text", text);
        if (detail != null) {
            o.add("detail", GSON.toJsonTree(detail));
        }
        append("executor-journal.jsonl", GSON.toJson(o) + "\n");
    }

    /** In record mode: the menu when it changes, and the chat. */
    public void record(GamePort.Menu m, List<String> chat) {
        if (!recording) {
            return;
        }
        StringBuilder b = new StringBuilder();
        for (String l : chat) {
            b.append(Instant.now()).append(" CHAT ").append(l).append('\n');
        }
        String key = m == null ? "" : BazaarExecutor.sig(m) + m.slots().hashCode();
        if (m != null && m.ready() && !key.equals(lastMenu)) {
            b.append(Instant.now())
                    .append(" MENU '")
                    .append(m.title())
                    .append("' container=")
                    .append(m.containerId())
                    .append(" revision=")
                    .append(m.revision())
                    .append(m.sign() ? " (sign)" : "")
                    .append('\n');
            for (GamePort.Slot s : m.slots()) {
                if (s.inventory()) {
                    continue;
                }
                b.append("  [").append(s.index()).append("] ").append(s.name());
                if (s.itemId() != null) {
                    b.append(" {").append(s.itemId()).append('}');
                }
                if (s.count() > 1) {
                    b.append(" x").append(s.count());
                }
                b.append('\n');
                for (String l : s.lore()) {
                    if (!l.isBlank()) {
                        b.append("      ").append(l).append('\n');
                    }
                }
            }
        }
        lastMenu = m == null ? "" : key;
        if (b.length() > 0) {
            append("menus.log", b.toString());
        }
    }

    private void append(String file, String text) {
        if (dir == null) {
            return;
        }
        try {
            Files.createDirectories(dir);
            Path f = dir.resolve(file);
            if (Files.exists(f) && Files.size(f) > MAX_BYTES) {
                Files.move(f, dir.resolve(file + ".old"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(f, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // Losing a journal line must never stop the game.
        }
    }
}
