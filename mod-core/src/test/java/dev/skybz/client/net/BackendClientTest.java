package dev.skybz.client.net;

import static org.assertj.core.api.Assertions.assertThat;

import dev.skybz.client.FakeBackend;
import org.junit.jupiter.api.Test;

class BackendClientTest {
    private final FakeBackend fake = new FakeBackend();
    private BackendClient.Settings settings = new BackendClient.Settings("127.0.0.1:8090/", "secret-token", "Steve");
    private final BackendClient client = new BackendClient(() -> settings, fake);

    @Test
    void readsEverythingTheBackendSends() {
        client.pollOnce(1_000_000);
        assertThat(client.status).isEqualTo(BackendClient.Status.ONLINE);
        assertThat(client.orders.manager().control().mode()).isEqualTo("stopped");
        assertThat(client.orders.manager().open()).isNotEmpty();
        Api.OpenFlip f = client.orders.manager().open().get(0);
        assertThat(f.productId()).isEqualTo("ENCHANTED_COPPER_BLOCK");
        assertThat(f.liveSell()).isNotNull();
        assertThat(client.orders.account().equity()).isGreaterThan(0);
        assertThat(client.flips.flips()).isNotEmpty();
        assertThat(client.profit.windows()).containsKey("day");
        assertThat(client.health.status()).isEqualTo("ok");
        assertThat(client.notices).isNotEmpty();
        assertThat(fake.requests.get(0).url()).isEqualTo("http://127.0.0.1:8090/api/v1/orders");
    }

    @Test
    void doesNothingWithoutAToken() {
        settings = new BackendClient.Settings("http://127.0.0.1:8090", " ", "Steve");
        client.pollOnce(1);
        assertThat(client.status).isEqualTo(BackendClient.Status.NO_TOKEN);
        assertThat(fake.requests).isEmpty();
    }

    @Test
    void reportsARefusedTokenAndAnUnreachableBackend() {
        settings = new BackendClient.Settings("http://127.0.0.1:8090", "wrong", "Steve");
        client.pollOnce(1);
        assertThat(client.status).isEqualTo(BackendClient.Status.UNAUTHORIZED);

        settings = new BackendClient.Settings("http://127.0.0.1:8090", "secret-token", "Steve");
        fake.down = true;
        client.pollOnce(2);
        assertThat(client.status).isEqualTo(BackendClient.Status.OFFLINE);
        assertThat(client.lastError).contains("unreachable");
    }

    @Test
    void onlyNoticesAfterTheFirstFetchBecomeToasts() {
        client.pollOnce(1);
        assertThat(client.newNotices).isEmpty();
        fake.answers.put("/api/v1/notices", "{\"boot\":1796893700000,\"last\":6,\"notices\":[{\"seq\":6,\"at\":5,\"kind\":\"sold\","
                + "\"productId\":\"WHEAT\",\"flipId\":\"F9\",\"coins\":1200.5,\"message\":\"Flipped WHEAT\"}]}");
        client.pollOnce(2);
        assertThat(client.newNotices).extracting(Api.Notice::kind).containsExactly("sold");
        assertThat(fake.requests.stream().filter(r -> r.url().contains("notices")).reduce((a, b) -> b).orElseThrow().url())
                .endsWith("since=5");
    }

    @Test
    void aRestartedBackendIsReadFromTheStartWithoutToasts() {
        client.pollOnce(1);
        fake.answers.put("/api/v1/notices", "{\"boot\":42,\"last\":1,\"notices\":[{\"seq\":1,\"at\":5,\"kind\":\"control\","
                + "\"message\":\"started\"}]}");
        client.pollOnce(2);
        assertThat(client.notices).extracting(Api.Notice::message).containsExactly("started");
        assertThat(client.newNotices).isEmpty();
    }

    @Test
    void commandsSayWhoSentThemAndUpdateTheMode() throws Exception {
        client.pollOnce(1);
        String msg = client.control("start", null).get();
        assertThat(msg).isEqualTo("SkyBz is now RUNNING");
        FakeBackend.Request post = fake.posts().get(0);
        assertThat(post.headers()).containsEntry("X-Operator", "Steve").containsEntry("X-Source", "minecraft");
        assertThat(post.body()).contains("\"action\":\"start\"");
        assertThat(client.orders.manager().control().running()).isTrue();
    }

    @Test
    void aRefusedCommandSaysWhy() throws Exception {
        fake.answers.remove("/api/v1/control");
        assertThat(client.control("start", null).get()).startsWith("Failed: no route");
    }

    @Test
    void changingTheTokenForgetsOldData() {
        client.pollOnce(1);
        assertThat(client.orders).isNotNull();
        settings = new BackendClient.Settings("http://127.0.0.1:8090", "wrong", "Steve");
        client.pollOnce(2);
        assertThat(client.orders).isNull();
    }
}
