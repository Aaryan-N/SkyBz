package dev.skybz.client;

import dev.skybz.client.net.BackendClient;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Answers the backend's endpoints from the JSON captured from a real backend (tests/fixtures). */
public final class FakeBackend implements BackendClient.Transport {
    public record Request(String method, String url, Map<String, String> headers, String body) {}

    public final List<Request> requests = new ArrayList<>();
    public final Map<String, String> answers = new HashMap<>();
    public boolean down;
    public String validToken = "secret-token";

    public FakeBackend() {
        answers.put("/api/v1/orders", fixture("orders"));
        answers.put("/health", fixture("health"));
        answers.put("/api/v1/notices", fixture("notices"));
        answers.put("/api/v1/flips", fixture("flips"));
        answers.put("/api/v1/profit", fixture("profit"));
        answers.put("/api/v1/market/book", fixture("book"));
        answers.put("/api/v1/config/risk", fixture("risk"));
        answers.put("/api/v1/control", "{\"ok\":true,\"control\":{\"mode\":\"running\",\"killed\":false,\"killReason\":null,"
                + "\"killedAt\":null,\"dryRun\":true}}");
    }

    public static String fixture(String name) {
        try (InputStream in = FakeBackend.class.getResourceAsStream("/fixtures/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException | NullPointerException e) {
            throw new IllegalStateException("missing fixture " + name, e);
        }
    }

    @Override
    public BackendClient.Reply send(String method, String url, Map<String, String> headers, String body) throws IOException {
        requests.add(new Request(method, url, Map.copyOf(headers), body));
        if (down) {
            throw new IOException("connection refused");
        }
        if (!validToken.equals(headers.get("X-Admin-Token"))) {
            return new BackendClient.Reply(401, "{\"message\":\"unauthorized\"}");
        }
        String path = url.replaceFirst("^https?://[^/]+", "").replaceFirst("\\?.*$", "");
        if (path.equals("/api/v1/config/risk") && "PUT".equals(method)) {
            return new BackendClient.Reply(200, "{\"ok\":true,\"risk\":" + body + "}");
        }
        if (path.startsWith("/api/v1/products/")) {
            return new BackendClient.Reply(200, fixture("product"));
        }
        if (path.matches("/api/v1/flips/.+/cancel")) {
            return new BackendClient.Reply(200, "{\"ok\":true}");
        }
        String answer = answers.get(path);
        return answer == null ? new BackendClient.Reply(404, "{\"message\":\"no route " + path + "\"}") : new BackendClient.Reply(200, answer);
    }

    public List<Request> posts() {
        return requests.stream().filter(r -> r.method().equals("POST")).toList();
    }
}
