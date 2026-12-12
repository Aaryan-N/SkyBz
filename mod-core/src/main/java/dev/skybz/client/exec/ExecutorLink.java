package dev.skybz.client.exec;

import com.google.gson.Gson;
import dev.skybz.client.net.BackendClient;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Connects the executor to the backend: a heartbeat every few seconds (so the backend knows whether live trading can
 * run), answers sent until the backend has them, and a new command fetched only when the executor wants one. Runs on
 * its own thread; the executor itself only runs on the game thread.
 */
public final class ExecutorLink {
    static final long HEARTBEAT_MS = 3_000;
    private static final Gson GSON = new Gson();

    private final BackendClient client;
    private final BazaarExecutor executor;
    private final String version;
    private ScheduledExecutorService thread;
    private long heartbeatAt;

    /** The backend's last answer to a heartbeat; null while it cannot be reached. */
    public volatile Exec.Status status;

    public volatile String lastError;

    /** Unsent observations on disk too: nothing the game showed is lost to a restart while the backend is away. */
    private final Outbox outbox;

    public ExecutorLink(BackendClient client, BazaarExecutor executor, String version) {
        this.client = client;
        this.executor = executor;
        this.version = version;
        this.outbox = new Outbox(executor.journal().dir());
        // Left over from the last run: first in line, in their order.
        java.util.List<Exec.Observation> left = outbox.load();
        if (!left.isEmpty()) {
            java.util.List<Exec.Observation> now = new java.util.ArrayList<>(executor.observations);
            executor.observations.clear();
            executor.observations.addAll(left);
            executor.observations.addAll(now);
        }
    }

    public synchronized void start() {
        if (thread != null) {
            return;
        }
        thread = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SkyBz executor link");
            t.setDaemon(true);
            return t;
        });
        thread.scheduleWithFixedDelay(() -> {
            try {
                once(System.currentTimeMillis());
            } catch (RuntimeException e) {
                lastError = e.toString();
            }
        }, 500, 500, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (thread != null) {
            thread.shutdownNow();
            thread = null;
        }
    }

    /** One round (the thread calls this every half second): the outbox is saved whether or not the backend answers. */
    public void once(long now) {
        outbox.save(java.util.List.copyOf(executor.observations));
        try {
            if (now - heartbeatAt >= HEARTBEAT_MS) {
                heartbeatAt = now;
                BazaarExecutor e = executor;
                Exec.Heartbeat hb = new Exec.Heartbeat(
                        e.mode().name().toLowerCase(java.util.Locale.ROOT),
                        e.purse,
                        e.player,
                        e.skyblock,
                        e.cookie,
                        version,
                        e.fillHints.get(),
                        e.busy() || !e.idle,
                        e.activity(),
                        e.freeSlots < 0 ? null : e.freeSlots,
                        e.stash,
                        e.session());
                status = client.call("POST", "/api/v1/executor/heartbeat", GSON.toJson(hb), Exec.Status.class);
            }
            for (Exec.Result r; (r = executor.results.peek()) != null; ) {
                try {
                    client.call("POST", "/api/v1/executor/result", GSON.toJson(r), Ok.class);
                } catch (BackendClient.ApiException ex) {
                    // 409: the backend no longer waits for this answer (it restarted, or the fault was cleared).
                    if (ex.status != 409) {
                        throw ex;
                    }
                }
                executor.results.remove();
            }
            // What the game showed that no command caused, in order: the backend must see every one.
            for (Exec.Observation ob; (ob = executor.observations.peek()) != null; ) {
                client.call("POST", "/api/v1/executor/observe", GSON.toJson(ob), Ok.class);
                executor.observations.remove();
            }
            outbox.save(java.util.List.copyOf(executor.observations));
            if (executor.wantsWork() && status != null && Boolean.TRUE.equals(status.live()) && status.fault() == null) {
                Exec.Next next = client.call("GET", "/api/v1/executor/next", null, Exec.Next.class);
                if (next.command() != null) {
                    executor.offer(next.command());
                }
            }
            lastError = null;
        } catch (BackendClient.ApiException ex) {
            lastError = ex.getMessage();
            if (ex.status == 0 || ex.status == 401) {
                status = null;
            }
        }
    }

    record Ok(Boolean ok) {}
}
