package dev.skybz.client.net;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Polls the SkyBz backend's admin API and keeps the latest of each answer. The game thread only ever reads the
 * snapshot fields (all immutable records swapped in whole) and drains {@link #newNotices}; nothing here blocks it.
 * Commands (start, pause, kill, ...) run on a worker and report back a one-line message.
 */
public final class BackendClient {
    /** What the connection is doing, for the status line. */
    public enum Status {
        NO_TOKEN,
        CONNECTING,
        ONLINE,
        UNAUTHORIZED,
        OFFLINE
    }

    /** Where and as whom to connect; read again on every request so settings changes apply at once. */
    public record Settings(String url, String token, String operator) {}

    /** One HTTP exchange; the default sends it with {@link HttpClient}, tests answer it themselves. */
    public interface Transport {
        Reply send(String method, String url, Map<String, String> headers, String body) throws IOException, InterruptedException;
    }

    public record Reply(int status, String body) {}

    static final long ORDERS_EVERY_MS = 2_000;
    static final long FLIPS_EVERY_MS = 15_000;
    static final long PROFIT_EVERY_MS = 30_000;
    static final long BOOK_EVERY_MS = 15_000;
    static final long RISK_EVERY_MS = 30_000;
    static final long PRODUCT_FRESH_MS = 15_000;

    private static final Gson GSON = new Gson();

    private final Supplier<Settings> settings;
    private final Transport transport;

    public volatile Status status = Status.CONNECTING;
    public volatile String lastError;
    public volatile long lastOk;
    /** Round trip of the last health check in milliseconds (-1 before one answered). */
    public volatile double pingMs = -1;
    public volatile Api.Health health;
    public volatile Api.Orders orders;
    public volatile Api.Flips flips;
    public volatile Api.Profit profit;
    /** Every product's top of book and name (for the Bazaar overlays); empty until the first fetch. */
    public volatile Book book = Book.EMPTY;
    /**
     * The active risk settings as the backend sent them (all fields, so a change can be sent back whole: the backend
     * resets any field missing from a PUT to its default). Null until fetched.
     */
    public volatile JsonObject risk;
    /** The last product asked for with {@link #requestProduct}, or null. */
    public volatile Api.ProductDetail product;
    /** Recent activity, oldest first (at most 100). */
    public volatile List<Api.Notice> notices = List.of();
    /** Notices that arrived since the game last drained them (for toasts). The first fetch after connecting is not queued. */
    public final ConcurrentLinkedQueue<Api.Notice> newNotices = new ConcurrentLinkedQueue<>();

    private long noticeBoot = -1;
    private long noticeSeq;
    private long flipsAt;
    private long profitAt;
    private long bookAt;
    private long riskAt;
    private volatile String productWanted;
    private volatile long productAt;
    private String lastKey = "";

    private ScheduledExecutorService poller;
    private ExecutorService worker;

    public BackendClient(Supplier<Settings> settings) {
        this(settings, httpTransport());
    }

    public BackendClient(Supplier<Settings> settings, Transport transport) {
        this.settings = settings;
        this.transport = transport;
    }

    public synchronized void start() {
        if (poller != null) {
            return;
        }
        poller = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "SkyBz poller"));
        worker = Executors.newSingleThreadExecutor(r -> daemon(r, "SkyBz commands"));
        poller.scheduleWithFixedDelay(() -> {
            try {
                pollOnce(System.currentTimeMillis());
            } catch (RuntimeException e) {
                lastError = e.toString();
            }
        }, 0, ORDERS_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    /** One polling round now, off the caller's thread (after a command, or when SkyCoord wakes SkyBz). */
    public void refreshSoon() {
        ScheduledExecutorService p = poller;
        if (p != null) {
            p.execute(() -> {
                try {
                    pollOnce(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    lastError = e.toString();
                }
            });
        }
    }

    public synchronized void stop() {
        if (poller != null) {
            poller.shutdownNow();
            worker.shutdownNow();
            poller = null;
            worker = null;
        }
    }

    /** Forgets everything fetched (after the URL or token changes) and polls again soon. */
    public synchronized void reset() {
        orders = null;
        flips = null;
        profit = null;
        health = null;
        notices = List.of();
        newNotices.clear();
        noticeBoot = -1;
        noticeSeq = 0;
        flipsAt = 0;
        profitAt = 0;
        bookAt = 0;
        riskAt = 0;
        book = Book.EMPTY;
        risk = null;
        product = null;
        productAt = 0;
        status = Status.CONNECTING;
        lastError = null;
    }

    /** One polling round: orders, health and notices every time; flips and profit less often (the poller calls this). */
    public synchronized void pollOnce(long now) {
        Settings s = settings.get();
        String key = s.url() + "\n" + s.token();
        if (!key.equals(lastKey)) {
            lastKey = key;
            reset();
        }
        if (s.token() == null || s.token().isBlank()) {
            status = Status.NO_TOKEN;
            return;
        }
        try {
            orders = get("/api/v1/orders", Api.Orders.class);
            long t0 = System.nanoTime();
            health = get("/health", Api.Health.class);
            pingMs = (System.nanoTime() - t0) / 1e6;
            pollNotices();
            if (now - flipsAt >= FLIPS_EVERY_MS) {
                flips = get("/api/v1/flips?limit=100", Api.Flips.class);
                flipsAt = now;
            }
            if (now - profitAt >= PROFIT_EVERY_MS) {
                profit = get("/api/v1/profit", Api.Profit.class);
                profitAt = now;
            }
            if (now - bookAt >= BOOK_EVERY_MS) {
                try {
                    book = Book.parse(sendRaw("GET", "/api/v1/market/book", null));
                } catch (ApiException | RuntimeException e) {
                    // an old backend without the endpoint, or a bad answer: keep the last book
                }
                bookAt = now;
            }
            if (now - riskAt >= RISK_EVERY_MS) {
                try {
                    risk = get("/api/v1/config/risk", JsonObject.class);
                } catch (ApiException e) {
                    if (e.status == 401 || e.status == 0) {
                        throw e;
                    }
                }
                riskAt = now;
            }
            String want = productWanted;
            if (want != null && (product == null || !want.equals(product.productId()) || now - productAt >= PRODUCT_FRESH_MS)) {
                try {
                    product = get("/api/v1/products/" + encode(want), Api.ProductDetail.class);
                } catch (ApiException e) {
                    if (e.status != 404) {
                        throw e;
                    }
                    product = new Api.ProductDetail(want, 0, null, null, null, null);
                }
                productAt = now;
            }
            status = Status.ONLINE;
            lastOk = now;
            lastError = null;
        } catch (ApiException e) {
            status = e.status == 401 ? Status.UNAUTHORIZED : Status.OFFLINE;
            lastError = e.getMessage();
        }
    }

    private void pollNotices() throws ApiException {
        boolean first = noticeBoot < 0;
        Api.Notices r = get("/api/v1/notices?since=" + (first ? 0 : noticeSeq), Api.Notices.class);
        if (!first && r.boot() != noticeBoot) {
            // The backend restarted: ask again from the start of its new numbering.
            r = get("/api/v1/notices?since=0", Api.Notices.class);
        }
        List<Api.Notice> list = new ArrayList<>(notices);
        if (r.boot() != noticeBoot) {
            // First fetch, or the backend restarted and its sequence numbers start again: show what it has without
            // toasting all of it.
            list.clear();
            first = true;
            noticeBoot = r.boot();
        }
        if (r.notices() != null) {
            for (Api.Notice n : r.notices()) {
                list.add(n);
                if (!first) {
                    newNotices.add(n);
                }
            }
        }
        noticeSeq = r.last();
        notices = List.copyOf(list.size() > 100 ? list.subList(list.size() - 100, list.size()) : list);
    }

    // --- commands -------------------------------------------------------------------------------------------------

    /** start, pause, stop, kill (with a reason), resetKill. Completes with a message for chat or a toast. */
    public CompletableFuture<String> control(String action, String reason) {
        return control(action, reason, null);
    }

    /** With an optional value for actions that take one. */
    public CompletableFuture<String> control(String action, String reason, Boolean value) {
        JsonObject body = new JsonObject();
        body.addProperty("action", action);
        if (value != null) {
            body.addProperty("value", value);
        }
        if (reason != null && !reason.isBlank()) {
            body.addProperty("reason", reason);
        }
        return async(() -> {
            Api.ControlResult r = send("POST", "/api/v1/control", body.toString(), Api.ControlResult.class);
            if (orders != null && r.control() != null) {
                Api.Manager m = orders.manager();
                orders = new Api.Orders(new Api.Manager(r.control(), m.open(), m.committed(), m.slots(), m.slotsUsed(), m.placedToday(),
                        m.risk(), m.buyingDone()), orders.account(), orders.executor());
            }
            if ("resumeExecutor".equals(action)) {
                return "Executor fault cleared";
            }
            return r.control() == null ? "Done" : "SkyBz is now " + r.control().label();
        });
    }

    /**
     * Asks for one product's detail (order book, history, SkyBz's score) on the next polls, until another is asked for.
     * The answer appears in {@link #product}.
     */
    public void requestProduct(String productId) {
        if (productId != null && !productId.equals(productWanted)) {
            productWanted = productId;
            productAt = 0;
        }
    }

    /**
     * Changes risk settings: {@code changes} is applied over the last settings fetched and the whole object is sent
     * (the backend resets any missing field to its default).
     */
    public CompletableFuture<String> putRisk(JsonObject changes) {
        return async(() -> {
            JsonObject base = risk != null ? risk.deepCopy() : get("/api/v1/config/risk", JsonObject.class);
            for (var e : changes.entrySet()) {
                base.add(e.getKey(), e.getValue());
            }
            JsonObject r = send("PUT", "/api/v1/config/risk", base.toString(), JsonObject.class);
            if (r.has("risk") && r.get("risk").isJsonObject()) {
                risk = r.getAsJsonObject("risk");
            }
            return "Settings saved";
        });
    }

    /** Stops buying for one open flip (what was bought is still sold). */
    public CompletableFuture<String> cancelFlip(String flipId, String product) {
        return async(() -> {
            send("POST", "/api/v1/flips/" + encode(flipId) + "/cancel", "{}", JsonObject.class);
            return "Stopped buying " + product;
        });
    }

    /**
     * Forgets one open flip: the engine drops it from its record without doing anything in game (for one you handled
     * yourself, such as an insta-sell it did not see). Nothing is cancelled or sold.
     */
    public CompletableFuture<String> forgetFlip(String flipId, String product) {
        return async(() -> {
            send("POST", "/api/v1/flips/" + encode(flipId) + "/forget", "{}", JsonObject.class);
            refreshSoon();
            return "Forgot " + product + ": it is off the record";
        });
    }

    private interface Call {
        String run() throws ApiException;
    }

    private CompletableFuture<String> async(Call call) {
        ExecutorService w = worker;
        CompletableFuture<String> f = new CompletableFuture<>();
        Runnable task = () -> {
            try {
                f.complete(call.run());
            } catch (ApiException e) {
                f.complete("Failed: " + e.getMessage());
            } catch (RuntimeException e) {
                f.complete("Failed: " + e);
            }
        };
        if (w == null) {
            task.run();
        } else {
            w.execute(task);
        }
        return f;
    }

    // --- HTTP -----------------------------------------------------------------------------------------------------

    public static final class ApiException extends Exception {
        private static final long serialVersionUID = 1L;
        public final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** One request with the configured URL and token (the executor link uses this). */
    public <T> T call(String method, String path, String body, Class<T> type) throws ApiException {
        return send(method, path, body, type);
    }

    private <T> T get(String path, Class<T> type) throws ApiException {
        return send("GET", path, null, type);
    }

    private <T> T send(String method, String path, String body, Class<T> type) throws ApiException {
        String text = sendRaw(method, path, body);
        try {
            T value = GSON.fromJson(text, type);
            if (value == null) {
                throw new ApiException(200, "empty answer from " + path);
            }
            return value;
        } catch (JsonParseException e) {
            throw new ApiException(200, "unexpected answer from " + path);
        }
    }

    /** The body of a successful answer. */
    private String sendRaw(String method, String path, String body) throws ApiException {
        Settings s = settings.get();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Admin-Token", s.token() == null ? "" : s.token().trim());
        headers.put("Accept", "application/json");
        if (!"GET".equals(method)) {
            headers.put("Content-Type", "application/json");
            headers.put("X-Operator", ascii(s.operator() == null || s.operator().isBlank() ? "minecraft" : s.operator()));
            headers.put("X-Source", "minecraft");
        }
        Reply reply;
        try {
            reply = transport.send(method, base(s.url()) + path, headers, body);
        } catch (IOException | IllegalArgumentException e) {
            throw new ApiException(0, "backend unreachable at " + base(s.url()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(0, "interrupted");
        }
        if (reply.status() == 401) {
            throw new ApiException(401, "the admin token was refused");
        }
        if (reply.status() < 200 || reply.status() >= 300) {
            String msg = "HTTP " + reply.status();
            try {
                Api.ErrorBody e = GSON.fromJson(reply.body(), Api.ErrorBody.class);
                if (e != null && e.message() != null) {
                    msg = e.message();
                }
            } catch (JsonParseException ignored) {
                // not JSON
            }
            throw new ApiException(reply.status(), msg);
        }
        return reply.body();
    }

    static String base(String url) {
        String u = url == null || url.isBlank() ? "http://127.0.0.1:8090" : url.trim();
        if (!u.contains("://")) {
            u = "http://" + u;
        }
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    private static String ascii(String s) {
        String out = s.replaceAll("[^\\x20-\\x7e]", "");
        return out.length() > 60 ? out.substring(0, 60) : out;
    }

    private static String encode(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    private static Transport httpTransport() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        return (method, url, headers, body) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
            headers.forEach(b::header);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Reply(res.statusCode(), res.body());
        };
    }
}
