package dev.skybz.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * The mod's settings, in {@code config/skybz/config.json}. The admin token is kept apart in {@code credentials.json}
 * so the settings file can be shared without leaking it. Unknown or broken files fall back to defaults.
 */
public final class ClientConfig {
    public static final String DEFAULT_URL = "http://127.0.0.1:8090";

    public String backendUrl = DEFAULT_URL;
    /** Name the backend's audit log records for commands sent from the game; blank uses the player's name. */
    public String operator = "";
    public boolean hudEnabled = true;
    /** 0 top-left, 1 top-right, 2 bottom-left, 3 bottom-right. */
    public int hudCorner = 0;
    /** Open flips listed in the HUD (0 hides the list). */
    public int hudRows = 4;
    /** Toasts for finished flips, stop-losses, errors and kill switch changes. */
    public boolean toasts = true;
    /** Also toast every opening and fill (busy). */
    public boolean toastFills = false;
    public float uiScale = 1.0f;
    public String theme = "Midnight";

    // The in-game executor's own limits. The backend cannot change these: they are checked in the game before
    // anything is clicked, whatever the backend asks for.
    /** Most coins one buy order may cost. */
    public double execMaxOrderCoins = 5_000_000;
    /** Never place a buy order that would leave less than this in the purse. */
    public double execPurseReserve = 1_000_000;
    /** Most commands (each a few clicks) carried out per hour. */
    public int execMaxCommandsPerHour = 400;

    /** Not saved in config.json. */
    public transient String token = "";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private record Credentials(String token) {}

    public ClientConfig normalized() {
        if (backendUrl == null || backendUrl.isBlank()) {
            backendUrl = DEFAULT_URL;
        }
        backendUrl = backendUrl.trim();
        operator = operator == null ? "" : operator.trim();
        hudCorner = Math.floorMod(hudCorner, 4);
        hudRows = Math.max(0, Math.min(10, hudRows));
        uiScale = Float.isFinite(uiScale) ? Math.max(0.5f, Math.min(2f, uiScale)) : 1f;
        theme = theme == null ? "Midnight" : theme;
        execMaxOrderCoins = Double.isFinite(execMaxOrderCoins) ? Math.max(0, Math.min(1_000_000_000, execMaxOrderCoins)) : 5_000_000;
        execPurseReserve = Double.isFinite(execPurseReserve) ? Math.max(0, execPurseReserve) : 1_000_000;
        execMaxCommandsPerHour = Math.max(1, Math.min(2_000, execMaxCommandsPerHour));
        token = token == null ? "" : token.trim();
        return this;
    }

    public static ClientConfig load(Path dir) {
        ClientConfig c = null;
        try {
            Path f = dir.resolve("config.json");
            if (Files.exists(f)) {
                c = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), ClientConfig.class);
            }
        } catch (IOException | JsonParseException e) {
            c = null;
        }
        if (c == null) {
            c = new ClientConfig();
        }
        try {
            Path f = dir.resolve("credentials.json");
            if (Files.exists(f)) {
                Credentials cr = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Credentials.class);
                c.token = cr == null || cr.token() == null ? "" : cr.token();
            }
        } catch (IOException | JsonParseException e) {
            c.token = "";
        }
        return c.normalized();
    }

    public void save(Path dir) throws IOException {
        normalized();
        Files.createDirectories(dir);
        write(dir.resolve("config.json"), GSON.toJson(this));
        write(dir.resolve("credentials.json"), GSON.toJson(new Credentials(token)));
    }

    /** Written to a temporary file and moved into place, so a crash never leaves half a file. */
    private static void write(Path f, String text) throws IOException {
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
